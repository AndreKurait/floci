package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.mq.MqClient;
import software.amazon.awssdk.services.mq.model.Configuration;
import software.amazon.awssdk.services.mq.model.DescribeConfigurationResponse;
import software.amazon.awssdk.services.mq.model.EngineType;
import software.amazon.awssdk.services.mq.model.MqException;
import software.amazon.awssdk.services.sts.StsClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Actual JVM HTTP signatures and IAM evaluation, with only the ID source made deterministic. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AmazonMqConfigurationIamIntegrationTest {

    private static final String CONFIG_ACTIONS = "[\"mq:DescribeConfiguration\",\"mq:UpdateConfiguration\","
            + "\"mq:DeleteConfiguration\",\"mq:DescribeConfigurationRevision\",\"mq:ListConfigurationRevisions\"]";
    private static final String CREATE = "\"mq:CreateConfiguration\"";
    private static final String TAG = "\"mq:CreateTags\"";
    private static final String ALL = IamTestPolicies.allow("\"mq:*\"", "*");
    private static final String CREATES = IamTestPolicies.allow(CREATE, "*");
    private static final Map<String, String> TAGS = Map.of("owner", "own");
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** {@code heartbeat = 60} and {@code heartbeat = 120}. */
    private static final String DATA = "aGVhcnRiZWF0ID0gNjA=";
    private static final String OTHER_DATA = "aGVhcnRiZWF0ID0gMTIw";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final MqClient root = account.client(MqClient.builder());
    private final AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    private final MqClient caller = account.client(MqClient.builder(), user);
    private final AtomicLong sequence = new AtomicLong();
    @Inject
    StorageFactory storageFactory;
    @Inject
    RegionResolver regionResolver;
    @TestHTTPResource("/")
    URI endpoint;

    @BeforeEach
    void countTheIds() {
        QuarkusMock.installMockForType(new AmazonMqConfigurationService(
                new AmazonMqConfigurationStore(storageFactory), regionResolver, Clock.systemUTC(),
                () -> id(sequence.incrementAndGet())), AmazonMqConfigurationService.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allSevenActionsRequireIdentityGrantAndDenialsLeaveExistingStateUnchanged(boolean explicit) {
        String id = create(root, "existing", TAGS);
        DescribeConfigurationResponse before = describe(root, id);
        if (explicit) {
            account.setPolicy(user, IamTestPolicies.both(ALL, IamTestPolicies.deny(ALL)));
        }
        assertDenied(() -> create(caller, "denied", Map.of()));
        assertDenied(() -> caller.listConfigurations(request -> request.maxResults(100)));
        assertDeniedOn(id);
        assertDenied(() -> caller.deleteConfiguration(request -> request.configurationId(id)));
        assertUnchanged(before);
        assertEquals(Set.of("existing"), names());
    }

    @Test
    void blankAuthorizationPresignedCreateRequiresExactCandidateTagGrantBeforePublication() throws Exception {
        String body = "{\"name\":\"presigned\",\"engineType\":\"RABBITMQ\",\"engineVersion\":\"3.13\","
                + "\"tags\":{\"owner\":\"own\"}}";
        account.setPolicy(user, CREATES);
        HttpResponse<String> denied = presigned(body);
        assertEquals(403, denied.statusCode());
        assertTrue(denied.body().contains("AccessDenied"));
        account.setPolicy(user, IamTestPolicies.both(CREATES,
                IamTestPolicies.allow(TAG, arn(id(sequence.get() + 99)))));
        assertEquals(403, presigned(body).statusCode());
        assertEquals(Set.of(), names());
        String next = id(sequence.get() + 1);
        account.setPolicy(user, IamTestPolicies.both(CREATES, IamTestPolicies.allow(TAG, arn(next))));
        HttpResponse<String> accepted = presigned(body);
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertEquals(arn(next), JSON.readTree(accepted.body()).path("arn").asString());
        assertEquals("presigned", describe(root, next).name());
        assertEquals(TAGS, describe(root, next).tags());
    }

    @Test
    void taglessCreateNeedsNoTagPermissionAndTaggedCreateCannotReplacePrimaryGrant() {
        account.setPolicy(user, CREATES);
        assertEquals(Map.of(), describe(root, create(caller, "tagless", Map.of())).tags());
        account.setPolicy(user, IamTestPolicies.allow(TAG, "*"));
        assertDenied(() -> create(caller, "missing-primary", TAGS));
        assertEquals(Set.of("tagless"), names());
    }

    @Test
    void requestTagsAndStoredResourceTagsUseOnlyActualConfigurationFacts() {
        account.setPolicy(user, IamTestPolicies.allowIf("{\"StringEquals\":{\"aws:RequestTag/owner\":\"own\"},"
                + "\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}", "[" + CREATE + "," + TAG + "]"));
        assertDenied(() -> create(caller, "wrong-tag", Map.of("owner", "wrong")));
        String id = create(caller, "conditioned", TAGS);
        assertEquals(Set.of("conditioned"), names());
        account.setPolicy(user, IamTestPolicies.on(arn(id), IamTestPolicies.allowIf(owned("own"), CONFIG_ACTIONS)));
        assertEquals(id, describe(caller, id).id());
        caller.updateConfiguration(request -> request.configurationId(id).data(DATA).description("second"));
        assertEquals(2, caller.listConfigurationRevisions(request -> request.configurationId(id)).revisions().size());
        assertEquals(DATA, caller.describeConfigurationRevision(request -> request.configurationId(id)
                .configurationRevision("2")).data());
        DescribeConfigurationResponse before = describe(root, id);
        account.setPolicy(user, IamTestPolicies.on(arn(id),
                IamTestPolicies.allowIf(owned("wrong"), CONFIG_ACTIONS)));
        assertDenied(() -> caller.updateConfiguration(request -> request.configurationId(id).data(OTHER_DATA)));
        assertUnchanged(before);
    }

    /** A new configuration has the tags of its create as its own where its tags are checked. */
    @Test
    void aTaggedCreateIsCheckedWithItsTagsAsTheConfigurationsOwn() {
        account.setPolicy(user, IamTestPolicies.both(CREATES, IamTestPolicies.allowIf(owned("own"), TAG)));
        assertDenied(() -> create(caller, "other-tag", Map.of("owner", "other")));
        create(caller, "own-tag", TAGS);
        account.setPolicy(user, IamTestPolicies.both(ALL,
                IamTestPolicies.deny(IamTestPolicies.allowIf(owned("other"), TAG))));
        assertDenied(() -> create(caller, "refused-tag", Map.of("owner", "other")));
        create(caller, "another-tag", TAGS);
        assertEquals(Set.of("own-tag", "another-tag"), names());
    }

    @Test
    void storedCaseVariantTagValuesBothReachSignedIamDenials() {
        Map<String, String> tags = Map.of("Owner", "one", "owner", "two");
        String id = create(root, "case-variants", tags);
        String describes = IamTestPolicies.allow("\"mq:DescribeConfiguration\"", arn(id));
        account.setPolicy(user, describes);
        assertEquals(id, describe(caller, id).id());
        for (String value : List.of("one", "two")) {
            account.setPolicy(user, IamTestPolicies.both(describes, IamTestPolicies.deny(IamTestPolicies.allowIf(
                    "{\"ForAnyValue:StringEquals\":{\"aws:ResourceTag/owner\":\"" + value + "\"}}",
                    "\"mq:DescribeConfiguration\""))));
            assertDenied(() -> describe(caller, id));
            assertEquals(tags, describe(root, id).tags());
        }
        account.setPolicy(user, describes);
        assertEquals(id, describe(caller, id).id());
    }

    @Test
    void exactResourceGrantCannotReadMutateOrDeleteSibling() {
        String allowed = create(root, "allowed", TAGS);
        String sibling = create(root, "sibling", TAGS);
        DescribeConfigurationResponse before = describe(root, sibling);
        account.setPolicy(user, IamTestPolicies.allow(CONFIG_ACTIONS, arn(allowed)));
        assertEquals(allowed, describe(caller, allowed).id());
        assertDeniedOn(sibling);
        assertDenied(() -> caller.deleteConfiguration(request -> request.configurationId(sibling)));
        caller.deleteConfiguration(request -> request.configurationId(allowed));
        assertEquals(Set.of("sibling"), names());
        assertUnchanged(before);
    }

    @Test
    void explicitTagDenyOverridesAllowAndNoCandidateIsPublished() {
        account.setPolicy(user, IamTestPolicies.both(ALL, IamTestPolicies.deny(IamTestPolicies.allow(TAG, "*"))));
        assertDenied(() -> create(caller, "explicit", TAGS));
        assertEquals(Set.of(), names());
    }

    @Test
    void misleadingOperationHeadersCannotChangeTheMatchedCreateAuthorization() throws Exception {
        account.setPolicy(user, IamTestPolicies.allow("\"mq:ListConfigurations\"", "*"));
        String body = "{\"name\":\"header\",\"engineType\":\"RABBITMQ\",\"engineVersion\":\"3.13\"}";
        URI uri = endpoint.resolve("v1/configurations?Action=ListConfigurations&Operation=ListConfigurations");
        Map<String, String> target = Map.of("x-amz-target", "AmazonMQ.ListConfigurations");
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                .header("X-Amz-Target", "AmazonMQ.ListConfigurations").POST(HttpRequest.BodyPublishers.ofString(body));
        assertRefused("mq:CreateConfiguration", send(request,
                signer("mq").headersFor("POST", uri, target, body.getBytes(StandardCharsets.UTF_8))));
        assertEquals(Set.of(), names());
    }

    /** What caps the caller's permissions caps the additional tag grant too. */
    @ParameterizedTest
    @ValueSource(strings = {"permissions boundary", "session policy"})
    void theCapOnTheCallersPermissionsCapsTheAdditionalTagGrantBeforePublication(String cap) {
        MqClient capped = caller;
        if ("session policy".equals(cap)) {
            String role = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""), ALL).arn();
            capped = account.client(MqClient.builder(), account.client(StsClient.builder()).assumeRole(request ->
                    request.roleArn(role).roleSessionName("mq-test").policy(CREATES)).credentials());
        } else {
            account.setPolicy(user, ALL);
            IamClient iam = account.client(IamClient.builder());
            String boundary = iam.createPolicy(request -> request.policyName("boundary").policyDocument(CREATES))
                    .policy().arn();
            iam.putUserPermissionsBoundary(request -> request.userName(user.userName())
                    .permissionsBoundary(boundary));
        }
        MqClient client = capped;
        assertDenied(() -> create(client, "denied", TAGS));
        create(client, "tagless", Map.of());
        assertEquals(Set.of("tagless"), names());
    }

    @Test
    void additionalGrantUsesActualHttpTransportContext() {
        String secure = "{\"Bool\":{\"aws:SecureTransport\":\"%s\"}}";
        account.setPolicy(user, IamTestPolicies.both(CREATES,
                IamTestPolicies.allowIf(secure.formatted("false"), TAG)));
        create(caller, "http-context", TAGS);
        account.setPolicy(user, IamTestPolicies.both(CREATES,
                IamTestPolicies.allowIf(secure.formatted("true"), TAG)));
        assertDenied(() -> create(caller, "https-condition", TAGS));
        assertEquals(Set.of("http-context"), names());
    }

    @Test
    void encodedTrailingAndInternalPathsRetainExactMatchedResourceAuthorization() throws Exception {
        String id = create(root, "path", TAGS);
        DescribeConfigurationResponse before = describe(root, id);
        List<String> paths = List.of("v1/configurations/%63" + id.substring(1), "v1/configurations/" + id + "/",
                "_amazonmq/v1/configurations/" + id);
        account.setPolicy(user, IamTestPolicies.allow("\"mq:DescribeConfiguration\"", arn(id)));
        for (String path : paths) {
            HttpResponse<String> accepted = signedGet("mq", path);
            assertEquals(200, accepted.statusCode(), path + ": " + accepted.body());
            assertEquals(id, JSON.readTree(accepted.body()).path("id").asString());
            assertEquals(arn(id), JSON.readTree(accepted.body()).path("arn").asString());
        }
        account.setPolicy(user, IamTestPolicies.allow("\"mq:ListConfigurations\"", "*"));
        for (String path : paths) {
            assertRefused("mq:DescribeConfiguration", signedGet("mq", path));
        }
        assertUnchanged(before);
    }

    @Test
    void directInternalPathRejectsOtherSigningServicesWithoutReadingTheConfiguration() throws Exception {
        String id = create(root, "scope", TAGS);
        DescribeConfigurationResponse before = describe(root, id);
        account.setPolicy(user, IamTestPolicies.allow("\"*\"", "*"));
        for (String scope : List.of("kafka", "s3", "unknown")) {
            HttpResponse<String> refused = signedGet(scope, "_amazonmq/v1/configurations/" + id);
            assertEquals(400, refused.statusCode(), scope + ": " + refused.body());
            assertTrue(refused.body().contains("InvalidBucketName"), refused.body());
            assertFalse(refused.body().contains(arn(id)), refused.body());
        }
        assertUnchanged(before);
    }

    private AwsRequestSigner signer(String service) {
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), service);
    }

    private HttpResponse<String> signedGet(String scope, String path) throws Exception {
        URI uri = endpoint.resolve(path);
        return send(HttpRequest.newBuilder(uri), signer(scope).headersFor("GET", uri, Map.of(), new byte[0]));
    }

    private HttpResponse<String> presigned(String body) throws Exception {
        URI signed = signer("mq").presignedUri("POST", endpoint.resolve("v1/configurations"), Map.of(),
                body.getBytes(StandardCharsets.UTF_8));
        return send(HttpRequest.newBuilder(signed).header("Authorization", "")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)), Map.of());
    }

    private static HttpResponse<String> send(HttpRequest.Builder request, Map<String, String> headers)
            throws Exception {
        headers.forEach((name, value) -> {
            if (!name.equalsIgnoreCase("host")) {
                request.header(name, value);
            }
        });
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String create(MqClient client, String name, Map<String, String> tags) {
        return client.createConfiguration(request -> request.name(name).engineType(EngineType.RABBITMQ)
                .engineVersion("3.13").tags(tags)).id();
    }

    private static DescribeConfigurationResponse describe(MqClient client, String id) {
        return client.describeConfiguration(request -> request.configurationId(id));
    }

    /** The names of the account's configurations. */
    private Set<String> names() {
        return root.listConfigurations(request -> request.maxResults(100)).configurations().stream()
                .map(Configuration::name).collect(Collectors.toSet());
    }

    private static String id(long number) {
        return "c-" + new UUID(0, number);
    }

    private String arn(String id) {
        return "arn:aws:mq:us-east-1:" + account.id() + ":configuration:" + id;
    }

    private static String owned(String owner) {
        return IamTestPolicies.equal("aws:ResourceTag/owner", owner);
    }

    private void assertUnchanged(DescribeConfigurationResponse before) {
        assertTrue(before.equalsBySdkFields(describe(root, before.id())));
    }

    /** The caller may neither read nor change the configuration. */
    private void assertDeniedOn(String id) {
        assertDenied(() -> describe(caller, id));
        assertDenied(() -> caller.updateConfiguration(request -> request.configurationId(id).data(DATA)));
        assertDenied(() -> caller.describeConfigurationRevision(request -> request.configurationId(id)
                .configurationRevision("1")));
        assertDenied(() -> caller.listConfigurationRevisions(request -> request.configurationId(id)));
    }

    private static void assertDenied(Executable operation) {
        MqException denied = assertThrows(MqException.class, operation);
        assertEquals(403, denied.statusCode());
        assertTrue(denied.awsErrorDetails().errorCode().contains("AccessDenied"));
    }

    private static void assertRefused(String action, HttpResponse<String> response) {
        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().contains("AccessDenied"), response.body());
        assertTrue(response.body().contains(action), response.body());
    }
}
