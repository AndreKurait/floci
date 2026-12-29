package io.floci.aws.services.connect;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** The condition keys of Amazon Connect's requests on an instance. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ConnectConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000006";
    private static final String RECORDINGS = "CALL_RECORDINGS";
    private static final String TRANSCRIPTS = "CHAT_TRANSCRIPTS";

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = EnforcementFixtures.uniqueName("connect-keys-");
    private String key;

    @BeforeEach
    void createTheUser() {
        key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user).accessKeyId();
    }

    /** "The following sample policy denies all connect actions for the instance with instanceId", with its keys. */
    @Test
    void anInstanceIsDeniedByItsIdHoweverARequestNamesIt() {
        ExtractableResponse<Response> denied = createInstance();
        String id = denied.path("Id");
        String other = createInstance().path("Id");
        allow(statement("Allow", "connect:*", "*"), conditioned("Deny", "connect:*", "connect:instanceId", id));

        for (String named : List.of(id, denied.<String>path("Arn"))) {
            refused(as(key).get("/instance/{id}", named), "DescribeInstance");
            refused(as(key).get("/instance/{id}/attributes", named), "ListInstanceAttributes");
            refused(as(key).body("{\"Value\":\"true\"}").post("/instance/{id}/attribute/CONTACT_LENS", named),
                    "UpdateInstanceAttribute");
            refused(as(key).delete("/instance/{id}", named), "DeleteInstance");
        }
        as(key).get("/instance/{id}", other).then().statusCode(200);
        as(key).body("{\"Value\":\"true\"}").post("/instance/{id}/attribute/CONTACT_LENS", other).then()
                .statusCode(200);
    }

    @Test
    void anAttributeIsChangedOnlyWhereItsTypeIsAllowed() {
        String id = createInstance().path("Id");
        allow(conditioned("Allow", "connect:*", "connect:AttributeType", "CONTACT_LENS"));

        as(key).body("{\"Value\":\"true\"}").post("/instance/{id}/attribute/CONTACT_LENS", id).then().statusCode(200);
        as(key).get("/instance/{id}/attribute/CONTACT_LENS", id).then().statusCode(200);
        refused(as(key).body("{\"Value\":\"true\"}").post("/instance/{id}/attribute/INBOUND_CALLS", id),
                "UpdateInstanceAttribute");
        refused(as(key).get("/instance/{id}/attribute/INBOUND_CALLS", id), "DescribeInstanceAttribute");
    }

    @Test
    void aStorageConfigurationIsMadeAndChangedOnlyWhereItsResourceTypeIsAllowed() {
        String id = createInstance().path("Id");
        String recordings = associate(ACCOUNT, id, RECORDINGS).then().statusCode(200).extract().path("AssociationId");
        allow(conditioned("Allow", "connect:*", "connect:StorageResourceType", TRANSCRIPTS));

        refused(associate(key, id, RECORDINGS), "AssociateInstanceStorageConfig");
        String transcripts = associate(key, id, TRANSCRIPTS).then().statusCode(200).extract().path("AssociationId");
        String config = "/instance/{id}/storage-config/{config}?resourceType={type}";
        refused(as(key).get(config, id, recordings, RECORDINGS), "DescribeInstanceStorageConfig");
        as(key).get(config, id, transcripts, TRANSCRIPTS).then().statusCode(200);
        refused(as(key).body(storage(null)).post(config, id, recordings, RECORDINGS), "UpdateInstanceStorageConfig");
        as(key).body(storage(null)).post(config, id, transcripts, TRANSCRIPTS).then().statusCode(200);
        refused(as(key).delete(config, id, recordings, RECORDINGS), "DisassociateInstanceStorageConfig");
        as(key).delete(config, id, transcripts, TRANSCRIPTS).then().statusCode(200);
    }

    private Response associate(String accessKey, String id, String type) {
        return as(accessKey).body(storage(type)).put("/instance/{id}/storage-config", id);
    }

    private static String storage(String type) {
        return "{" + (type == null ? "" : "\"ResourceType\":\"" + type + "\",") + """
                "StorageConfig": {"StorageType": "S3", "S3Config": {"BucketName": "calls", "BucketPrefix": "p"}}}""";
    }

    private ExtractableResponse<Response> createInstance() {
        ExtractableResponse<Response> made = as(ACCOUNT).body("""
                {"IdentityManagementType": "CONNECT_MANAGED", "InstanceAlias": "%s", "InboundCallsEnabled": false,
                 "OutboundCallsEnabled": false}""".formatted(EnforcementFixtures.uniqueName("keys-")))
                .put("/instance").then().statusCode(200).extract();
        String id = made.path("Id");
        cleanup.register(() -> as(ACCOUNT).delete("/instance/{id}", id).then().statusCode(200));
        return made;
    }

    private static String conditioned(String effect, String action, String conditionKey, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + condition("StringEquals", conditionKey, value) + "}";
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "connect",
                policyOf(String.join(",", statements)));
    }

    private RequestSpecification as(String accessKey) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKey, "connect"))
                .contentType("application/json");
    }

    private static void refused(Response response, String operation) {
        response.then().statusCode(403).body(containsString("is not authorized to perform: connect:" + operation));
    }
}
