package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsStoredResourceArns;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;
import software.amazon.awssdk.services.verifiedpermissions.model.AccessDeniedException;
import software.amazon.awssdk.services.verifiedpermissions.model.ResourceNotFoundException;
import software.amazon.awssdk.services.verifiedpermissions.model.ValidationException;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/**
 * With {@code iam.enforcement-enabled=true}, a Verified Permissions request naming its policy store by an alias is
 * authorized as the user guide's "Controlling access to policy store aliases" says: "Amazon Verified Permissions
 * authorizes verifiedpermissions:GetPolicyStoreAlias against the policy store alias and the requested operation
 * against the associated policy store", wherever the request takes a {@code policyStoreId}: at its top level, in each
 * of a batch call's items, or in a filter. A request naming the store by its id is checked as its own action alone, an
 * alias operation on the alias its {@code aliasName} names ({@code policy-store-alias/<name>}, the ARN's own resource
 * part), a batch call as the action its API reference page includes ("The BatchGetPolicy operation doesn't have its
 * own IAM permission. To authorize this operation for AWS principals, include the permission
 * verifiedpermissions:GetPolicy in their IAM policies.") on each store it names, and a policy store's tags are read
 * for {@code aws:ResourceTag}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class VerifiedPermissionsAliasEnforcementIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String STORE_ARN_PREFIX = "arn:aws:verifiedpermissions::" + ACCOUNT + ":policy-store/";
    private static final String ALIAS_ARN_PREFIX = "arn:aws:verifiedpermissions:us-east-1:" + ACCOUNT + ":";

    @TestHTTPResource
    URI baseUri;

    @InjectSpy
    VerifiedPermissionsStoredResourceArns resources;

    @Inject
    VerifiedPermissionsService service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStoreNamedByAnAliasIsCheckedOnTheStoreAndOnTheAlias() {
        String store = createStore("{}");
        String other = createStore("{}");
        String alias = createAlias(store);
        Session storeOnly = assumeRoleWith(allow("verifiedpermissions:GetPolicyStore", STORE_ARN_PREFIX + store));
        Session both = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStore","Resource":"%s"},
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(STORE_ARN_PREFIX + store, ALIAS_ARN_PREFIX + alias));
        Session aliasAndOtherStore = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStore","Resource":"%s"},
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(STORE_ARN_PREFIX + other, ALIAS_ARN_PREFIX + alias));

        getPolicyStore(storeOnly, store).then().statusCode(200).body("policyStoreId", equalTo(store));
        denied(getPolicyStore(storeOnly, alias));
        getPolicyStore(both, alias).then().statusCode(200).body("policyStoreId", equalTo(store));
        denied(getPolicyStore(aliasAndOtherStore, alias));
    }

    @Test
    void aDenyOnTheAliasStopsItsUseAndNotTheStoresOwnId() {
        String store = createStore("{}");
        String alias = createAlias(store);
        Session session = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["verifiedpermissions:GetPolicyStore",
                    "verifiedpermissions:GetPolicyStoreAlias"],"Resource":"*"},
                  {"Effect":"Deny","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(ALIAS_ARN_PREFIX + alias));

        denied(getPolicyStore(session, alias));
        getPolicyStore(session, store).then().statusCode(200).body("policyStoreId", equalTo(store));
    }

    @Test
    void anAliasOperationIsCheckedOnTheAliasItsNameNames() {
        String store = createStore("{}");
        String alias = createAlias(store);
        String otherAlias = createAlias(store);
        Session session = assumeRoleWith(allow("verifiedpermissions:GetPolicyStoreAlias", ALIAS_ARN_PREFIX + alias));

        call(session, "GetPolicyStoreAlias", "{\"aliasName\":\"" + alias + "\"}")
                .then().statusCode(200).body("policyStoreId", equalTo(store));
        denied(call(session, "GetPolicyStoreAlias", "{\"aliasName\":\"" + otherAlias + "\"}"));
    }

    @Test
    void aBatchCallIsCheckedAsTheActionItsApiReferenceIncludesOnEachStoreItNames() {
        String store = createStore("{}");
        String other = createStore("{}");
        Session getPolicy = assumeRoleWith(allow("verifiedpermissions:GetPolicy", STORE_ARN_PREFIX + store));
        Session batchGetPolicy = assumeRoleWith(allow("verifiedpermissions:BatchGetPolicy", "*"));
        Session isAuthorizedElsewhere = assumeRoleWith(allow("verifiedpermissions:IsAuthorized",
                STORE_ARN_PREFIX + other));
        Session batchIsAuthorized = assumeRoleWith(allow("verifiedpermissions:BatchIsAuthorized", "*"));

        batchGetPolicy(getPolicy, store).then().statusCode(200);
        denied(batchGetPolicy(getPolicy, store, other));
        denied(batchGetPolicy(batchGetPolicy, store));
        denied(batchIsAuthorized(isAuthorizedElsewhere, store));
        denied(batchIsAuthorized(batchIsAuthorized, store));
    }

    @Test
    void anAliasInABatchItemOrAFilterIsCheckedOnTheAlias() {
        String store = createStore("{}");
        String alias = createAlias(store);
        Session session = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["verifiedpermissions:GetPolicy","verifiedpermissions:GetPolicyStore",
                    "verifiedpermissions:ListPolicyStoreAliases","verifiedpermissions:GetPolicyStoreAlias"],
                   "Resource":"*"},
                  {"Effect":"Deny","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(ALIAS_ARN_PREFIX + alias));

        batchGetPolicy(session, store).then().statusCode(200);
        denied(batchGetPolicy(session, store, alias));
        listPolicyStoreAliases(session, store).then().statusCode(200);
        denied(listPolicyStoreAliases(session, alias));
    }

    @Test
    void aStoresTagsAreReadForAResourceTagCondition() {
        String blue = createStore("{\"team\":\"blue\"}");
        String red = createStore("{\"team\":\"red\"}");
        Session session = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStore","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");

        getPolicyStore(session, blue).then().statusCode(200).body("policyStoreId", equalTo(blue));
        denied(getPolicyStore(session, red));
    }

    @Test
    void aliasReboundAfterResourceExtractionCannotReachTheUnauthorizedStore() {
        String store = createStore("{}");
        String other = createStore("{}");
        String alias = createAlias(store);
        Session session = assumeRoleWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStore","Resource":"%s"},
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(STORE_ARN_PREFIX + store, ALIAS_ARN_PREFIX + alias));
        AtomicBoolean rebound = rebindAfterLookup(alias, other);

        getPolicyStore(session, alias).then().statusCode(200).body("policyStoreId", equalTo(store));
        assertTrue(rebound.get(), "The alias must change after extraction and before dispatch");
        denied(getPolicyStore(session, alias));
        getPolicyStore(session, store).then().statusCode(200).body("policyStoreId", equalTo(store));
    }

    @Test
    void aliasCreatedAfterAnAbsentLookupCannotAppearDuringDispatch() {
        String store = createStore("{}");
        String alias = createAlias(store);
        accountCall("DeletePolicyStoreAlias", "{\"aliasName\":\"" + alias + "\",\"deletionMode\":\"HardDelete\"}")
                .then().statusCode(200);
        Session session = assumeRoleWith(allow("verifiedpermissions:*", "*"));
        AtomicBoolean rebound = rebindAfterLookup(alias, store);

        getPolicyStore(session, alias).then().statusCode(400).body("__type", containsString("ResourceNotFoundException"));
        assertTrue(rebound.get());
        getPolicyStore(session, alias).then().statusCode(200).body("policyStoreId", equalTo(store));
    }

    @Test
    void sdkReadUsesTheAuthorizedAliasTargetAndReauthorizesTheNextRequest() {
        String store = createStore("{}");
        String other = createStore("{}");
        String alias = createAlias(store);
        String user = "vp-snapshot-" + UUID.randomUUID().toString().substring(0, 8);
        String rootAuth = auth(ACCOUNT, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), rootAuth, user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), rootAuth, user, "read", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStore","Resource":"%s"},
                  {"Effect":"Allow","Action":"verifiedpermissions:GetPolicyStoreAlias","Resource":"%s"}]}"""
                .formatted(STORE_ARN_PREFIX + store, ALIAS_ARN_PREFIX + alias));
        AtomicBoolean rebound = rebindAfterLookup(alias, other);

        try (VerifiedPermissionsClient client = sdkClient(credentials)) {
            assertEquals(store, client.getPolicyStore(request -> request.policyStoreId(alias)).policyStoreId());
            assertTrue(rebound.get());
            assertThrows(AccessDeniedException.class, () -> client.getPolicyStore(request -> request.policyStoreId(alias)));
            assertEquals(store, client.getPolicyStore(request -> request.policyStoreId(store)).policyStoreId());
        }
    }

    @Test
    void sdkAliasLengthValidationIsPreservedWithAuthorizationSnapshots() {
        String user = "vp-alias-input-" + UUID.randomUUID().toString().substring(0, 8);
        String rootAuth = auth(ACCOUNT, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), rootAuth, user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), rootAuth, user, "read",
                allow("verifiedpermissions:*", "*"));
        String prefix = "policy-store-alias/";

        try (VerifiedPermissionsClient client = sdkClient(credentials)) {
            for (int length : new int[]{151, 152, 200}) {
                String alias = prefix + "x".repeat(length - prefix.length());
                ValidationException error = assertThrows(ValidationException.class,
                        () -> client.getPolicyStore(request -> request.policyStoreId(alias)));
                assertEquals(400, error.statusCode());
                assertEquals("aliasName does not satisfy the required constraints.", error.awsErrorDetails().errorMessage());
            }
            String validMissing = prefix + "x".repeat(150 - prefix.length());
            assertThrows(ResourceNotFoundException.class,
                    () -> client.getPolicyStore(request -> request.policyStoreId(validMissing)));
        }
    }

    private VerifiedPermissionsClient sdkClient(UserCredentials credentials) {
        return VerifiedPermissionsClient.builder().endpointOverride(baseUri)
                .region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey()))).build();
    }

    private AtomicBoolean rebindAfterLookup(String alias, String targetStore) {
        AtomicBoolean rebound = new AtomicBoolean();
        doAnswer(invocation -> {
            Object authorized = invocation.callRealMethod();
            if (rebound.compareAndSet(false, true)) {
                service.deleteAlias(JacksonConfig.jsonMapper().createObjectNode()
                        .put("aliasName", alias).put("deletionMode", "HardDelete"), "us-east-1");
                service.createAlias(JacksonConfig.jsonMapper().createObjectNode()
                        .put("aliasName", alias).put("policyStoreId", targetStore), "us-east-1");
            }
            return authorized;
        }).when(resources).findInAccount(eq("policy-store"), eq(List.of(alias)), eq(ACCOUNT), eq("us-east-1"));
        return rebound;
    }

    private static void denied(Response response) {
        response.then().statusCode(400).body("__type", containsString("AccessDeniedException"));
    }

    private static String allow(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource);
    }

    private static Response getPolicyStore(Session session, String policyStoreId) {
        return call(session, "GetPolicyStore", "{\"policyStoreId\":\"" + policyStoreId + "\"}");
    }

    /** A BatchGetPolicy asking for a policy of each store, none of which holds it. */
    private static Response batchGetPolicy(Session session, String... policyStoreIds) {
        StringBuilder requests = new StringBuilder();
        for (String policyStoreId : policyStoreIds) {
            requests.append(requests.isEmpty() ? "" : ",").append("{\"policyStoreId\":\"").append(policyStoreId)
                    .append("\",\"policyId\":\"SPEXAMPLEabcdefg111111\"}");
        }
        return call(session, "BatchGetPolicy", "{\"requests\":[" + requests + "]}");
    }

    private static Response batchIsAuthorized(Session session, String policyStoreId) {
        return call(session, "BatchIsAuthorized", "{\"policyStoreId\":\"" + policyStoreId + "\",\"requests\":[{"
                + "\"principal\":{\"entityType\":\"User\",\"entityId\":\"alice\"},"
                + "\"action\":{\"actionType\":\"Action\",\"actionId\":\"view\"},"
                + "\"resource\":{\"entityType\":\"Photo\",\"entityId\":\"p1\"}}]}");
    }

    private static Response listPolicyStoreAliases(Session session, String policyStoreId) {
        return call(session, "ListPolicyStoreAliases", "{\"filter\":{\"policyStoreId\":\"" + policyStoreId + "\"}}");
    }

    private String createStore(String tags) {
        String id = accountCall("CreatePolicyStore",
                "{\"validationSettings\":{\"mode\":\"OFF\"},\"tags\":" + tags + "}")
                .then().statusCode(200).extract().path("policyStoreId");
        cleanup.register(() -> accountCall("DeletePolicyStore", "{\"policyStoreId\":\"" + id + "\"}")
                .then().statusCode(200));
        return id;
    }

    /** A new alias of {@code store}, as {@code policy-store-alias/<name>}. */
    private String createAlias(String store) {
        String alias = "policy-store-alias/vp-iam-" + UUID.randomUUID().toString().substring(0, 8);
        accountCall("CreatePolicyStoreAlias", "{\"aliasName\":\"" + alias + "\",\"policyStoreId\":\"" + store + "\"}")
                .then().statusCode(200);
        cleanup.register(() -> accountCall("DeletePolicyStoreAlias", "{\"aliasName\":\"" + alias + "\"}")
                .then().statusCode(200));
        return alias;
    }

    /** A session of a new role that its own account may assume, with {@code policy} inline. */
    private Session assumeRoleWith(String policy) {
        int port = baseUri.getPort();
        String roleArn = EnforcementFixtures.createRole(cleanup, port, ACCOUNT, "/",
                "vp-alias-" + UUID.randomUUID().toString().substring(0, 8), policy);
        return EnforcementFixtures.assumeRole(port, ACCOUNT, roleArn);
    }

    /** A call as the account itself, which the cleanup also makes after RestAssured's port is reset. */
    private Response accountCall(String action, String body) {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "verifiedpermissions"))
                .header("X-Amz-Target", "VerifiedPermissions." + action)
                .contentType(CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static Response call(Session session, String action, String body) {
        return given().header("Authorization", auth(session.accessKeyId(), "verifiedpermissions"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .header("X-Amz-Target", "VerifiedPermissions." + action)
                .contentType(CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }
}
