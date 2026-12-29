package io.floci.aws.core.common;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;

/**
 * A request signed in its query acts on the resource of the Region it was signed for, the one IAM checks, and leaves
 * the resource of the same name in the default Region alone.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class PresignedRequestRegionIntegrationTest {

    private static final String JSON = "application/x-amz-json-1.0";

    @TestHTTPResource("/")
    URI endpoint;

    @ParameterizedTest
    @CsvSource({"dynamodb,dynamodb:DeleteTable,table/", "backup,backup:DeleteBackupVault,backup-vault:"})
    void aDeletionTakesTheResourceOfTheSignedRegion(String service, String action, String resource) throws Exception {
        String name = "presigned-region-" + UUID.randomUUID().toString().substring(0, 8);
        AwsRequestSigner east = AwsRequestSigner.signedAs("test", "test", service);
        AwsRequestSigner west = east.inRegion("us-west-2");
        String policy = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"%s",
                 "Resource":"arn:aws:%s:us-west-2:000000000000:%s%s"}}""".formatted(action, service, resource, name);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "PresignedRegion", "West", policy)) {
            try {
                send(east, service, "PUT", name).then().statusCode(200);
                send(west, service, "PUT", name).then().statusCode(200);

                sendPresigned(user.signer(service), service, "DELETE", name)
                        .then().body(containsString("not authorized to perform: " + action));
                sendPresigned(user.signer(service).inRegion("us-west-2"), service, "DELETE", name)
                        .then().statusCode(lessThan(300));

                sendPresigned(east, service, "GET", name).then().statusCode(200);
                sendPresigned(west, service, "GET", name).then().statusCode(greaterThanOrEqualTo(400));
            } finally {
                send(east, service, "DELETE", name);
                send(west, service, "DELETE", name);
            }
        }
    }

    private Response send(AwsRequestSigner signer, String service, String method, String name) throws Exception {
        return "dynamodb".equals(service)
                ? SignedRestRequests.send(endpoint, signer, "POST", "/", table(method, name), JSON, target(method))
                : SignedRestRequests.send(endpoint, signer, method, "/backup-vaults/" + name, null, null);
    }

    private Response sendPresigned(AwsRequestSigner signer, String service, String method, String name)
            throws Exception {
        return "dynamodb".equals(service)
                ? SignedRestRequests.sendPresigned(endpoint, signer, "POST", "/", table(method, name), JSON,
                        target(method))
                : SignedRestRequests.sendPresigned(endpoint, signer, method, "/backup-vaults/" + name, null, null);
    }

    private static Map<String, String> target(String method) {
        return Map.of("X-Amz-Target", "DynamoDB_20120810." + switch (method) {
            case "PUT" -> "Create";
            case "DELETE" -> "Delete";
            default -> "Describe";
        } + "Table");
    }

    private static String table(String method, String name) {
        String keys = !"PUT".equals(method) ? "" : """
                ,"KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],"BillingMode":"PAY_PER_REQUEST",
                "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}]""";
        return "{\"TableName\":\"" + name + "\"" + keys + "}";
    }
}
