package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ServiceCatalogRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;

/** What a stack makes or changes in Service Catalog needs the rights of the calls that do it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationServiceCatalogIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SERVICE = "servicecatalog:";
    private static final String PORTFOLIO = "{\"Type\": \"AWS::ServiceCatalog::Portfolio\", \"Properties\": "
            + "{\"DisplayName\": \"p\", \"ProviderName\": \"p\"}}";
    private static final String VERSION = "{\"Name\": \"%s\", \"Info\": {\"LoadTemplateFromURL\": \"https://t/%1$s\"}}";

    CloudFormationServiceCatalogIamIntegrationTest() {
        super("868700000013");
    }

    @Test
    void theVersionsOfAProductNeedTheirOwnRights() {
        assertCreateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreateProduct", SERVICE + "DeleteProduct")),
                product("one", "v1", "v2"), SERVICE + "CreateProvisioningArtifact", ":product/prod-");
        ServiceCatalogRequests.call("SearchProductsAsAdmin", account, "us-east-1", "{}")
                .body("ProductViewDetails", empty());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(SERVICE + "CreateProduct",
                SERVICE + "CreateProvisioningArtifact")), product("one", "v1", "v2"), "CREATE_COMPLETE");

        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "UpdateProduct",
                SERVICE + "DeleteProvisioningArtifact")), product("one", "v1", "v3"),
                SERVICE + "CreateProvisioningArtifact");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "UpdateProduct",
                SERVICE + "CreateProvisioningArtifact")), product("one", "v1", "v3"),
                SERVICE + "DeleteProvisioningArtifact");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "CreateProvisioningArtifact",
                SERVICE + "DeleteProvisioningArtifact")), product("one", "v1", "v3"), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreateProvisioningArtifact",
                SERVICE + "DeleteProvisioningArtifact")), product("two", "v1", "v3"), SERVICE + "UpdateProduct");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "UpdateProduct")), product("two", "v1", "v3"),
                "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow(SERVICE + "DeleteProduct")));
    }

    @Test
    void aRoleIsGivenToProductsOnlyByWhoMayPassIt() {
        String create = SERVICE + "CreateConstraint";
        String arn = "arn:aws:iam::" + account + ":role/launch";
        String byArn = constraint("\"RoleArn\": \"" + arn + "\"");
        String byName = constraint("\"LocalRoleName\": \"other\"");
        String makes = allow(create, SERVICE + "CreatePortfolio", SERVICE + "DeletePortfolio",
                SERVICE + "CreateProduct", SERVICE + "DeleteProduct");
        assertCreateRefused(caller(STACKS_ONLY, makes), byArn, "iam:PassRole", "role/launch");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, makes, statement("Allow", "iam:PassRole", arn)), byArn,
                "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "UpdateConstraint"),
                statement("Allow", "iam:PassRole", arn)), byName, "iam:PassRole");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "UpdateConstraint"),
                statement("Allow", "iam:PassRole", arn.replace("launch", "other"))), byName, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void theRoleOfAServiceActionIsPassedToo() {
        String arn = "arn:aws:iam::" + account + ":role/acts";
        String action = resource("AWS::ServiceCatalog::ServiceAction", "\"Name\": \"a\", \"DefinitionType\": "
                + "\"SSM_AUTOMATION\", \"Definition\": [{\"Key\": \"Name\", \"Value\": \"AWS-StopEC2Instance\"}, "
                + "{\"Key\": \"AssumeRole\", \"Value\": \"" + arn + "\"}]");
        assertCreateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreateServiceAction")), action, "iam:PassRole",
                "role/acts");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(SERVICE + "CreateServiceAction"),
                statement("Allow", "iam:PassRole", arn)), action, "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow(SERVICE + "DeleteServiceAction")));
    }

    @Test
    void aPortfolioIsSharedAndOpenedOnlyByWhoMayDoSo() {
        String makes = allow(SERVICE + "CreatePortfolio", SERVICE + "DeletePortfolio");
        String share = beside("PortfolioShare", "\"AccountId\": \"222222222222\", \"ShareTagOptions\": %s");
        assertCreateRefused(caller(STACKS_ONLY, makes), share.formatted(false), SERVICE + "CreatePortfolioShare",
                ":portfolio/port-");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, makes, allow(SERVICE + "CreatePortfolioShare")),
                share.formatted(false), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreatePortfolioShare")), share.formatted(true),
                SERVICE + "UpdatePortfolioShare");
        String reader = beside("PortfolioPrincipalAssociation", "\"PrincipalType\": \"IAM\", \"PrincipalARN\": "
                + "\"arn:aws:iam::" + account + ":role/reader\"").replace("Resource\"", "Reader\"");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "DeletePortfolioShare")), reader,
                SERVICE + "AssociatePrincipalWithPortfolio");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "DeletePortfolioShare",
                SERVICE + "AssociatePrincipalWithPortfolio")), reader, "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, makes));
        deleteStack(root);
    }

    private static String product(String owner, String... versions) {
        StringBuilder made = new StringBuilder();
        for (String version : versions) {
            made.append(made.isEmpty() ? "" : ",").append(VERSION.formatted(version));
        }
        return resource("AWS::ServiceCatalog::CloudFormationProduct", "\"Name\": \"p\", \"Owner\": \"" + owner
                + "\", \"ProvisioningArtifactParameters\": [" + made + "]");
    }

    private static String constraint(String role) {
        return "{\"Resources\": {\"Shelf\": " + PORTFOLIO + ", \"Item\": {\"Type\": "
                + "\"AWS::ServiceCatalog::CloudFormationProduct\", \"Properties\": {\"Name\": \"p\", \"Owner\": \"o\", "
                + "\"ProvisioningArtifactParameters\": [" + VERSION.formatted("v1") + "]}}, \"Resource\": {\"Type\": "
                + "\"AWS::ServiceCatalog::LaunchRoleConstraint\", \"Properties\": {\"PortfolioId\": {\"Ref\": "
                + "\"Shelf\"}, \"ProductId\": {\"Ref\": \"Item\"}, " + role + "}}}}";
    }

    private static String beside(String type, String properties) {
        return "{\"Resources\": {\"Shelf\": " + PORTFOLIO + ", \"Resource\": {\"Type\": \"AWS::ServiceCatalog::" + type
                + "\", \"Properties\": {\"PortfolioId\": {\"Ref\": \"Shelf\"}, " + properties + "}}}}";
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertDeleteRefused(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
    }
}
