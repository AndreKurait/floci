package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack in us-east-1 with an {@code AWS::KMS::ReplicaKey} of a key in us-west-2. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationKmsReplicaKeyIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REPLICA = "us-east-1";
    private static final String PRIMARY = "us-west-2";
    private static final String REPLICATE = allow("kms:ReplicateKey", "kms:CreateKey", "kms:TagResource");
    private static final String BEFORE = "\"Description\":\"one\",\"PendingWindowInDays\":7,"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"}]";
    private static final String AFTER = "\"Description\":\"two\",\"Enabled\":false,"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    @Test
    void aReplicaIsMadeChangedReplacedAndScheduledForDeletionWithTheStack() {
        JsonPath primary = primary();
        deploy("CreateStack", root, template(primary, "first", BEFORE, ""), "CREATE_COMPLETE");
        String id = output("Id");
        assertEquals(primary.getString("KeyMetadata.KeyId"), id);
        assertEquals(id, output("KeyId"));
        assertEquals(key(id).getString("KeyMetadata.Arn"), output("Arn"));
        assertEquals("REPLICA", key(id).getString("KeyMetadata.MultiRegionConfiguration.MultiRegionKeyType"));
        assertBefore(id);

        deploy("UpdateStack", root, template(primary, "second", AFTER, CfnStackWaits.failingResourceAfter("Key")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(id);

        deploy("UpdateStack", root, template(primary, "second", AFTER, ""), "UPDATE_COMPLETE");
        assertEquals("two", key(id).getString("KeyMetadata.Description"));
        assertEquals("Disabled", key(id).getString("KeyMetadata.KeyState"));
        assertThat(policy(id), containsString("second"));
        assertEquals(List.of("new"), tags(id));

        deploy("UpdateStack", root, template(primary, "second", "\"PendingWindowInDays\":7", ""), "UPDATE_COMPLETE");
        assertEquals("", key(id).getString("KeyMetadata.Description"));
        assertEquals("Enabled", key(id).getString("KeyMetadata.KeyState"));
        assertEquals(List.of(), tags(id));

        deploy("UpdateStack", root, template(primary(), "second", "\"PendingWindowInDays\":8", ""),
                "UPDATE_COMPLETE");
        String replacement = output("Id");
        assertNotEquals(id, replacement);
        assertEquals("PendingDeletion", key(id).getString("KeyMetadata.KeyState"));

        deleteStack(root);
        assertEquals("PendingDeletion", key(replacement).getString("KeyMetadata.KeyState"));
        assertEquals(8, Math.round((key(replacement).getDouble("KeyMetadata.DeletionDate")
                - System.currentTimeMillis() / 1000.0) / 86400));
    }

    @Test
    void aCallerWhoMayNotReplicateThePrimaryKeyMakesNoReplica() {
        JsonPath primary = primary();

        assertCreateRefused(caller(STACKS_ONLY, allow("kms:CreateKey", "kms:TagResource")),
                template(primary, "first", BEFORE, ""), "kms:ReplicateKey", primary.getString("KeyMetadata.Arn"));

        kms(REPLICA, "DescribeKey", "{\"KeyId\":\"" + primary.getString("KeyMetadata.KeyId") + "\"}", 400);
    }

    @Test
    void aCallerWhoMayCreateKeysInThePrimaryRegionAloneMakesNoReplica() {
        JsonPath primary = primary();

        assertCreateRefused(caller(STACKS_ONLY, allow("kms:ReplicateKey", "kms:TagResource"), """
                {"Effect":"Allow","Action":"kms:CreateKey","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestedRegion":"%s"}}}""".formatted(PRIMARY)),
                template(primary, "first", BEFORE, ""), "kms:CreateKey", "kms:CreateKey");

        kms(REPLICA, "DescribeKey", "{\"KeyId\":\"" + primary.getString("KeyMetadata.KeyId") + "\"}", 400);
    }

    @Test
    void aCallerWhoMayNotTagMakesAReplicaWithoutTagsOnly() {
        JsonPath primary = primary();
        Map<String, String> caller = caller(STACKS_ONLY, allow("kms:ReplicateKey", "kms:CreateKey"));

        assertCreateRefused(caller, template(primary, "first", BEFORE, ""), "kms:TagResource", "kms:TagResource");
        kms(REPLICA, "DescribeKey", "{\"KeyId\":\"" + primary.getString("KeyMetadata.KeyId") + "\"}", 400);
        deleteStack(root);

        deploy("CreateStack", caller, template(primary, "first", "\"PendingWindowInDays\":7", ""),
                "CREATE_COMPLETE");
        assertEquals(List.of(), tags(output("Id")));
    }

    /** ReplicateKey makes an enabled key, so a request of its own disables it, which the key's own policy decides too. */
    @Test
    void aReplicaIsMadeDisabledOnlyByWhoMayDisableIt() {
        JsonPath primary = primary();
        String disabled = "\"Enabled\":false";
        String delete = "kms:ScheduleKeyDeletion";

        assertCreateRefused(caller(STACKS_ONLY, REPLICATE, allow(delete)), template(primary, "first", disabled, ""),
                "kms:DisableKey", "kms:DisableKey");
        assertEquals("PendingDeletion",
                key(primary.getString("KeyMetadata.KeyId")).getString("KeyMetadata.KeyState"));
        deleteStack(root);
        JsonPath kept = primary();
        assertCreateRefusedAndKept(caller(STACKS_ONLY, REPLICATE), template(kept, "first", disabled, ""),
                "kms:DisableKey", delete);
        assertEquals("Enabled", key(kept.getString("KeyMetadata.KeyId")).getString("KeyMetadata.KeyState"));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, REPLICATE, allow("kms:DisableKey")),
                template(primary(), "first", disabled, ""), "CREATE_COMPLETE");
        assertEquals("Disabled", key(output("Id")).getString("KeyMetadata.KeyState"));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, REPLICATE), template(primary(), "first", "\"Enabled\":true", ""),
                "CREATE_COMPLETE");
    }

    @Test
    void aCallerWhoMayNotPutAKeyPolicyChangesEverythingElse() {
        JsonPath primary = primary();
        Map<String, String> caller = caller(STACKS_ONLY, REPLICATE, allow("kms:UpdateKeyDescription"));
        deploy("CreateStack", caller, template(primary, "first", BEFORE, ""), "CREATE_COMPLETE");
        String id = output("Id");
        deploy("UpdateStack", caller, template(primary, "first", BEFORE.replace("one", "three"), ""),
                "UPDATE_COMPLETE");
        assertEquals("three", key(id).getString("KeyMetadata.Description"));

        deploy("UpdateStack", caller, template(primary, "second", AFTER, ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: kms:PutKeyPolicy"));
        assertThat(policy(id), containsString("first"));
        assertEquals("three", key(id).getString("KeyMetadata.Description"));
        assertEquals("Enabled", key(id).getString("KeyMetadata.KeyState"));
    }

    /** Each setting has an action of its own, which an update needs for the ones it changes, so the others stay. */
    @Test
    void anUpdateLeavesTheSettingsOfAReplicaThatItDoesNotChange() {
        JsonPath primary = primary();
        String settings = "\"Enabled\":true," + BEFORE;
        deploy("CreateStack", root, template(primary, "first", settings, ""), "CREATE_COMPLETE");
        String id = output("Id");
        String outside = policy(id).replace("first", "outside");
        kms(REPLICA, "PutKeyPolicy", "{\"KeyId\":\"" + id + "\",\"Policy\":\""
                + outside.replace("\"", "\\\"") + "\"}", 200);
        kms(REPLICA, "TagResource", "{\"KeyId\":\"" + id
                + "\",\"Tags\":[{\"TagKey\":\"stage\",\"TagValue\":\"outside\"}]}", 200);
        kms(REPLICA, "DisableKey", "{\"KeyId\":\"" + id + "\"}", 200);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("kms:UpdateKeyDescription")),
                template(primary, "first", settings.replace("one", "three"), ""), "UPDATE_COMPLETE");

        assertEquals("three", key(id).getString("KeyMetadata.Description"));
        assertEquals("Disabled", key(id).getString("KeyMetadata.KeyState"));
        assertEquals(outside, policy(id));
        assertEquals(List.of("outside"), tags(id));
    }

    private void assertBefore(String id) {
        assertEquals("one", key(id).getString("KeyMetadata.Description"));
        assertEquals("Enabled", key(id).getString("KeyMetadata.KeyState"));
        assertThat(policy(id), containsString("first"));
        assertEquals(List.of("old"), tags(id));
    }

    private String template(JsonPath primary, String policyId, String properties, String more) {
        return """
                {"Resources":{"Key":{"Type":"AWS::KMS::ReplicaKey","Properties":{"PrimaryKeyArn":"%s",
                   "KeyPolicy":{"Version":"2012-10-17","Id":"%s","Statement":{"Effect":"Allow","Action":"kms:*",
                     "Principal":{"AWS":"arn:aws:iam::%s:root"},"Resource":"*"}},%s}}%s},
                 "Outputs":{"Id":{"Value":{"Ref":"Key"}},"KeyId":{"Value":{"Fn::GetAtt":["Key","KeyId"]}},
                   "Arn":{"Value":{"Fn::GetAtt":["Key","Arn"]}}}}"""
                .formatted(primary.getString("KeyMetadata.Arn"), policyId, account, properties, more);
    }

    private JsonPath primary() {
        return kms(PRIMARY, "CreateKey", "{\"MultiRegion\":true}", 200);
    }

    private JsonPath key(String id) {
        return kms(REPLICA, "DescribeKey", "{\"KeyId\":\"" + id + "\"}", 200);
    }

    private String policy(String id) {
        return kms(REPLICA, "GetKeyPolicy", "{\"KeyId\":\"" + id + "\"}", 200).getString("Policy");
    }

    private List<String> tags(String id) {
        return kms(REPLICA, "ListResourceTags", "{\"KeyId\":\"" + id + "\"}", 200)
                .getList("Tags.findAll { !it.TagKey.startsWith('aws:') }.TagValue");
    }

    private String output(String name) {
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), name);
    }

    private JsonPath kms(String region, String action, String body, int status) {
        return given().port(port()).header("Authorization", auth(account, region, "kms"))
                .header("X-Amz-Target", "TrentService." + action).contentType("application/x-amz-json-1.1").body(body)
                .post("/").then().statusCode(status).extract().jsonPath();
    }
}
