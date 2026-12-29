package io.floci.aws.services.ecr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LegacyStorageProbe;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.GetLifecyclePolicyPreviewResponse;
import software.amazon.awssdk.services.ecr.model.Tag;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcrLifecyclePreviewIamIntegrationTest {
    private static final String DEFAULT_ACCOUNT = "000000000000";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    @TestHTTPResource("/")
    URI endpoint;
    @Inject
    StorageFactory storage;
    @InjectMock
    EcrRegistryManager manager;
    private EcrLifecyclePreviewRegistry registry;
    private final List<Repo> repositories = new ArrayList<>();
    private String policyText;

    @BeforeEach
    void startRegistry() throws Exception {
        registry = new EcrLifecyclePreviewRegistry();
        registry.runFor(manager);
        policyText = EcrLifecyclePreviewSupport.countPolicy();
    }

    @AfterEach
    void deleteRepositories() {
        repositories.forEach(repository -> repository.admin().deleteRepository(
                request -> request.repositoryName(repository.name()).force(true)));
        registry.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "cn-north-1", "us-gov-west-1"})
    void eachActionRequiresItsOwnGrantOnTheExactPartitionRepository(String region) {
        Repo one = repository(account.client(EcrClient.builder(), Region.of(region)));
        Repo two = repository(one.admin());
        EcrClient starter = account.userClient(EcrClient.builder(), Region.of(region),
                policyOf(statement("Allow", "ecr:StartLifecyclePolicyPreview", one.arn())));
        start(starter, one);
        assertDenied(() -> get(starter, one));
        assertDenied(() -> start(starter, two));
        EcrClient reader = account.userClient(EcrClient.builder(), Region.of(region),
                policyOf(statement("Allow", "ecr:GetLifecyclePolicyPreview", one.arn())));
        assertEquals("COMPLETE", get(reader, one).statusAsString());
        assertDenied(() -> start(reader, one));
        assertDenied(() -> get(reader, two));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceTag/", "ecr:ResourceTag/"})
    void resourceTagConditionsKeepEmptyValuesAndReadCurrentTags(String prefix) {
        Repo one = repository(account.client(EcrClient.builder()));
        tag(one, "team", "blue");
        tag(one, "empty", "");
        EcrClient caller = account.userClient(EcrClient.builder(), onTags(one,
                "\"%steam\":\"blue\",\"%sempty\":\"\"".formatted(prefix, prefix)));
        start(caller, one);
        get(caller, one);
        tag(one, "team", "red");
        int traffic = registry.traffic.size();
        assertDenied(() -> get(caller, one));
        assertDenied(() -> start(caller, one));
        assertEquals(traffic, registry.traffic.size());
        assertEquals(policyText, get(one.admin(), one).lifecyclePolicyText());
    }

    /** A record without an account in its key is the default account's. */
    @Test
    void deniedNativeLegacyRequestsPreserveRawBytesKeysGenerationAndPreview() throws Exception {
        EcrClient admin = AwsTestClients.create(EcrClient.builder(), DEFAULT_ACCOUNT, Region.US_EAST_1);
        cleanup.register(admin::close);
        Repo one = repository(admin);
        AccountAwareStorageBackend<Repository> stored = storage.create("ecr", "repositories.json",
                new TypeReference<>() {});
        AccountAwareStorageBackend<ImageMetadata> images = storage.create("ecr", "image-metadata.json",
                new TypeReference<>() {});
        LegacyStorageProbe<Repository> raw = LegacyStorageProbe.of(stored);
        String logical = "us-east-1::" + DEFAULT_ACCOUNT + "::" + one.name();
        String scoped = DEFAULT_ACCOUNT + "/" + logical;
        Repository legacy = new Repository(raw.get(scoped).orElseThrow());
        legacy.setRepositoryGeneration(null);
        raw.put(logical, legacy);
        raw.delete(scoped);
        Set<String> keys = Set.copyOf(raw.keys());
        byte[] before = JacksonConfig.jsonMapper().writeValueAsBytes(legacy);
        Map<String, ImageMetadata> oldImages = images.scanAllAccountsWithRawKeys();
        String iam = auth(DEFAULT_ACCOUNT, "iam");
        String user = EnforcementFixtures.uniqueName("preview-legacy");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "preview",
                onTags(one, "\"ecr:ResourceTag/team\":\"denied\""));
        try (EcrClient caller = AwsTestClients.create(EcrClient.builder(), key.accessKeyId(),
                key.secretAccessKey(), Region.US_EAST_1)) {
            int requests = registry.traffic.size();
            assertDenied(() -> get(caller, one));
            assertDenied(() -> start(caller, one));
            assertEquals(requests, registry.traffic.size());
            assertEquals(keys, raw.keys());
            assertSame(legacy, raw.get(logical).orElseThrow());
            assertArrayEquals(before, JacksonConfig.jsonMapper().writeValueAsBytes(legacy));
            assertEquals(oldImages, images.scanAllAccountsWithRawKeys());
        } finally {
            raw.put(scoped, legacy);
            raw.delete(logical);
        }
    }

    private record Repo(EcrClient admin, String name, String arn) {
    }

    private Repo repository(EcrClient admin) {
        String name = EnforcementFixtures.uniqueName("preview-iam");
        Repo repository = new Repo(admin, name,
                admin.createRepository(request -> request.repositoryName(name)).repository().repositoryArn());
        repositories.add(repository);
        return repository;
    }

    /** A policy for both operations on {@code repository} while its tags equal {@code tags}. */
    private static String onTags(Repo repository, String tags) {
        return policyOf("""
                {"Effect":"Allow","Action":"ecr:*LifecyclePolicyPreview","Resource":"%s",
                "Condition":{"StringEquals":{%s}}}""".formatted(repository.arn(), tags));
    }

    private static void tag(Repo repository, String key, String value) {
        repository.admin().tagResource(request -> request.resourceArn(repository.arn())
                .tags(Tag.builder().key(key).value(value).build()));
    }

    private void start(EcrClient caller, Repo repository) {
        caller.startLifecyclePolicyPreview(request -> request.repositoryName(repository.name())
                .lifecyclePolicyText(policyText));
    }

    private static GetLifecyclePolicyPreviewResponse get(EcrClient caller, Repo repository) {
        return caller.getLifecyclePolicyPreview(request -> request.repositoryName(repository.name()));
    }

    private static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 400, call);
    }
}
