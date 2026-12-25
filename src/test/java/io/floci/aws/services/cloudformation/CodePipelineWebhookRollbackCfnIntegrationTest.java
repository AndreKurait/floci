package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;

/**
 * What a failed update of an {@code AWS::CodePipeline::Webhook} leaves behind, read back through the
 * CodePipeline API: a later resource fails the update after the webhook took a wider source address range
 * and other filters, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
class CodePipelineWebhookRollbackCfnIntegrationTest {

    private static final String NARROW_RANGE = "10.0.0.0/8";
    private static final String WIDE_RANGE = "0.0.0.0/0";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-webhook-rollback");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // Catches: a webhook whose update widened the address range allowed to trigger it kept the wide range
    // after the rollback, so callers the previous template excluded could still start the pipeline.
    @Test
    void aLaterFailureGivesTheWebhookItsPreviousAllowedAddressRange() {
        String name = "cfn-rollback-range-hook";
        stack.create(template(name, NARROW_RANGE, "refs/heads/main", ""));

        stack.update(template(name, WIDE_RANGE, "refs/heads/main", CfnStackWaits.failingResourceAfter("Hook")),
                "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.ListWebhooks")
            .contentType("application/x-amz-json-1.1")
            .body("{}")
        .when().post("/").then()
            .statusCode(200)
            .body("webhooks.find { it.definition.name == '" + name + "' }"
                    + ".definition.authenticationConfiguration.allowedIPRange", equalTo(NARROW_RANGE));
    }

    // Catches: a webhook whose update changed the branch filter kept the new filter after the rollback, so
    // the pipeline started on pushes the previous template did not accept.
    @Test
    void aLaterFailureGivesTheWebhookItsPreviousFilters() {
        String name = "cfn-rollback-filter-hook";
        stack.create(template(name, NARROW_RANGE, "refs/heads/main", ""));

        stack.update(template(name, NARROW_RANGE, "refs/heads/other", CfnStackWaits.failingResourceAfter("Hook")),
                "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.ListWebhooks")
            .contentType("application/x-amz-json-1.1")
            .body("{}")
        .when().post("/").then()
            .statusCode(200)
            .body("webhooks.find { it.definition.name == '" + name + "' }.definition.filters[0].matchEquals",
                    equalTo("refs/heads/main"));
    }

    // Catches: a webhook renamed by an update that failed later was deleted during the update, with its registration.
    @Test
    void aRenamedWebhookIsDeletedOnlyAfterTheUpdateCommits() {
        String oldName = "cfn-rename-old-hook";
        String newName = "cfn-rename-new-hook";
        stack.create(template(oldName, NARROW_RANGE, "refs/heads/main", ""));

        stack.update(template(newName, NARROW_RANGE, "refs/heads/main", CfnStackWaits.failingResourceAfter("Hook")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertRenamedWebhooks(oldName);

        stack.update(template(newName, NARROW_RANGE, "refs/heads/main", ""), "UPDATE_COMPLETE");
        assertRenamedWebhooks(newName);
    }

    /** The old webhook is there until the update commits, so its name is not free for another resource before. */
    @Test
    void aWebhookNameIsNotHandedToAnotherResourceInTheSameUpdate() {
        stack.create(template("cfn-rename-a", NARROW_RANGE, "refs/heads/main",
                secondHook("cfn-rename-b")));

        stack.update(template("cfn-rename-c", NARROW_RANGE, "refs/heads/main",
                secondHook("cfn-rename-a")), "UPDATE_ROLLBACK_COMPLETE");

        assertRenamedWebhooks("cfn-rename-a", "cfn-rename-b");
    }

    @Test
    void aWebhookNameIsNotHandedToAnotherLogicalId() {
        stack.create(template("cfn-rename-a", NARROW_RANGE, "refs/heads/main", ""));

        stack.update(template("cfn-rename-a", NARROW_RANGE, "refs/heads/main", "").replace("\"Hook\"", "\"Renamed\""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertRenamedWebhooks("cfn-rename-a");
    }

    private static String secondHook(String name) {
        return """
                , "Second": {
                  "Type": "AWS::CodePipeline::Webhook",
                  "DependsOn": "Hook",
                  "Properties": {
                    "Name": "%s",
                    "Authentication": "UNAUTHENTICATED",
                    "AuthenticationConfiguration": {},
                    "Filters": [{"JsonPath": "$.ref"}],
                    "TargetAction": "Source",
                    "TargetPipeline": "release-pipeline",
                    "TargetPipelineVersion": 1
                  }
                }
                """.formatted(name);
    }

    private static void assertRenamedWebhooks(String... names) {
        given()
            .header("X-Amz-Target", "CodePipeline_20150709.ListWebhooks")
            .contentType("application/x-amz-json-1.1")
            .body("{}")
        .when().post("/").then()
            .statusCode(200)
            .body("webhooks.definition.name.findAll { it.startsWith('cfn-rename-') }", containsInAnyOrder(names));
    }

    private static String template(String name, String range, String branch, String failing) {
        return """
                {
                  "Resources": {
                    "Hook": {
                      "Type": "AWS::CodePipeline::Webhook",
                      "Properties": {
                        "Name": "%s",
                        "Authentication": "IP",
                        "AuthenticationConfiguration": {"AllowedIPRange": "%s"},
                        "Filters": [{"JsonPath": "$.ref", "MatchEquals": "%s"}],
                        "TargetAction": "Source",
                        "TargetPipeline": "release-pipeline",
                        "TargetPipelineVersion": 1,
                        "RegisterWithThirdParty": false
                      }
                    }%s
                  }
                }
                """.formatted(name, range, branch, failing);
    }
}
