package io.floci.aws.services.athena;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.AthenaException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An Athena request sent as REST-JSON is checked against the caller's policies as the action of the
 * operation its route names, on the workgroup its path, its query string or its body names, each read from
 * where the model puts it, as the same request sent as JSON 1.1 is. An untag request is checked with the
 * tag keys its query string lists.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AthenaRestJsonIamIntegrationTest {

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "athena");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void callerWithoutPermissionsIsRefused() throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-")) {
            denied(send(user.signer("athena"), "GET", "/workgroups", null), "athena:ListWorkGroups");
            denied(send(user.signer("athena"), "GET", "/workgroups/primary", null), "athena:GetWorkGroup");
            denied(send(user.signer("athena"), "GET", "/data-catalogs/AwsDataCatalog/databases/sales", null),
                    "athena:GetDatabase");
        }
    }

    @Test
    void aWorkGroupScopedAllowReadsThatWorkGroupAndRefusesAnother() throws Exception {
        String allowed = createWorkGroup();
        String other = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                allow("\"athena:GetWorkGroup\"", "arn:aws:athena:*:*:workgroup/" + allowed))) {
            send(user.signer("athena"), "GET", "/workgroups/" + allowed, null).then().statusCode(200)
                    .body("WorkGroup.Name", equalTo(allowed));
            try (AthenaClient legacy = AwsTestClients.create(AthenaClient.builder(),
                    user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1)) {
                assertEquals(allowed, legacy.getWorkGroup(r -> r.workGroup(allowed)).workGroup().name());
                AthenaException denied = assertThrows(AthenaException.class,
                        () -> legacy.getWorkGroup(r -> r.workGroup(other)));
                assertEquals(400, denied.statusCode());
                assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            }
            denied(send(user.signer("athena"), "GET", "/workgroups/" + other, null), "athena:GetWorkGroup");
            denied(send(user.signer("athena"), "DELETE", "/workgroups/" + allowed, null), "athena:DeleteWorkGroup");
        } finally {
            deleteWorkGroups(allowed, other);
        }
    }

    @Test
    void preparedStatementRoutesAuthorizeThePathWorkGroupAndPreserveDeniedState() throws Exception {
        String allowed = createWorkGroup();
        String other = createWorkGroup();
        String allowedPath = "/workgroups/" + allowed + "/prepared-statements";
        String otherPath = "/workgroups/" + other + "/prepared-statements";
        String actions = "\"athena:CreatePreparedStatement\",\"athena:GetPreparedStatement\","
                + "\"athena:UpdatePreparedStatement\",\"athena:DeletePreparedStatement\","
                + "\"athena:BatchGetPreparedStatement\"";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-prepared-", "access",
                allow("[" + actions + "]", "arn:aws:athena:*:*:workgroup/" + allowed))) {
            AwsRequestSigner signer = user.signer("athena");
            String body = "{\"StatementName\":\"saved\",\"QueryStatement\":\"SELECT 1\",\"WorkGroup\":\""
                    + other + "\"}";
            denied(send(signer, "POST", otherPath, body.replace(other, allowed)), "athena:CreatePreparedStatement");
            send(signer, "POST", allowedPath, body).then().statusCode(200);
            send(admin, "GET", otherPath + "/saved", null).then().statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"));
            send(signer, "GET", allowedPath + "/saved", null).then().statusCode(200)
                    .body("PreparedStatement.QueryStatement", equalTo("SELECT 1"));
            denied(send(signer, "GET", otherPath + "/saved", null), "athena:GetPreparedStatement");
            denied(send(signer, "PATCH", otherPath + "/saved", "{\"QueryStatement\":\"SELECT 9\"}"),
                    "athena:UpdatePreparedStatement");
            send(signer, "PATCH", allowedPath + "/saved",
                    "{\"QueryStatement\":\"SELECT 2\",\"WorkGroup\":\"" + other + "\"}").then().statusCode(200);
            send(signer, "POST", "/workgroups/" + allowed + "/batch-get-prepared-statements",
                    "{\"PreparedStatementNames\":[\"saved\"]}").then().statusCode(200)
                    .body("PreparedStatements.QueryStatement", equalTo(List.of("SELECT 2")));
            denied(send(signer, "POST", "/workgroups/" + other + "/batch-get-prepared-statements",
                    "{\"PreparedStatementNames\":[\"saved\"]}"), "athena:BatchGetPreparedStatement");
            denied(send(signer, "DELETE", otherPath + "/saved", null), "athena:DeletePreparedStatement");
            send(admin, "GET", allowedPath + "/saved", null).then().statusCode(200)
                    .body("PreparedStatement.QueryStatement", equalTo("SELECT 2"));
            send(signer, "DELETE", allowedPath + "/saved", null).then().statusCode(200);
        } finally {
            deleteWorkGroups(allowed, other);
        }
    }

    @Test
    void aWorkGroupInTheQueryStringIsTheOneChecked() throws Exception {
        String allowed = createWorkGroup();
        String other = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                allow("\"athena:ListNamedQueries\"", "arn:aws:athena:*:*:workgroup/" + allowed))) {
            send(user.signer("athena"), "GET", "/named-queries?WorkGroup=" + allowed, null).then().statusCode(200);
            try (AthenaClient legacy = AwsTestClients.create(AthenaClient.builder(),
                    user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1)) {
                assertEquals(List.of(), legacy.listNamedQueries(r -> r.workGroup(allowed)).namedQueryIds());
                AthenaException denied = assertThrows(AthenaException.class,
                        () -> legacy.listNamedQueries(r -> r.workGroup(other)));
                assertEquals(400, denied.statusCode());
                assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            }
            denied(send(user.signer("athena"), "GET", "/named-queries?WorkGroup=" + other, null),
                    "athena:ListNamedQueries");
        } finally {
            deleteWorkGroups(allowed, other);
        }
    }

    @Test
    void aWorkGroupInTheBodyIsTheOneCheckedAndTheOneUsed() throws Exception {
        String allowed = createWorkGroup();
        String other = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                allow("\"athena:CreateNamedQuery\"", "arn:aws:athena:*:*:workgroup/" + allowed))) {
            denied(send(user.signer("athena"), "POST", "/named-queries", namedQuery(other)),
                    "athena:CreateNamedQuery");

            // A query parameter is no place for a body member: naming another workgroup there moves nothing.
            String id = send(user.signer("athena"), "POST", "/named-queries?WorkGroup=" + other, namedQuery(allowed))
                    .then().statusCode(200)
                    .extract().path("NamedQueryId");
            send(admin, "GET", "/named-queries/" + id, null).then().statusCode(200)
                    .body("NamedQuery.WorkGroup", equalTo(allowed));
        } finally {
            deleteWorkGroups(allowed, other);
        }
    }

    @Test
    void anUntagRequestIsCheckedWithTheKeysItsQueryStringLists() throws Exception {
        String workGroup = createWorkGroup();
        String arn = "arn:aws:athena:us-east-1:000000000000:workgroup/" + workGroup;
        send(admin, "POST", "/tags/" + arn, "{\"Tags\":[{\"Key\":\"owner\",\"Value\":\"Alice\"},"
                + "{\"Key\":\"env\",\"Value\":\"dev\"},{\"Key\":\"team\",\"Value\":\"data\"}]}")
                .then().statusCode(200);
        String untagAnyKeyButOwner = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"athena:UntagResource\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"athena:UntagResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                untagAnyKeyButOwner)) {
            denied(send(user.signer("athena"), "DELETE", "/tags/" + arn + "?TagKeys=env&TagKeys=owner", null),
                    "athena:UntagResource");

            send(user.signer("athena"), "DELETE", "/tags/" + arn + "?TagKeys=env&TagKeys=team", null)
                    .then().statusCode(200);
            send(admin, "GET", "/tags/" + arn, null).then().statusCode(200)
                    .body("Tags.Key", equalTo(List.of("owner")));
        } finally {
            deleteWorkGroups(workGroup);
        }
    }

    /**
     * IAM reads a body labelled CBOR as CBOR and one labelled gzip as gzip, so it finds no workgroup in a plain
     * JSON one, and a caller allowed it everywhere passes. The route refuses that body rather than create the query
     * in the workgroup IAM never saw.
     */
    @Test
    void aJsonBodyLabelledAsAnotherFormNamesNoWorkGroupPastIam() throws Exception {
        String other = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                allow("\"athena:CreateNamedQuery\"", "*"))) {
            for (String cbor : List.of("application/cbor", "Application/X-Amz-Cbor-1.1")) {
                SignedRestRequests.send(endpoint, user.signer("athena"), "POST", "/named-queries",
                                namedQuery(other), cbor)
                        .then().statusCode(400)
                        .body("__type", equalTo("SerializationException"));
            }
            for (String gzip : List.of("gzip", "x-gzip")) {
                SignedRestRequests.send(endpoint, user.signer("athena"), "POST", "/named-queries",
                                namedQuery(other), "application/json", Map.of("Content-Encoding", gzip))
                        .then().statusCode(400)
                        .body("__type", equalTo("SerializationException"));
            }
            send(admin, "GET", "/named-queries?WorkGroup=" + other, null).then().statusCode(200)
                    .body("NamedQueryIds", empty());
        } finally {
            deleteWorkGroups(other);
        }
    }

    /** A string past the length IAM's mapper reads leaves IAM no body, so the route refuses that body too. */
    @Test
    void aBodyPastIamsParserLimitsNamesNoWorkGroupPastIam() throws Exception {
        String other = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-", "access",
                allow("\"athena:CreateNamedQuery\"", "*"))) {
            String padded = "{\"Padding\":\"" + "x".repeat(20_000_001) + "\"," + namedQuery(other).substring(1);

            send(user.signer("athena"), "POST", "/named-queries", padded)
                    .then().statusCode(400)
                    .body("__type", equalTo("SerializationException"));
            send(admin, "GET", "/named-queries?WorkGroup=" + other, null).then().statusCode(200)
                    .body("NamedQueryIds", empty());
        } finally {
            deleteWorkGroups(other);
        }
    }

    @Test
    void aHeadRequestReachesNoReadRouteUnchecked() throws Exception {
        String workGroup = createWorkGroup();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "athena-rest-")) {
            // No operation has a HEAD route, so enforcement refuses one on every path alike, before Athena's own 404: the
            // status of a read would tell a caller without permissions which workgroups exist.
            for (String path : List.of("/workgroups", "/workgroups/" + workGroup, "/workgroups/no-such-group",
                    "/query-executions", "/data-catalogs/AwsDataCatalog")) {
                send(user.signer("athena"), "HEAD", path, null).then().statusCode(405);
            }
        } finally {
            deleteWorkGroups(workGroup);
        }
    }

    private static String namedQuery(String workGroup) {
        return "{\"Name\":\"q\",\"Database\":\"default\",\"QueryString\":\"SELECT 1\",\"WorkGroup\":\""
                + workGroup + "\"}";
    }

    private void deleteWorkGroups(String... names) throws Exception {
        for (String name : names) {
            send(admin, "DELETE", "/workgroups/" + name + "?RecursiveDeleteOption=true", null).then().statusCode(200);
        }
    }

    private String createWorkGroup() throws Exception {
        String name = "rest-iam-" + UUID.randomUUID().toString().substring(0, 8);
        send(admin, "POST", "/workgroups", "{\"Name\":\"" + name + "\"}").then().statusCode(200);
        return name;
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}
