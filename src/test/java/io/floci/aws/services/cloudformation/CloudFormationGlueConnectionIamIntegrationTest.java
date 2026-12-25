package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** The connections a stack's Glue resources name, which whoever runs the stack must be allowed to pass. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlueConnectionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PASS = "glue:PassConnection";
    private static final String CATALOG = allow("glue:CreateDatabase", "glue:DeleteDatabase", "glue:CreateTable",
            "glue:UpdateTable", "glue:DeleteTable");

    @Test
    void aStackPassesOnlyTheConnectionsItsCallerMay() {
        assertCreateRefused(caller(STACKS_ONLY, CATALOG), catalog("one", null), PASS, connection("one"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, CATALOG, pass("one")), catalog("one", "two"), PASS, connection("two"));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, CATALOG, pass("one")), catalog("one", "one"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, CATALOG, pass("one")), catalog("one", "two"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(connection("two")));
        deploy("UpdateStack", caller(STACKS_ONLY, CATALOG, pass("two")), catalog("one", "two"), "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, CATALOG));
    }

    private String connection(String name) {
        return "arn:aws:glue:us-east-1:" + account + ":connection/" + name;
    }

    private String pass(String name) {
        return statement("Allow", PASS, connection(name));
    }

    /** A database that {@code federated} connects, and where {@code validating} is given, a view it validates. */
    private String catalog(String federated, String validating) {
        String database = """
                {"Resources":{"Database":{"Type":"AWS::Glue::Database","Properties":{"CatalogId":"%s",
                  "DatabaseInput":{"Name":"federated","FederatedDatabase":{"Identifier":"store",
                    "ConnectionName":"%s"}}}}""".formatted(account, federated);
        return database + (validating == null ? "" : """
                ,"View":{"Type":"AWS::Glue::Table","Properties":{"CatalogId":"%s","DatabaseName":{"Ref":"Database"},
                  "TableInput":{"Name":"view","TableType":"VIRTUAL_VIEW","ViewDefinition":{"Representations":[
                    {"Dialect":"SPARK","DialectVersion":"1.0","ViewOriginalText":"SELECT 1"},
                    {"Dialect":"REDSHIFT","DialectVersion":"1.0","ViewOriginalText":"SELECT 1",
                     "ValidationConnection":"%s"}]}}}}""".formatted(account, validating)) + "}}";
    }
}
