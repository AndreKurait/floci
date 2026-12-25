package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::SES::ContactList}. */
@QuarkusTest
class CloudFormationSesContactListIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-contacts");

    @Test
    void theListFollowsTheTemplateAndASecondOneFails() {
        assertEquals(stack.name(), output(stack.create(template(stack.name(), "old", "")), "List"));
        assertList("old");
        stack.update(template(stack.name(), "new", CfnStackWaits.failingResourceAfter("List")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertList("old");
        stack.update(template(stack.name(), "new", ""), "UPDATE_COMPLETE");
        assertList("new");

        String second = stack.name() + "-second";
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, second, template(second, "other", ""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("maximum of 1 Lists"));
        CfnStackWaits.deleteStack(stacks, second);
        assertList("new");

        CfnStackWaits.deleteStack(stack.name());
        given().get("/v2/email/contact-lists/{name}", stack.name()).then().statusCode(404);
    }

    @Test
    void anUpdateRemovesWhatTheTemplateDropsAndAFailedOnePutsItBack() {
        stack.create(template(stack.name(), "old", ""));
        stack.update(bare(stack.name(), CfnStackWaits.failingResourceAfter("List")), "UPDATE_ROLLBACK_COMPLETE");
        assertList("old");

        stack.update(bare(stack.name(), ""), "UPDATE_COMPLETE");
        assertBare();

        stack.update(template(stack.name(), "new", CfnStackWaits.failingResourceAfter("List")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBare();
    }

    private void assertBare() {
        given().get("/v2/email/contact-lists/{name}", stack.name()).then().statusCode(200)
                .body("Description", nullValue())
                .body("Topics", nullValue());
    }

    private void assertList(String stage) {
        JsonPath list = given().get("/v2/email/contact-lists/{name}", stack.name()).then().statusCode(200)
                .extract().jsonPath();
        assertEquals(stage, list.getString("Description"));
        Map<String, String> topic = new HashMap<>(Map.of("TopicName", stage, "DisplayName", "Topic " + stage,
                "DefaultSubscriptionStatus", "OPT_IN", "SubscriptionManagement", "ENABLED"));
        // SES names a topic's description even when it has none.
        topic.put("Description", null);
        assertEquals(List.of(topic), list.getList("Topics"));
        assertEquals(List.of(Map.of("Key", "stage", "Value", stage)),
                list.getList("Tags.findAll { !it.Key.startsWith('aws:') }"));
    }

    private static String bare(String name, String more) {
        return """
                {"Resources": {"List": {"Type": "AWS::SES::ContactList", "Properties": {
                   "ContactListName": "%1$s"}}%2$s},
                 "Outputs": {"List": {"Value": {"Ref": "List"}}}}""".formatted(name, more);
    }

    private static String template(String name, String stage, String more) {
        return """
                {"Resources": {"List": {"Type": "AWS::SES::ContactList", "Properties": {
                   "ContactListName": "%1$s", "Description": "%2$s",
                   "Topics": [{"TopicName": "%2$s", "DisplayName": "Topic %2$s",
                     "DefaultSubscriptionStatus": "OPT_IN"}],
                   "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%3$s},
                 "Outputs": {"List": {"Value": {"Ref": "List"}}}}""".formatted(name, stage, more);
    }
}
