package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRouteScenarios;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a method of a REST API with {@code AWS_IAM} asks of whoever signed the request, beside the API's own policy. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class RestRouteIamIntegrationTest extends SignedRouteScenarios {

    private static final String FOREIGN = "444455556666";
    private static final String ENGINEERING = "\"StringEquals\":{\"aws:PrincipalTag/department\":\"engineering\"}";

    @Inject
    IamService iam;

    private ApiGatewayClient gateway;

    RestRouteIamIntegrationTest() {
        super(200);
    }

    @Test
    void attachedUserTagControlsIdentityAndResourceDeniesBeforeBackend() throws Exception {
        Route route = api("GET");
        try (SignedIamUsers.User user = user(allowsIf(route.arn(), ENGINEERING))) {
            invoke(route, key(user), 403);
            tag("User", user.name());
            invoke(route, key(user), 200);
            apiPolicy(route, deniesAll(allowsIf(route.arn(), ENGINEERING)));
            invoke(route, key(user), 403);
            assertReached(route, 1);
        }
    }

    @Test
    void federatedUserRechecksIssuerTagsAlongsideItsSessionPolicy() throws Exception {
        Route route = api("GET");
        String issuerPolicy = "{\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":[\"execute-api:Invoke\",\"sts:GetFederationToken\"],\"Resource\":\"*\"}}";
        try (SignedIamUsers.User user = user(issuerPolicy);
             StsClient sts = AwsTestClients.create(StsClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                     Region.US_EAST_1, endpoint)) {
            Credentials session = sts.getFederationToken(request -> request.name("principal-tags")
                    .policy(allowsIf(route.arn(), ENGINEERING))).credentials();
            try {
                SignedSession key = new SignedSession(session.accessKeyId(), session.secretAccessKey(),
                        session.sessionToken());
                invoke(route, key, 403);
                tag("User", user.name());
                invoke(route, key, 200);
                untag("User", user.name());
                invoke(route, key, 403);
                assertReached(route, 1);
            } finally {
                iam.unregisterSession(OWNER, session.accessKeyId());
            }
        }
    }

    @Test
    void issuedRoleSessionRechecksAttachedTagsWithItsSessionPolicy() throws Exception {
        Route route = api("GET");
        SignedSession key = assume(invokeRole(route, "/team/"), allowsIf(route.arn(), ENGINEERING));
        invoke(route, key, 403);
        tag("Role", roleName);
        invoke(route, key, 200);
        untag("Role", roleName);
        invoke(route, key, 403);
        assertReached(route, 1);
    }

    @Test
    void signedUserRetainsFalsePrincipalServiceFlag() throws Exception {
        Route route = api("GET");
        try (SignedIamUsers.User user = user(allowsIf(route.arn(),
                "\"Bool\":{\"aws:PrincipalIsAWSService\":\"false\"}"))) {
            invoke(route, key(user), 200);
            putPolicy(user, allowsIf(route.arn(), "\"Null\":{\"aws:PrincipalIsAWSService\":\"true\"}"));
            invoke(route, key(user), 403);
            assertReached(route, 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "ANY"})
    void signedCallerNeedsExactRoutePermissionBeforeHttpBackend(String method) throws Exception {
        Route route = api(method);
        grantDecides(route, route.arn().replace("/prod/", "/other/"), route.arn().replace("/GET/", "/POST/"),
                route.arn().replace("/items", "/other"));
    }

    @Test
    void trailingSlashRemainsSignificantForIdentityPermissionsAndResourceDenies() throws Exception {
        Route route = api("GET");
        String trailingArn = route.arn() + "/";
        try (SignedIamUsers.User user = user(allows(trailingArn))) {
            assertEquals(200, withSlash(route, key(user)));
            invoke(route, key(user), 403);
            putPolicy(user, allows(route.arn() + "*"));
            apiPolicy(route, deniesAll(allows(trailingArn)));
            assertEquals(403, withSlash(route, key(user)));
            invoke(route, key(user), 200);
            assertReached(route, 2);
        }
    }

    @Test
    void foreignCallerMatchesTrailingSlashInApiResourceGrant() throws Exception {
        Route route = api("GET");
        String name = "rest-foreign-slash-" + UUID.randomUUID();
        SignedSession key = foreignUser(name, allows(route.arn() + "*"));
        apiPolicy(route, allowsUser(FOREIGN, name, "execute-api:/prod/GET/items/"));
        assertEquals(200, withSlash(route, key));
        invoke(route, key, 403);
        assertReached(route, 1);
    }

    @Test
    void issuedRoleSessionsRetainPolicyTokenAndRevocationChecks() throws Exception {
        sessionDecides(api("GET"));
    }

    @Test
    void verifiedLocalRootRetainsAccess() throws Exception {
        Route route = api("GET");
        invoke(route, new SignedSession("test", "test", null), 200);
        assertReached(route, 1);
    }

    @Test
    void resourcePolicyGrantAndDenyAreEnforcedAlongsideIdentity() throws Exception {
        Route route = api("GET");
        try (SignedIamUsers.User user = user(NOTHING)) {
            invoke(route, key(user), 403);
            String policy = allowsUser(OWNER, user.name(), "execute-api:/prod/GET/items");
            apiPolicy(route, policy);
            invoke(route, key(user), 200);
            putPolicy(user, allows(route.arn()));
            apiPolicy(route, policy.replace("Allow", "Deny"));
            invoke(route, key(user), 403);
            assertReached(route, 1);
        }
    }

    @Test
    void foreignSignedCallerNeedsIdentityAndApiResourceGrants() throws Exception {
        Route route = api("GET");
        String name = "rest-foreign-" + UUID.randomUUID();
        SignedSession key = foreignUser(name, allows(route.arn()));
        invoke(route, key, 403);
        apiPolicy(route, allowsUser(FOREIGN, name, route.arn()));
        invoke(route, key, 200);
        RequestScopes.runAs(FOREIGN, () -> iam.putUserPolicy(name, "invoke", NOTHING));
        invoke(route, key, 403);
        assertReached(route, 1);
    }

    @Test
    void signedCallerTransportConditionsUseConnectionInsteadOfForwardedHeaders() throws Exception {
        connectionDecides(api("GET"));
    }

    @Test
    void signedCallerResourcePolicyTransportDenyStopsBackend() throws Exception {
        Route route = api("GET");
        try (SignedIamUsers.User user = user(allows(route.arn()))) {
            apiPolicy(route, deniesAll(allowsIf(route.arn(), "\"Bool\":{\"aws:SecureTransport\":\"false\"}")));
            assertEquals(403, status(route, key(user), Map.of("X-Forwarded-Proto", "https")));
            assertReached(route, 0);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "IpAddress":{"aws:SourceIp":"127.0.0.0/8"}                   | 127.0.0.0/8 | 192.0.2.0/24
            "DateLessThan":{"aws:TokenIssueTime":"2100-01-01T00:00:00Z"} | 2100-01-01  | 2000-01-01
            "DateLessThan":{"aws:CurrentTime":"2100-01-01T00:00:00Z"}    | 2100-01-01  | 2000-01-01
            """)
    void issuedSessionEvaluatesItsPolicyConditionsAlongsideRolePolicy(String condition, String matching,
                                                                     String failing) throws Exception {
        sessionConditionDecides(api("GET"), condition, matching, failing);
    }

    @Test
    void signedCallerTimeWindowAndResourceDenyUseServerTime() throws Exception {
        Route route = api("GET");
        String policy = allowsIf(route.arn(), "\"DateGreaterThan\":{\"aws:CurrentTime\":\"2000-01-01T00:00:00Z\"},"
                + "\"NumericLessThan\":{\"aws:EpochTime\":\"4102444800\"}");
        try (SignedIamUsers.User user = user(policy)) {
            invoke(route, key(user), 200);
            apiPolicy(route, deniesAll(policy));
            invoke(route, key(user), 403);
            assertReached(route, 1);
        }
    }

    private void tag(String kind, String name) throws Exception {
        iam("Tag" + kind, Map.of(kind + "Name", name, "Tags.member.1.Key", "department",
                "Tags.member.1.Value", "engineering"));
    }

    private void untag(String kind, String name) throws Exception {
        iam("Untag" + kind, Map.of(kind + "Name", name, "TagKeys.member.1", "department"));
    }

    private SignedSession foreignUser(String name, String policy) {
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, FOREIGN, name, "invoke", policy);
        return new SignedSession(key.getAccessKeyId(), key.getSecretAccessKey(), null);
    }

    /** The policy of an API that lets {@code user} of {@code account} invoke {@code resource}. */
    private static String allowsUser(String account, String user, String resource) {
        return "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + account + ":user/" + user
                + "\"},\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + resource + "\"}}";
    }

    /** The policy of an API that denies everyone what {@code policy} allows its owner. */
    private static String deniesAll(String policy) {
        return policy.replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\",\"Principal\":\"*\"");
    }

    private void apiPolicy(Route route, String policy) {
        gateway.updateRestApi(request -> request.restApiId(route.apiId()).patchOperations(patch ->
                patch.op("replace").path("/policy").value(policy)));
    }

    private Route api(String method) throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String backend = backend(hits);
        gateway = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder());
        cleanup.register(gateway::close);
        String id = gateway.createRestApi(request -> request.name("rest-route-iam-" + UUID.randomUUID())).id();
        cleanup.register(() -> gateway.deleteRestApi(request -> request.restApiId(id)));
        String root = gateway.getResources(request -> request.restApiId(id)).items().getFirst().id();
        String items = gateway.createResource(request -> request.restApiId(id).parentId(root).pathPart("items")).id();
        gateway.putMethod(request -> request.restApiId(id).resourceId(items).httpMethod(method)
                .authorizationType("AWS_IAM"));
        gateway.putIntegration(request -> request.restApiId(id).resourceId(items).httpMethod(method)
                .type("HTTP_PROXY").integrationHttpMethod("GET").uri(backend));
        gateway.createDeployment(request -> request.restApiId(id).stageName("prod"));
        return new Route(id, "arn:aws:execute-api:us-east-1:" + OWNER + ":" + id + "/prod/GET/items", hits);
    }

    @Override
    protected int status(Route route, SignedSession key, Map<String, String> headers) throws Exception {
        return get("/execute-api/" + route.apiId() + "/prod/items", key, headers);
    }

    private int withSlash(Route route, SignedSession key) throws Exception {
        return get("/execute-api/" + route.apiId() + "/prod/items/", key, Map.of());
    }
}
