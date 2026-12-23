package io.floci.aws.services.iam;

import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.lessThan;

/**
 * An account's root, signing with the account's id and limited by no service control policy, reaches another account's
 * resource only when that account's resource policy allows it: "AWS allows the request only if both account policy
 * evaluations allow the request" (IAM User Guide, "Cross-account policy evaluation logic"). In its own account it acts
 * whatever the resource's policy says.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class AccountRootAcrossAccountsEnforcementIntegrationTest {

    private static final String OWNER = "264190000001";
    private static final String OTHER = "264190000002";
    private static final String OTHER_ROOT = "arn:aws:iam::" + OTHER + ":root";

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anotherAccountsBucketNeedsABucketPolicyNamingTheRoot() {
        String bucket = bucket(OWNER);
        s3(OWNER).body("held").put("/" + bucket + "/object").then().statusCode(200);

        refused(s3(OTHER).get("/" + bucket + "/object").then());
        refused(s3(OTHER).body("x").put("/" + bucket + "/object").then());
        refused(s3(OTHER).queryParam("list-type", "2").get("/" + bucket).then());

        bucketPolicy(bucket, "Allow", OTHER_ROOT);

        s3(OTHER).get("/" + bucket + "/object").then().statusCode(200).body(equalTo("held"));
        refused(s3(OTHER).body("x").put("/" + bucket + "/object").then());
        s3(OWNER).get("/" + bucket + "/object").then().statusCode(200).body(equalTo("held"));
    }

    @Test
    void aCopyReadsAnotherAccountsObjectOnlyWhereItsBucketPolicyAllowsTheRoot() {
        String source = bucket(OWNER);
        String destination = bucket(OTHER);
        s3(OWNER).body("held").put("/" + source + "/object").then().statusCode(200);

        refused(copy(source, destination));
        s3(OTHER).get("/" + destination + "/copy").then().statusCode(404);

        bucketPolicy(source, "Allow", OTHER_ROOT);

        copy(source, destination).statusCode(200);
        s3(OTHER).get("/" + destination + "/copy").then().statusCode(200).body(equalTo("held"));
    }

    @Test
    void anotherAccountsQueueNeedsAQueuePolicyNamingTheRoot() {
        String name = "root-across-" + UUID.randomUUID();
        String url = sqs(OWNER, "CreateQueue", "{\"QueueName\":\"" + name + "\"}")
                .statusCode(200).extract().path("QueueUrl");
        cleanup.register(() -> sqs(OWNER, "DeleteQueue", "{\"QueueUrl\":\"" + url + "\"}").statusCode(200));
        String send = "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"hello\"}";

        sqs(OTHER, "SendMessage", send).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        sqs(OWNER, "SendMessage", send).statusCode(200);

        sqs(OWNER, "AddPermission", """
                {"QueueUrl":"%s","Label":"other","AWSAccountIds":["%s"],"Actions":["SendMessage"]}"""
                .formatted(url, OTHER)).statusCode(200);

        sqs(OTHER, "SendMessage", send).statusCode(200);
        sqs(OTHER, "ReceiveMessage", "{\"QueueUrl\":\"" + url + "\"}")
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void itsOwnAccountsBucketStaysOpenToTheRootWhateverItsPolicySays() {
        String bucket = bucket(OWNER);
        s3(OWNER).body("held").put("/" + bucket + "/object").then().statusCode(200);

        bucketPolicy(bucket, "Deny", "arn:aws:iam::" + OWNER + ":root");

        s3(OWNER).get("/" + bucket + "/object").then().statusCode(200).body(equalTo("held"));
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(403).body(containsString("AccessDenied"));
    }

    private ValidatableResponse copy(String source, String destination) {
        return s3(OTHER).header("x-amz-copy-source", "/" + source + "/object").put("/" + destination + "/copy").then();
    }

    private String bucket(String account) {
        String bucket = "root-across-" + UUID.randomUUID();
        s3(account).put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> {
            s3(account).delete("/" + bucket + "/object").then().statusCode(204);
            s3(account).delete("/" + bucket + "/copy").then().statusCode(204);
            s3(account).delete("/" + bucket).then().statusCode(204);
        });
        return bucket;
    }

    private void bucketPolicy(String bucket, String effect, String principal) {
        s3(OWNER).queryParam("policy", "").contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},
                  "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(effect, principal, bucket))
                .put("/" + bucket).then().statusCode(lessThan(300));
    }

    private RequestSpecification s3(String account) {
        return given().port(baseUri.getPort()).header("Authorization", auth(account, "s3"));
    }

    private ValidatableResponse sqs(String account, String operation, String body) {
        return given().port(baseUri.getPort()).header("Authorization", auth(account, "sqs"))
                .header("X-Amz-Target", "AmazonSQS." + operation)
                .contentType("application/x-amz-json-1.0").body(body)
                .post("/").then();
    }
}
