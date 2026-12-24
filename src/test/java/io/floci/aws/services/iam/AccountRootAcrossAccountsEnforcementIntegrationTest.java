package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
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
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.queueArn;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.lessThan;

/**
 * An account's root, signing with the account's id and limited by no service control policy, reaches another account's
 * resource only when that account's resource policy allows it: "AWS allows the request only if both account policy
 * evaluations allow the request" (IAM User Guide, "Cross-account policy evaluation logic"). In its own account it needs
 * no resource policy's allow, but an explicit deny in one refuses it as anyone else. A KMS key is the one resource
 * whose policy has to allow it there too: "No AWS principal, including the account root user or key creator, has any
 * permissions to a KMS key unless they are explicitly allowed, and never denied, in a key policy, IAM policy, or grant"
 * (KMS developer guide, "Key policies in AWS KMS").
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class AccountRootAcrossAccountsEnforcementIntegrationTest {

    private static final String OWNER = "264190000001";
    private static final String OTHER = "264190000002";
    private static final String STRANGER = "264190000003";
    private static final String OWNER_ROOT = "arn:aws:iam::" + OWNER + ":root";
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
    void anotherAccountsTopicLeavesASubscriberItsOwnSubscription() {
        String topic = EnforcementFixtures.createTopic(cleanup, port(), auth(OWNER, "sns"), uniqueName("root-across"));
        String queue = EnforcementFixtures.createQueue(cleanup, port(), auth(OTHER, "sqs"), uniqueName("root-across"));
        query("sns", OWNER, "AddPermission", "TopicArn", topic, "Label", "other", "AWSAccountId.member.1", OTHER,
                "ActionName.member.1", "Subscribe").statusCode(200);
        String subscription = query("sns", OTHER, "Subscribe", "TopicArn", topic, "Protocol", "sqs",
                "Endpoint", queueArn("us-east-1", queue)).statusCode(200)
                .extract().path("SubscribeResponse.SubscribeResult.SubscriptionArn");
        String[] itself = {"SubscriptionArn", subscription};
        String[] raw = {"SubscriptionArn", subscription, "AttributeName", "RawMessageDelivery",
                "AttributeValue", "true"};
        String user = userOf(OTHER);
        String allowed = userOf(OTHER, "sns:GetSubscriptionAttributes");

        for (String caller : new String[] {STRANGER, user}) {
            query("sns", caller, "GetSubscriptionAttributes", itself).statusCode(403);
            query("sns", caller, "SetSubscriptionAttributes", raw).statusCode(403);
            query("sns", caller, "Unsubscribe", itself).statusCode(403);
        }
        for (String caller : new String[] {OTHER, OWNER, allowed}) {
            query("sns", caller, "GetSubscriptionAttributes", itself).statusCode(200);
        }
        query("sns", allowed, "Unsubscribe", itself).statusCode(403);
        query("sns", OTHER, "SetSubscriptionAttributes", raw).statusCode(200);
        query("sns", OTHER, "Unsubscribe", itself).statusCode(200);
    }

    @Test
    void aDelegationRequestForAnotherAccountIsCreatedOnTheCreatorsOwnPolicies() {
        query("iam", OTHER, "CreateDelegationRequest", delegationFor(OWNER)).statusCode(200);
        query("iam", userOf(OTHER, "iam:CreateDelegationRequest"), "CreateDelegationRequest", delegationFor(OWNER))
                .statusCode(200);
        query("iam", userOf(OTHER), "CreateDelegationRequest", delegationFor(OWNER)).statusCode(403);
    }

    @Test
    void anotherAccountsUserIsNotTheRootsToSimulate() {
        String user = uniqueName("root-across");
        EnforcementFixtures.createUser(cleanup, port(), auth(OWNER, "iam"), user);
        String[] simulation = {"PolicySourceArn", "arn:aws:iam::" + OWNER + ":user/" + user,
                "ActionNames.member.1", "iam:GetUser"};

        query("iam", OTHER, "SimulatePrincipalPolicy", simulation).statusCode(403);
        query("iam", OWNER, "SimulatePrincipalPolicy", simulation).statusCode(200);
    }

    @Test
    void itsOwnAccountsBucketRefusesTheRootWhatItsPolicyDenies() {
        String bucket = bucket(OWNER);
        s3(OWNER).body("held").put("/" + bucket + "/object").then().statusCode(200);

        bucketPolicy(bucket, "Deny", OWNER_ROOT);

        refused(s3(OWNER).get("/" + bucket + "/object").then());
        s3(OWNER).body("held").put("/" + bucket + "/object").then().statusCode(200);
        refused(copyOf(bucket, OWNER));

        s3(OWNER).queryParam("policy", "").delete("/" + bucket).then().statusCode(204);
        s3(OWNER).get("/" + bucket + "/object").then().statusCode(200).body(equalTo("held"));
    }

    @Test
    void aForwardingHeaderDoesNotMakeTheRootsPlainHttpRequestSecure() {
        String bucket = bucket(OWNER);
        s3(OWNER).body("held").put("/" + bucket + "/object").then().statusCode(200);

        denyTransport(bucket, false);
        refused(claimingHttps().get("/" + bucket + "/object").then());

        denyTransport(bucket, true);
        claimingHttps().get("/" + bucket + "/object").then().statusCode(200).body(equalTo("held"));
    }

    // Catches: a queue nobody can use or repair, as its policy denies everyone; only the root may replace the policy.
    @Test
    void aQueuePolicyThatDeniesEveryoneLeavesTheRootToReplaceIt() {
        String url = sqs(OWNER, "CreateQueue", "{\"QueueName\":\"" + uniqueName("root-across") + "\"}")
                .statusCode(200).extract().path("QueueUrl");
        cleanup.register(() -> sqs(OWNER, "DeleteQueue", "{\"QueueUrl\":\"" + url + "\"}").statusCode(200));
        String user = userOf(OWNER, "sqs:*");
        String itself = "{\"QueueUrl\":\"" + url + "\",\"AttributeNames\":[\"Policy\"]}";
        String send = "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"hello\"}";
        String unlock = "{\"QueueUrl\":\"" + url + "\",\"Attributes\":{\"Policy\":\"\"}}";
        sqs(OWNER, "SetQueueAttributes", "{\"QueueUrl\":\"" + url + "\",\"Attributes\":{\"Policy\":\""
                + quoted(principalStatement("Deny", "\"*\"", "sqs:*", queueArn("us-east-1", url))) + "\"}}")
                .statusCode(200);

        for (String caller : new String[] {OWNER, user}) {
            sqs(caller, "SendMessage", send).statusCode(400).body("__type", equalTo("AccessDeniedException"));
            sqs(caller, "DeleteQueue", itself).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        }
        sqs(user, "SetQueueAttributes", unlock).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        sqs(OTHER, "SetQueueAttributes", unlock).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        assertThat(sqs(OWNER, "GetQueueAttributes", itself).statusCode(200).extract().asString(),
                containsString("Deny"));

        sqs(OWNER, "SetQueueAttributes", unlock).statusCode(200);
        sqs(OWNER, "SendMessage", send).statusCode(200);
    }

    @Test
    void itsOwnAccountsKeyRefusesTheRootWhatItsPolicyDenies() {
        String key = createKey();
        String encrypt = "{\"KeyId\":\"" + key + "\",\"Plaintext\":\"aGVsZA==\"}";
        kms("Encrypt", encrypt).statusCode(200);

        putKeyPolicy(OWNER, key, principalStatement("Allow", principalOf(OWNER_ROOT), "kms:*", "*") + ","
                + principalStatement("Deny", principalOf(OWNER_ROOT), "kms:Encrypt", "*")).statusCode(200);

        denied(kms("Encrypt", encrypt));
        kms("DescribeKey", "{\"KeyId\":\"" + key + "\"}").statusCode(200);
    }

    // Catches: a key policy that does not allow the root leaving it every operation on the key, as the default
    // policy does; the guide says "Unless the key policy explicitly allows it" the root has no permission to a key.
    @Test
    void aKeyPolicyNotAllowingTheRootRefusesItTheKeyUntilAnAllowedPrincipalRestoresIt() {
        String user = uniqueName("root-across");
        String userKey = EnforcementFixtures.createUser(cleanup, port(), auth(OWNER, "iam"), user).accessKeyId();
        String key = createKey();
        String named = "{\"KeyId\":\"" + key + "\"}";
        String encrypt = "{\"KeyId\":\"" + key + "\",\"Plaintext\":\"aGVsZA==\"}";
        String restore = principalStatement("Allow", principalOf(OWNER_ROOT), "kms:*", "*");
        kms("Encrypt", encrypt).statusCode(200);
        putKeyPolicy(OWNER, key, principalStatement("Allow",
                principalOf("arn:aws:iam::" + OWNER + ":user/" + user), "kms:*", "*")).statusCode(200);

        denied(kms("Encrypt", encrypt));
        denied(kms("DescribeKey", named));
        denied(kms("GetKeyPolicy", named));
        denied(kms("ScheduleKeyDeletion", named));
        denied(putKeyPolicy(OWNER, key, restore));
        kms("CreateKey", "{}").statusCode(200);
        kms("ListKeys", "{}").statusCode(200);
        kms("GenerateRandom", "{\"NumberOfBytes\":8}").statusCode(200);

        kms(userKey, "Encrypt", encrypt).statusCode(200);
        putKeyPolicy(userKey, key, restore).statusCode(200);
        kms("Encrypt", encrypt).statusCode(200);
        kms("DescribeKey", named).statusCode(200);
    }

    @Test
    void aKeyPolicyAllowingTheRootOneActionRefusesItTheOthers() {
        String key = createKey();
        String encrypt = "{\"KeyId\":\"" + key + "\",\"Plaintext\":\"aGVsZA==\"}";
        // It leaves its caller no later PutKeyPolicy, which KMS refuses unless the request says to skip that check.
        kms("PutKeyPolicy", "{\"KeyId\":\"" + key + "\",\"PolicyName\":\"default\",\"Policy\":\""
                + quoted(principalStatement("Allow", principalOf(OWNER), "kms:Encrypt", "*"))
                + "\",\"BypassPolicyLockoutSafetyCheck\":true}").statusCode(200);

        kms("Encrypt", encrypt).statusCode(200);
        denied(kms("DescribeKey", "{\"KeyId\":\"" + key + "\"}"));
        denied(kms("GenerateDataKey", "{\"KeyId\":\"" + key + "\",\"KeySpec\":\"AES_256\"}"));
    }

    @Test
    void aGrantNamingTheRootGivesItTheKeyOnlyForTheOperationsItNames() {
        String user = uniqueName("root-across");
        String userKey = EnforcementFixtures.createUser(cleanup, port(), auth(OWNER, "iam"), user).accessKeyId();
        String key = createKey();
        String encrypt = "{\"KeyId\":\"" + key + "\",\"Plaintext\":\"aGVsZA==\"}";
        putKeyPolicy(OWNER, key, principalStatement("Allow",
                principalOf("arn:aws:iam::" + OWNER + ":user/" + user), "kms:*", "*")).statusCode(200);
        denied(kms("Encrypt", encrypt));

        kms(userKey, "CreateGrant", "{\"KeyId\":\"" + key + "\",\"GranteePrincipal\":\"" + OWNER_ROOT
                + "\",\"Operations\":[\"Encrypt\"]}").statusCode(200);

        kms("Encrypt", encrypt).statusCode(200);
        denied(kms("DescribeKey", "{\"KeyId\":\"" + key + "\"}"));
    }

    // Catches: the root using an AWS managed key directly; its policy gives the account's root only the metadata
    // actions, and use of the key only through the service that created it.
    @Test
    void anAwsManagedKeyLeavesTheRootItsMetadataAndNoDirectUse() {
        String ebs = "{\"KeyId\":\"alias/aws/ebs\"}";

        String keyId = kms("DescribeKey", ebs).statusCode(200).extract().path("KeyMetadata.KeyId");
        kms("GetKeyPolicy", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200);
        denied(kms("Encrypt", "{\"KeyId\":\"alias/aws/ebs\",\"Plaintext\":\"aGVsZA==\"}"));
    }

    private String createKey() {
        return kms("CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.KeyId");
    }

    private static String principalOf(String principal) {
        return "{\"AWS\":\"" + principal + "\"}";
    }

    private ValidatableResponse putKeyPolicy(String caller, String key, String statements) {
        return kms(caller, "PutKeyPolicy", "{\"KeyId\":\"" + key + "\",\"PolicyName\":\"default\",\"Policy\":\""
                + quoted(statements) + "\"}");
    }

    private static void denied(ValidatableResponse response) {
        response.statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    private static String principalStatement(String effect, String principal, String action, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}";
    }

    /** The policy of {@code statements}, escaped to stand in a JSON string. */
    private static String quoted(String statements) {
        return policyOf(statements).replace("\"", "\\\"");
    }

    private ValidatableResponse kms(String operation, String body) {
        return kms(OWNER, operation, body);
    }

    private ValidatableResponse kms(String caller, String operation, String body) {
        return given().port(baseUri.getPort()).header("Authorization", auth(caller, "kms"))
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType("application/x-amz-json-1.1").body(body)
                .post("/").then();
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(403).body(containsString("AccessDenied"));
    }

    /** The access key of a new user of {@code account}, whose one policy allows {@code actions} on everything. */
    private String userOf(String account, String... actions) {
        String name = uniqueName("root-across");
        String key = EnforcementFixtures.createUser(cleanup, port(), auth(account, "iam"), name).accessKeyId();
        for (String action : actions) {
            EnforcementFixtures.putUserPolicy(port(), auth(account, "iam"), name, "allow",
                    policyOf(statement("Allow", action, "*")));
        }
        return key;
    }

    private static String[] delegationFor(String account) {
        return new String[] {"Version", "2010-05-08", "Description", "Set up the integration",
                "NotificationChannel", "arn:aws:sns:us-east-1:" + OTHER + ":partner-notifications",
                "RequestorWorkflowId", uniqueName("workflow"), "SessionDuration", "3600", "OwnerAccountId", account,
                "Permissions.PolicyTemplateArn", "arn:aws:iam::partner:policy/template/example"};
    }

    private ValidatableResponse query(String service, String caller, String action, String... parameters) {
        return EnforcementFixtures.query(port(), auth(caller, service), action, parameters);
    }

    private int port() {
        return baseUri.getPort();
    }

    /** A copy within {@code bucket}, which reads its source as the caller. */
    private ValidatableResponse copyOf(String bucket, String account) {
        return s3(account).header("x-amz-copy-source", "/" + bucket + "/object").put("/" + bucket + "/copy").then();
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

    /** Denies everyone reading {@code bucket} over TLS, or without it, as {@code secure} says. */
    private void denyTransport(String bucket, boolean secure) {
        s3(OWNER).queryParam("policy", "").contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::%s/*","Condition":{"Bool":{"aws:SecureTransport":"%s"}}}]}"""
                .formatted(bucket, secure)).put("/" + bucket).then().statusCode(lessThan(300));
    }

    private RequestSpecification claimingHttps() {
        return s3(OWNER).header("Forwarded", "proto=https").header("X-Forwarded-Proto", "https");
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
