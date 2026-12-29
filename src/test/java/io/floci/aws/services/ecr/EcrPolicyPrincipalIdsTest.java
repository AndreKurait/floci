package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecr.model.RegistrySettings;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** A repository and a registry keep the unique ID of each user their policies name, through every write of them. */
class EcrPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NAME = "kept";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String REPOSITORY_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"pull","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"ecr:BatchGetImage"}]}""".formatted(DEV);
    private static final String REGISTRY_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"replicate","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"ecr:ReplicateImage","Resource":"arn:aws:ecr:us-east-1:000000000000:repository/*"}]}"""
            .formatted(DEV);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final InMemoryStorage<String, Repository> repositories = new InMemoryStorage<>();
    private final InMemoryStorage<String, RegistrySettings> registries = new InMemoryStorage<>();
    private IamService iam;
    private IamUser dev;
    private EcrService service;
    private String arn;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regions, Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        EcrRegistryManager manager = mock(EcrRegistryManager.class);
        EcrRegistryMocks.namesRepositories(manager);
        service = new EcrService(repositories, new InMemoryStorage<>(), new InMemoryStorage<>(), registries,
                new InMemoryStorage<>(), manager, config, regions);
        service.policies = new EcrPolicies(iam);
        service.policyPrincipals(iam);
        arn = service.createRepository(NAME, null, null, null, null, null, null, REGION).getRepositoryArn();
        service.setRepositoryPolicy(NAME, null, REPOSITORY_POLICY, REGION);
        service.putRegistryPolicy(REGISTRY_POLICY, REGION);
    }

    @Test
    void thePoliciesAreShownAsGivenWhileTheirUserIsThere() {
        assertShown(REPOSITORY_POLICY, REGISTRY_POLICY);

        makeDevAgain();
        service.setRepositoryPolicy(NAME, null, REPOSITORY_POLICY, REGION);
        service.putRegistryPolicy(REGISTRY_POLICY, REGION);

        assertShown(REPOSITORY_POLICY, REGISTRY_POLICY);
    }

    @Test
    void anotherWriteLeavesTheUserThePoliciesWereWrittenFor() {
        makeDevAgain();

        service.tagResource(NAME, null, Map.of("env", "dev"), REGION);
        service.putImageScanningConfiguration(NAME, null, true, REGION);
        service.putReplicationConfiguration(List.of(), REGION);

        assertNamesTheUserOfBefore();
    }

    /** A stack's rollback puts back what was shown, which names the user by its ID. */
    @Test
    void aPolicyPutBackAsItWasShownNamesTheUserOfBefore() {
        makeDevAgain();

        String shown = service.storedRepositoryPolicy(arn).orElseThrow();
        String registryShown = service.getRegistryPolicy(REGION);
        service.setRepositoryPolicy(NAME, null, REPOSITORY_POLICY, REGION);
        service.putRegistryPolicy(REGISTRY_POLICY, REGION);
        service.restoreRepositoryPolicy(NAME, shown, REGION);
        service.restoreRegistryPolicy(registryShown, REGION);

        assertNamesTheUserOfBefore();
    }

    /** The IDs are stored beside the policies and go with them, and a policy stored without them is read as it is. */
    @Test
    void theIdsAreStoredWithThePolicies() {
        makeDevAgain();
        Map<String, String> ids = Map.of(DEV, dev.getUserId());
        assertEquals(ids, JSON.readValue(JSON.writeValueAsString(repository()), Repository.class)
                .getPolicyPrincipalIds());
        assertEquals(ids, JSON.readValue(JSON.writeValueAsString(registry()), RegistrySettings.class)
                .getPolicyPrincipalIds());

        repository().setPolicyPrincipalIds(null);
        registry().setPolicyPrincipalIds(null);
        assertShown(REPOSITORY_POLICY, REGISTRY_POLICY);

        service.setRepositoryPolicy(NAME, null, REPOSITORY_POLICY, REGION);
        service.putRegistryPolicy(REGISTRY_POLICY, REGION);
        service.deleteRepositoryPolicy(NAME, null, REGION);
        assertEquals(REGISTRY_POLICY, service.deleteRegistryPolicy(REGION));
        assertNull(repository().getPolicyPrincipalIds());
        assertNull(registry().getPolicyPrincipalIds());
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private Repository repository() {
        return repositories.scan(key -> true).getFirst();
    }

    private RegistrySettings registry() {
        return registries.scan(key -> true).getFirst();
    }

    /** What the reading requests and IAM are given. */
    private void assertShown(String repositoryPolicy, String registryPolicy) {
        assertEquals(repositoryPolicy, service.storedRepositoryPolicy(arn).orElseThrow());
        assertEquals(repositoryPolicy, service.shownRepositoryPolicy(repository()));
        assertEquals(registryPolicy, service.storedRegistryPolicy(ACCOUNT, REGION).orElseThrow());
        assertEquals(registryPolicy, service.getRegistryPolicy(REGION));
    }

    private void assertNamesTheUserOfBefore() {
        assertShown(REPOSITORY_POLICY.replace(DEV, dev.getUserId()), REGISTRY_POLICY.replace(DEV, dev.getUserId()));
    }
}
