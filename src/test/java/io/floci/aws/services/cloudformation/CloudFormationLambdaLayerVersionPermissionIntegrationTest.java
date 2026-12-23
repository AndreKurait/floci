package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stack shares a layer version as far as the caller of the operation may do so through Lambda. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLambdaLayerVersionPermissionIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TYPE = "AWS::Lambda::LayerVersionPermission";
    private static final String ORGANIZATION = "o-a1b2c3d4e5";

    private LambdaClient lambda;
    private String layer;

    @BeforeEach
    void publishLayer() throws Exception {
        lambda = AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1, baseUri);
        layer = publishLayerVersion(lambda, "shared-" + suffix, account, Region.US_EAST_1, baseUri, cleanup)
                .layerVersionArn();
    }

    @AfterEach
    void closeClient() {
        lambda.close();
    }

    @Test
    void theDocumentedPermissionsShareReplaceAndUnshareTheLayer() {
        Map<String, String> caller = caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Action\":["
                + "\"lambda:AddLayerVersionPermission\",\"lambda:RemoveLayerVersionPermission\"],\"Resource\":\""
                + layer + "\"}");

        deploy("CreateStack", caller, template("\"222222222222\""), "CREATE_COMPLETE");
        JsonNode shared = onlyStatement();
        assertThat(shared.path("Principal").toString(), containsString("222222222222"));
        assertEquals("lambda:GetLayerVersion", shared.path("Action").stringValue());

        deploy("UpdateStack", caller, template("\"*\",\"OrganizationId\":\"" + ORGANIZATION + "\""),
                "UPDATE_COMPLETE");
        assertThat(onlyStatement().path("Condition").toString(), containsString(ORGANIZATION));

        deleteStack(caller);
        assertUnshared();
    }

    @Test
    void aCallerWithoutTheRightSharesNothing() {
        assertCreateRefused(caller(STACKS_ONLY), template("\"*\""), "lambda:AddLayerVersionPermission", layer);

        assertUnshared();
    }

    @Test
    void aFailedUpdateLeavesTheEarlierStatementAlone() {
        deploy("CreateStack", root, template("\"222222222222\""), "CREATE_COMPLETE");
        JsonNode before = onlyStatement();

        String failing = template("\"333333333333\"")
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Resource") + "}}");
        deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, onlyStatement());
    }

    /** An organization that turns out empty would share the layer with everyone. */
    @Test
    void anEmptyOrganizationIsRefused() {
        String template = template("\"*\",\"OrganizationId\":{\"Ref\":\"Organization\"}")
                .replaceFirst("^\\{", "{\"Parameters\":{\"Organization\":{\"Type\":\"String\",\"Default\":\"\"}},");

        deploy("CreateStack", root, template, "ROLLBACK_COMPLETE");

        assertEquals(TYPE + " OrganizationId must not be empty.",
                CfnStackWaits.failedResourceReason(stack, root.get("Authorization")));
        assertUnshared();
    }

    /** The account has a layer of that name and version, which is not the one the template names. */
    @Test
    void aLayerOfAnotherAccountIsNotSharedAndNeitherIsTheOwnOneOfItsName() {
        deploy("CreateStack", root, template("\"*\"").replace(":" + account + ":", ":222222222222:"),
                "ROLLBACK_COMPLETE");

        assertUnshared();
    }

    private String template(String principal) {
        return resource(TYPE, "\"Action\":\"lambda:GetLayerVersion\",\"LayerVersionArn\":\"" + layer
                + "\",\"Principal\":" + principal);
    }

    private JsonNode onlyStatement() {
        JsonNode statements = json(policy()).path("Statement");
        assertEquals(1, statements.size(), statements.toString());
        return statements.get(0);
    }

    private void assertUnshared() {
        assertThrows(ResourceNotFoundException.class, this::policy);
    }

    private String policy() {
        int version = layer.lastIndexOf(':');
        return lambda.getLayerVersionPolicy(request -> request.layerName(layer.substring(0, version))
                .versionNumber(Long.parseLong(layer.substring(version + 1)))).policy();
    }
}
