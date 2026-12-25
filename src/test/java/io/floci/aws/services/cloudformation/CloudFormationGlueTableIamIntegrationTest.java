package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;

/** What whoever runs a stack needs for its {@code AWS::Glue::Table}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlueTableIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String GLUE = allow("glue:CreateDatabase", "glue:DeleteDatabase", "glue:CreateTable",
            "glue:UpdateTable", "glue:DeleteTable");

    @Test
    void theTableATemplateNamesItselfIsTheOneCheckedAndCreated() {
        String refused = statement("Deny", "glue:CreateTable",
                "arn:aws:glue:us-east-1:" + account + ":table/named/refused");
        assertCreateRefused(caller(STACKS_ONLY, GLUE, refused), named("refused", "mine"), "glue:CreateTable",
                "table/named/refused");
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, GLUE, refused), named("mine", "refused"), "CREATE_COMPLETE");
        table("mine").statusCode(200);
        table("refused").statusCode(400);
        deleteStack(root);
    }

    private ValidatableResponse table(String name) {
        return given().header("Authorization", auth(account, "glue")).header("X-Amz-Target", "AWSGlue.GetTable")
                .contentType("application/x-amz-json-1.1")
                .body("{\"DatabaseName\":\"named\",\"Name\":\"" + name + "\"}").when().post("/").then();
    }

    private String named(String own, String input) {
        return """
                {"Resources":{"Database":{"Type":"AWS::Glue::Database","Properties":{"CatalogId":"%1$s",
                  "DatabaseInput":{"Name":"named"}}},
                 "Table":{"Type":"AWS::Glue::Table","Properties":{"CatalogId":"%1$s","DatabaseName":{"Ref":"Database"},
                  "Name":"%2$s","TableInput":{"Name":"%3$s"}}}}}""".formatted(account, own, input);
    }
}
