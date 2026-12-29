package io.floci.aws.services.identitystore;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Identity Store's requests are checked with the primary Region of the store they are on, and those on a user or a
 * group with the issuers of its external identifiers, as AWS's managed policy
 * AWSIdentityCenterExternalManagementPolicy allows an external provider its own users alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IdentityStoreConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000008";
    private static final String PRIMARY = "eu-central-1";
    private static final String PRIMARY_REGION = "identitystore:PrimaryRegion";
    private static final String OWN = "https://idp.example.com/own";
    private static final String OTHER = "https://idp.example.com/other";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String caller = uniqueName("ids-keys-");
    private UserCredentials credentials;
    private String store;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheInstanceAndTheCaller() {
        String instance = sso("CreateInstance", "{\"Name\":\"keys\"}").then().statusCode(200).extract()
                .path("InstanceArn");
        cleanup.register(() -> sso("DeleteInstance", "{\"InstanceArn\":\"" + instance + "\"}").then().statusCode(200));
        store = sso("DescribeInstance", "{\"InstanceArn\":\"" + instance + "\"}").then().statusCode(200)
                .extract().path("IdentityStoreId");
        credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), caller);
    }

    @Test
    void aStoreIsUsedOnlyWhereItsPrimaryRegionIsAllowed() throws Exception {
        String user = create("CreateUser", "UserName", "UserId");
        String group = create("CreateGroup", "DisplayName", "GroupId");
        String onStore = "{\"IdentityStoreId\":\"" + store + "\"}";
        String onUser = "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user + "\"}";
        String byArn = onUser.replace(store, "arn:aws:identitystore::" + ACCOUNT + ":identitystore/" + store);
        String member = "{\"IdentityStoreId\":\"" + store + "\",\"GroupId\":\"" + group
                + "\",\"MemberId\":{\"UserId\":\"" + user + "\"}}";
        Map<String, String> requests = Map.of("DescribeIdentityStore", onStore, "ListUsers", onStore, "ListGroups",
                onStore, "DescribeUser", onUser, "CreateGroupMembership", member, "UpdateUser",
                update("UserId", user, "title", "\"Lead\""));

        // The Region a request is made in is another key's: the store's primary Region stays its own.
        for (String region : List.of(PRIMARY, "us-east-1")) {
            allow(conditioned("identitystore:*", condition("StringEquals", PRIMARY_REGION, "us-east-1")));
            requests.forEach((operation, body) -> refused(send(region, operation, body), operation));
            refused(send(region, "DescribeUser", byArn), "DescribeUser");
            assertEquals(403, cbor("DescribeUser", Map.of("IdentityStoreId", store, "UserId", user)).statusCode());
        }
        allow(conditioned("identitystore:*", condition("StringEquals", PRIMARY_REGION, PRIMARY)));
        requests.forEach((operation, body) -> send("us-east-1", operation, body).then().statusCode(200));
        send("us-east-1", "DescribeUser", byArn).then().statusCode(200);
        assertEquals(200, cbor("DescribeUser", Map.of("IdentityStoreId", store, "UserId", user)).statusCode());
    }

    @Test
    void aUserIsManagedOnlyByTheProviderThatIssuedItsIdentifiers() {
        managesItsOwnAlone("User", "UserId", create("CreateUser", "UserName", "UserId"),
                create("CreateUser", "UserName", "UserId"), create("CreateUser", "UserName", "UserId"));
    }

    @Test
    void aGroupIsManagedOnlyByTheProviderThatIssuedItsIdentifiers() {
        managesItsOwnAlone("Group", "GroupId", create("CreateGroup", "DisplayName", "GroupId"),
                create("CreateGroup", "DisplayName", "GroupId"), create("CreateGroup", "DisplayName", "GroupId"));
    }

    private void managesItsOwnAlone(String type, String member, String own, String other, String local) {
        admin("Update" + type, update(member, own, "externalIds", issued(OWN))).then().statusCode(200);
        admin("Update" + type, update(member, other, "externalIds", issued(OTHER))).then().statusCode(200);
        String key = "identitystore:" + type + "ExternalIdIssuers";
        String issuer = "arn:aws:identitystore::*:identitystore/" + store + "/provisioningtenant/" + OWN;
        allow(conditioned("identitystore:*", "{\"ForAllValues:ArnEquals\":{\"" + key + "\":[\"" + issuer
                + "\"]},\"Null\":{\"" + key + "\":\"false\"}}"));

        String description = "User".equals(type) ? "title" : "description";
        send(PRIMARY, "Describe" + type, named(member, own)).then().statusCode(200)
                .body("ExternalIds[0].Issuer", equalTo(OWN));
        send(PRIMARY, "Update" + type, update(member, own, description, "\"Lead\"")).then().statusCode(200);
        send(PRIMARY, "Update" + type, update(member, own, "externalIds", issued(OWN))).then().statusCode(200);
        // Whose it is then is said by no page, so a policy on that allows no change of it.
        refused(send(PRIMARY, "Update" + type, update(member, own, "externalIds", issued(OTHER))), "Update" + type);
        for (String another : List.of(other, local)) {
            refused(send(PRIMARY, "Describe" + type, named(member, another)), "Describe" + type);
            refused(send(PRIMARY, "Update" + type, update(member, another, description, "\"Lead\"")), "Update" + type);
            refused(send(PRIMARY, "Update" + type, update(member, another, "externalIds", issued(OWN))),
                    "Update" + type);
            refused(send(PRIMARY, "Delete" + type, named(member, another)), "Delete" + type);
        }
        send(PRIMARY, "Delete" + type, named(member, own)).then().statusCode(200);
    }

    /** botocore's CreateUser and CreateGroup have no external identifiers, so a request's are not read. */
    @Test
    void aCreateGivesNoExternalIdentifiers() {
        String body = ",\"ExternalIds\":[{\"Issuer\":\"" + OWN + "\",\"Id\":\"1\"}]}";
        String user = admin("CreateUser", named("UserName", uniqueName("u-")).replace("}", body)).then()
                .statusCode(200).extract().path("UserId");
        String group = admin("CreateGroup", named("DisplayName", uniqueName("g-")).replace("}", body)).then()
                .statusCode(200).extract().path("GroupId");

        admin("DescribeUser", named("UserId", user)).then().statusCode(200).body("ExternalIds", nullValue());
        admin("DescribeGroup", named("GroupId", group)).then().statusCode(200).body("ExternalIds", nullValue());
    }

    @Test
    void aStackMakesAUserOnlyWhereThePrimaryRegionIsAllowed() {
        String template = """
                {"Resources":{"User":{"Type":"AWS::IdentityStore::User","Properties":{
                  "IdentityStoreId":"%s","UserName":"%s"}}}}""".formatted(store, uniqueName("stack-"));
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String cloudFormation = "{\"Effect\":\"Allow\",\"Action\":\"cloudformation:*\",\"Resource\":\"*\"}";
            allow(cloudFormation, conditioned("identitystore:*", condition("StringEquals", PRIMARY_REGION,
                    "us-east-1")));
            String refused = uniqueName("ids-keys-");
            stacks.createStack(request -> request.stackName(refused).templateBody(template));
            CfnStackWaits.awaitStatus(stacks, refused, "ROLLBACK_COMPLETE");
            assertTrue(stacks.describeStackEvents(request -> request.stackName(refused)).stackEvents().stream()
                    .map(StackEvent::resourceStatusReason).anyMatch(reason -> reason != null
                            && reason.contains("identitystore:CreateUser")), "the refusal names the action");

            allow(cloudFormation, conditioned("identitystore:*", condition("StringEquals", PRIMARY_REGION, PRIMARY)));
            String made = uniqueName("ids-keys-");
            stacks.createStack(request -> request.stackName(made).templateBody(template));
            CfnStackWaits.awaitStatus(stacks, made, "CREATE_COMPLETE");
            CfnStackWaits.deleteStack(stacks, made);
            CfnStackWaits.deleteStack(stacks, refused);
        }
    }

    private String create(String operation, String nameMember, String idMember) {
        return admin(operation, named(nameMember, uniqueName("ids-"))).then().statusCode(200).extract().path(idMember);
    }

    private String named(String member, String value) {
        return "{\"IdentityStoreId\":\"" + store + "\",\"" + member + "\":\"" + value + "\"}";
    }

    private String update(String member, String id, String path, String value) {
        return named(member, id).replace("}", ",\"Operations\":[{\"AttributePath\":\"" + path
                + "\",\"AttributeValue\":" + value + "}]}");
    }

    private static String issued(String issuer) {
        return "[{\"Issuer\":\"" + issuer + "\",\"Id\":\"" + uniqueName("id-") + "\"}]";
    }

    private static String conditioned(String action, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":" + condition
                + "}";
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), caller, "identities",
                policyOf(String.join(",", statements)));
    }

    private Response sso(String operation, String body) {
        return request(auth(ACCOUNT, PRIMARY, "sso"), "SWBExternalService." + operation, body);
    }

    private Response admin(String operation, String body) {
        return request(auth(ACCOUNT, PRIMARY, "identitystore"), "AWSIdentityStore." + operation, body);
    }

    private Response send(String region, String operation, String body) {
        return request(auth(credentials.accessKeyId(), region, "identitystore"), "AWSIdentityStore." + operation, body);
    }

    private Response request(String authorization, String target, String body) {
        return given().port(baseUri.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", target).header("Authorization", authorization).body(body).post("/");
    }

    private Response cbor(String operation, Map<String, String> body) {
        return given().port(baseUri.getPort()).contentType("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .header("Authorization", auth(credentials.accessKeyId(), "us-east-1", "identitystore"))
                .body(CBOR.writeValueAsBytes(body)).post("/service/AWSIdentityStore/operation/" + operation);
    }

    private static void refused(Response response, String operation) {
        response.then().statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: identitystore:" + operation));
    }
}
