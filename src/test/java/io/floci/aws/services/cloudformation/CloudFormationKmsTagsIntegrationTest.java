package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update of the tags of a KMS key compares the tags of the two templates, and not those the key has, as
 * <a href="https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-kms/blob/074efa5e6127d5d384e40618c31e557942e2a248/common/src/main/java/software/amazon/kms/common/TagHelper.java#L119-L155">the
 * handlers AWS published</a> do.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationKmsTagsIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String KEY = "AWS::KMS::Key";
    private static final String REPLICA = "AWS::KMS::ReplicaKey";
    private static final String REGION = "us-east-1";
    private static final String PRIMARY_REGION = "us-west-2";
    private static final String DESCRIBE = allow("kms:UpdateKeyDescription");
    private static final String TAG = allow("kms:TagResource");
    private static final String UNTAG = allow("kms:UntagResource");

    private String primary;

    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void anotherValueOfATagTakesTheTagAwayAndGivesItAgain(String type) {
        String id = create(type, tags("stage", "old", "team", "red"));

        assertRefused(caller(STACKS_ONLY, DESCRIBE, TAG), type, tags("stage", "new", "team", "red"),
                "kms:UntagResource");
        assertEquals("one", description(id));
        assertEquals(Map.of("stage", "old", "team", "red"), held(id));
        assertRefused(caller(STACKS_ONLY, DESCRIBE, UNTAG), type, tags("stage", "new", "team", "red"),
                "kms:TagResource");
        assertEquals(Map.of("stage", "old", "team", "red"), held(id));

        deploy("UpdateStack", caller(STACKS_ONLY, DESCRIBE, TAG, UNTAG),
                template(type, "two", tags("stage", "new", "team", "red")), "UPDATE_COMPLETE");
        assertEquals("two", description(id));
        assertEquals(Map.of("stage", "new", "team", "red"), held(id));
    }

    /** One that both templates have with the same value is none of the update's, nor of its rollback's. */
    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void anUpdateOfOneTagLeavesTheOthersAsTheyAre(String type) {
        String id = create(type, tags("stage", "old", "team", "red", "lost", "here"));
        change(id, "TagResource", "\"Tags\":[{\"TagKey\":\"team\",\"TagValue\":\"blue\"},"
                + "{\"TagKey\":\"other\",\"TagValue\":\"outside\"}]");
        change(id, "UntagResource", "\"TagKeys\":[\"lost\"]");

        String changed = template(type, "one", tags("stage", "new", "team", "red", "lost", "here"));
        deploy("UpdateStack", root, failing(changed), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("stage", "old", "team", "blue", "other", "outside"), held(id));

        deploy("UpdateStack", root, changed, "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new", "team", "blue", "other", "outside"), held(id));

        // A new tag is given and none is taken for it.
        deploy("UpdateStack", caller(STACKS_ONLY, TAG),
                template(type, "one", tags("stage", "new", "team", "red", "lost", "here", "more", "1")),
                "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new", "team", "blue", "other", "outside", "more", "1"), held(id));

        deploy("UpdateStack", caller(STACKS_ONLY, UNTAG), template(type, "one", tags("team", "red")),
                "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "blue", "other", "outside"), held(id));
    }

    /** The rollback is an update to the previous template, which takes the tag away and gives it again, too. */
    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void theRollbackOfAnotherValueNeedsBothActions(String type) {
        String id = create(type, tags("stage", "old"));
        String untagsTheOld = """
                {"Effect":"Allow","Action":"kms:UntagResource","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/stage":"old"}}}""";

        assertUndoRefused(caller(STACKS_ONLY, TAG, untagsTheOld), "Key", template(type, "one", tags("stage", "new")),
                "kms:UntagResource");
        assertEquals(Map.of("stage", "new"), held(id));

        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("stage", "old"), held(id));
    }

    /** The key keeps the tag of an earlier update that was not undone, so an update from there compares with that. */
    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void anUpdateAfterASkippedRollbackStartsFromTheTagsThatWereLeft(String type) {
        String id = create(type, tags("stage", "old", "team", "red"));
        assertUndoRefused(caller(STACKS_ONLY, TAG), "Key",
                template(type, "one", tags("stage", "old", "team", "red", "more", "1")), "kms:UntagResource");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Key");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(Map.of("stage", "old", "team", "red", "more", "1"), held(id));

        deploy("UpdateStack", root, template(type, "one", tags("stage", "new", "team", "red")), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new", "team", "red"), held(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void anotherValueOfATagOfTheStackIsOneOfTheKey(String type) {
        String id = create(type, tags("stage", "old"), "owner", "first");
        assertEquals(Map.of("stage", "old", "owner", "first"), held(id));
        change(id, "TagResource", "\"Tags\":[{\"TagKey\":\"stage\",\"TagValue\":\"outside\"}]");

        String template = template(type, "one", tags("stage", "old"));
        submit("UpdateStack", caller(STACKS_ONLY, TAG), template, "owner", "second");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertThat(reason(), containsString("is not authorized to perform: kms:UntagResource"));
        assertEquals(Map.of("stage", "outside", "owner", "first"), held(id));

        submit("UpdateStack", caller(STACKS_ONLY, TAG, UNTAG), template, "owner", "second");
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", root.get("Authorization"));
        assertEquals(Map.of("stage", "outside", "owner", "second"), held(id));
    }

    /** The text of the tag is the same in both templates, and what it stands for is not. */
    @ParameterizedTest
    @ValueSource(strings = {KEY, REPLICA})
    void aTagIsComparedByTheValueItHadWithThePreviousUpdate(String type) {
        String secret = "stage-" + suffix;
        call(REGION, "secretsmanager", "secretsmanager.CreateSecret",
                "{\"Name\":\"" + secret + "\",\"SecretString\":\"secret-one\"}");
        cleanup.register(() -> call(REGION, "secretsmanager", "secretsmanager.DeleteSecret",
                "{\"SecretId\":\"" + secret + "\",\"ForceDeleteWithoutRecovery\":true}"));
        String tags = "[{\"Key\":\"stage\",\"Value\":{\"Ref\":\"Stage\"}},"
                + "{\"Key\":\"kept\",\"Value\":\"{{resolve:secretsmanager:" + secret + "}}\"},"
                + "{\"Key\":\"team\",\"Value\":\"red\"}]";
        String id = create(type, tags);
        assertEquals(Map.of("stage", "old", "kept", "secret-one", "team", "red"), held(id));
        change(id, "TagResource", "\"Tags\":[{\"TagKey\":\"team\",\"TagValue\":\"blue\"}]");
        call(REGION, "secretsmanager", "secretsmanager.PutSecretValue",
                "{\"SecretId\":\"" + secret + "\",\"SecretString\":\"secret-two\"}");

        deploy("UpdateStack", root, template(type, "one", tags).replace("\"Default\":\"old\"", "\"Default\":\"new\""),
                "UPDATE_COMPLETE");

        assertEquals(Map.of("stage", "new", "kept", "secret-two", "team", "blue"), held(id));
    }

    private String create(String type, String tags, String... stackTags) {
        primary = call(PRIMARY_REGION, "kms", "TrentService.CreateKey", "{\"MultiRegion\":true}")
                .getString("KeyMetadata.Arn");
        submit("CreateStack", root, template(type, "one", tags), stackTags);
        cleanup.register(() -> CfnRequests.cfn("DeleteStack", stack).headers(root).when().post("/"));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", root.get("Authorization"));
        return CfnRequests.physicalId(stack, "Key", root.get("Authorization"));
    }

    private void submit(String action, Map<String, String> caller, String template, String... stackTags) {
        RequestSpecification request = cfn(action, caller).formParam("TemplateBody", template);
        for (int i = 0; i < stackTags.length; i += 2) {
            request.formParam("Tags.member." + (i / 2 + 1) + ".Key", stackTags[i])
                    .formParam("Tags.member." + (i / 2 + 1) + ".Value", stackTags[i + 1]);
        }
        request.when().post("/").then().statusCode(200);
    }

    private void assertRefused(Map<String, String> caller, String type, String tags, String action) {
        deploy("UpdateStack", caller, template(type, "two", tags), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString("is not authorized to perform: " + action));
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private String template(String type, String description, String tags) {
        return """
                {"Parameters":{"Stage":{"Type":"String","Default":"old"}},
                 "Resources":{"Key":{"Type":"%s","Properties":{%s"Description":"%s","Tags":%s,
                   "KeyPolicy":{"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"kms:*","Resource":"*",
                     "Principal":{"AWS":"arn:aws:iam::%s:root"}}}}}}}"""
                .formatted(type, REPLICA.equals(type) ? "\"PrimaryKeyArn\":\"" + primary + "\"," : "", description,
                        tags, account);
    }

    private static String failing(String template) {
        return template.replace("\"Resources\":{", "\"Resources\":{"
                + CfnStackWaits.failingResourceAfter("Key").replaceFirst(",", "") + ",");
    }

    private static String tags(String... pairs) {
        Map<String, String> tags = new TreeMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            tags.put(pairs[i], pairs[i + 1]);
        }
        return tags.entrySet().stream()
                .map(tag -> "{\"Key\":\"" + tag.getKey() + "\",\"Value\":\"" + tag.getValue() + "\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private String description(String id) {
        return call(REGION, "kms", "TrentService.DescribeKey", "{\"KeyId\":\"" + id + "\"}")
                .getString("KeyMetadata.Description");
    }

    private void change(String id, String action, String members) {
        call(REGION, "kms", "TrentService." + action, "{\"KeyId\":\"" + id + "\"," + members + "}");
    }

    /** The tags of the key without those CloudFormation gives it. */
    private Map<String, String> held(String id) {
        List<Map<String, String>> tags = call(REGION, "kms", "TrentService.ListResourceTags",
                "{\"KeyId\":\"" + id + "\"}").getList("Tags");
        Map<String, String> held = new HashMap<>();
        tags.stream().filter(tag -> !tag.get("TagKey").startsWith("aws:"))
                .forEach(tag -> held.put(tag.get("TagKey"), tag.get("TagValue")));
        return held;
    }

    private JsonPath call(String region, String service, String target, String body) {
        return given().port(port()).header("Authorization", auth(account, region, service))
                .header("X-Amz-Target", target).contentType("application/x-amz-json-1.1").body(body)
                .post("/").then().statusCode(200).extract().jsonPath();
    }
}
