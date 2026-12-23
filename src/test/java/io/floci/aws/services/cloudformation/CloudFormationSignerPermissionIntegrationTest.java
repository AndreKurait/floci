package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The statement a stack adds to the policy of a signing profile, as far as its caller may do so through Signer. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSignerPermissionIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TYPE = "AWS::Signer::ProfilePermission";

    @Test
    void theDocumentedPermissionsAddReplaceAndRemoveTheStatement() {
        String profile = profile();
        Map<String, String> caller = caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Action\":["
                + "\"signer:AddProfilePermission\",\"signer:RemoveProfilePermission\"],\"Resource\":\""
                + arn(profile) + "\"}");

        deploy("CreateStack", caller, permission(profile, "one", "222222222222"), "CREATE_COMPLETE");
        assertEquals("one|" + profile, CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        assertEquals(List.of("one 222222222222"), statements(profile));
        deploy("UpdateStack", caller, permission(profile, "two", "333333333333"), "UPDATE_COMPLETE");
        assertEquals(List.of("two 333333333333"), statements(profile));

        deleteStack(caller);
        assertEquals(List.of(), statements(profile));
    }

    @Test
    void aCallerWithoutTheRightAddsNoStatement() {
        String profile = profile();

        assertCreateRefused(caller(STACKS_ONLY), permission(profile, "one", "222222222222"),
                "signer:AddProfilePermission", arn(profile));

        assertEquals(List.of(), statements(profile));
    }

    @Test
    void aFailedUpdateKeepsTheEarlierStatementOnly() {
        String profile = profile();
        deploy("CreateStack", root, permission(profile, "one", "222222222222"), "CREATE_COMPLETE");

        String failing = permission(profile, "two", "333333333333")
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Resource") + "}}");
        deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("one 222222222222"), statements(profile));
    }

    /** A profile takes a statement id once, whoever added it. */
    @Test
    void aStatementThatIsThereIsNotReplacedOrRemoved() {
        String profile = profile();
        signer().body(Map.of("statementId", "one", "action", "signer:StartSigningJob", "principal", "222222222222"))
                .post("/signing-profiles/" + profile + "/permissions").then().statusCode(200);

        deploy("CreateStack", root, permission(profile, "one", "333333333333"), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("statementId one already exists"));
        assertEquals(List.of("one 222222222222"), statements(profile));
    }

    private String profile() {
        String name = "profile_" + suffix;
        signer().body(Map.of("platformId", "AWSLambda-SHA384-ECDSA")).put("/signing-profiles/" + name)
                .then().statusCode(200);
        return name;
    }

    private String arn(String profile) {
        return "arn:aws:signer:us-east-1:" + account + ":/signing-profiles/" + profile;
    }

    private static String permission(String profile, String statementId, String principal) {
        return resource(TYPE, "\"ProfileName\":\"" + profile + "\",\"StatementId\":\"" + statementId
                + "\",\"Action\":\"signer:StartSigningJob\",\"Principal\":\"" + principal + "\"");
    }

    private List<String> statements(String profile) {
        List<Map<String, String>> permissions = signer().get("/signing-profiles/" + profile + "/permissions").then()
                .statusCode(200).extract().path("permissions");
        return permissions.stream().map(one -> one.get("statementId") + " " + one.get("principal")).toList();
    }

    private RequestSpecification signer() {
        return given().port(port()).header("Authorization", auth(account, "signer")).contentType("application/json");
    }
}
