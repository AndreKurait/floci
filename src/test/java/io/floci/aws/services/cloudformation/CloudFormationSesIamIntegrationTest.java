package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesTenantService;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Tenant;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A stack or a caller makes the SES requests on a tenant or a dedicated IP pool only as far as it may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSesIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    SesService ses;
    @Inject
    SesTenantService tenants;

    @Test
    void aTenantGetsAndLosesItsPartsOnlyByWhoMayGiveAndTakeThem() {
        RequestScopes.runAs(account, REGION, () -> ses.createConfigurationSet(new ConfigurationSet("set"), REGION));
        String associated = "\"ResourceAssociations\": [{\"ResourceArn\": \"" + arn("configuration-set/set") + "\"}]";
        String policy = "\"ReputationEntity\": {\"Policy\": {\"ReputationEntityPolicy\": "
                + "\"arn:aws:ses:us-east-1:aws:reputation-policy/none\"}}";
        // Refused before the tenant is made, so nothing is left to delete.
        assertCreateRefused(caller(STACKS_ONLY, allow("ses:CreateTenant")), tenant(associated),
                "ses:CreateTenantResourceAssociation", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ses:CreateTenant", "ses:DeleteTenant")), tenant(policy),
                "ses:UpdateReputationEntityPolicy", "");
        deleteStack(root);
        assertCreateRefusedAndKept(caller(STACKS_ONLY, allow("ses:CreateTenant")), tenant(policy),
                "ses:UpdateReputationEntityPolicy", "ses:DeleteTenant");
        deleteStack(root);
        Map<String, String> giver = caller(STACKS_ONLY,
                allow("ses:CreateTenant", "ses:CreateTenantResourceAssociation"));
        deploy("CreateStack", giver, tenant(associated), "CREATE_COMPLETE");

        assertUpdateRefused(giver, tenant(""), "ses:DeleteTenantResourceAssociation");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ses:DeleteTenantResourceAssociation")), tenant(""),
                "UPDATE_COMPLETE");
        assertUpdateRefused(giver, tenant(policy), "ses:UpdateReputationEntityPolicy");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ses:UpdateReputationEntityPolicy")), tenant(policy),
                "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow("ses:DeleteTenant")));
    }

    @Test
    void aRollbackGivesATenantBackWhatItHadOnlyByWhoMay() {
        RequestScopes.runAs(account, REGION, () -> ses.createConfigurationSet(new ConfigurationSet("set"), REGION));
        String associated = "\"ResourceAssociations\": [{\"ResourceArn\": \"" + arn("configuration-set/set") + "\"}]";
        String suppresses = "\"SuppressionAttributes\": {\"SuppressedReasons\": [\"BOUNCE\"], "
                + "\"SuppressionScope\": \"TENANT\"}";
        String suppress = "ses:PutTenantSuppressionAttributes";
        String give = "ses:CreateTenantResourceAssociation";
        String take = "ses:DeleteTenantResourceAssociation";
        deploy("CreateStack", root, tenant(""), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(give, suppress)), tenant(associated + ", " + suppresses), take);
        continueRollback(caller(STACKS_ONLY, allow(take)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + suppress));
        assertEquals(1, associations());
        continueRollback(caller(STACKS_ONLY, allow(take, suppress)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(0, associations());

        deploy("UpdateStack", root, tenant(associated), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(take)), tenant(""), give);
        assertEquals(0, associations());
        continueRollback(caller(STACKS_ONLY, allow(give)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, associations());
    }

    /** The right to give one policy is none to put another back, and a tenant that had none needs just the action. */
    @Test
    void aRollbackPutsATenantsPolicyBackOnlyByWhoMayGiveThatOne() {
        String policies = "arn:aws:ses:us-east-1:aws:reputation-policy/";
        String given = tenant("\"ReputationEntity\": {\"Policy\": {\"ReputationEntityPolicy\": \"" + policies
                + "%s\"}}");
        String update = "ses:UpdateReputationEntityPolicy";
        deploy("CreateStack", root, tenant(""), "CREATE_COMPLETE");
        String arn = tenantNow().tenantArn();
        Map<String, String> strict = caller(STACKS_ONLY, statement("Allow", update, arn),
                statement("Allow", update, policies + "strict"));
        deploy("UpdateStack", strict, failingAfter("Resource", given.formatted("strict")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(tenantNow().reputationPolicy());

        deploy("UpdateStack", root, given.formatted("none"), "UPDATE_COMPLETE");
        assertUndoRefused(strict, given.formatted("strict"), update + " on resource: " + policies + "none");
        assertEquals(policies + "strict", tenantNow().reputationPolicy());
        continueRollback(caller(STACKS_ONLY, allow(update)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(policies + "none", tenantNow().reputationPolicy());
    }

    private Tenant tenantNow() {
        return RequestScopes.callAs(account, REGION, () -> tenants.getTenant("tenant", REGION));
    }

    private int associations() {
        return RequestScopes.callAs(account, REGION, () -> tenants.listTenantResources(tenantNow(), null, REGION))
                .size();
    }

    @Test
    void aTenantsReputationIsReadAndChangedOnlyByWhoMayDoItToThatOne() {
        deploy("CreateStack", root, tenant(""), "CREATE_COMPLETE");
        String arn = RequestScopes.callAs(account, REGION, () -> tenants.getTenant("tenant", REGION).tenantArn());
        String policy = "arn:aws:ses:us-east-1:aws:reputation-policy/none";
        String given = tenant("\"ReputationEntity\": {\"Policy\": {\"ReputationEntityPolicy\": \"" + policy + "\"}}");
        String all = statement("Allow", "ses:*", "*");
        String denied = statement("Deny", "ses:*ReputationEntity*", arn);
        String entity = "/v2/email/reputation/entities/RESOURCE/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);

        for (String statements : List.of(all + "," + denied, statement("Allow", "ses:*", arn + "0"))) {
            assertUpdateRefused(caller(STACKS_ONLY, statements), given, "ses:UpdateReputationEntityPolicy");
            String caller = sesCaller(statements);
            ses(caller).get(entity).then().statusCode(403);
            ses(caller).body("{\"SendingStatus\": \"DISABLED\"}").put(entity + "/customer-managed-status").then()
                    .statusCode(403);
            ses(caller).body("{\"ReputationEntityPolicy\": \"" + policy + "\"}").put(entity + "/policy").then()
                    .statusCode(403);
        }
        // AWS lists the policy and the tenant as resources the action needs.
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "ses:UpdateReputationEntityPolicy", arn)), given,
                "ses:UpdateReputationEntityPolicy on resource: " + policy);

        String own = statement("Allow", "ses:*ReputationEntity*", arn);
        String reader = sesCaller(own);
        ses(reader).get(entity).then().statusCode(200);
        ses(reader).body("{\"SendingStatus\": \"DISABLED\"}").put(entity + "/customer-managed-status").then()
                .statusCode(200);
        deploy("UpdateStack", caller(STACKS_ONLY, own, statement("Allow", "ses:UpdateReputationEntityPolicy", policy)),
                given, "UPDATE_COMPLETE");
    }

    @Test
    void aPoolIsTaggedOnlyByWhoMayTagThatOne() {
        deploy("CreateStack", caller(STACKS_ONLY, allow("ses:CreateDedicatedIpPool")), pool(""), "CREATE_COMPLETE");
        String tagged = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]";
        assertUpdateRefused(caller(STACKS_ONLY,
                statement("Allow", "ses:TagResource", arn("dedicated-ip-pool/other"))), pool(tagged),
                "ses:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ses:TagResource", arn("dedicated-ip-pool/pool"))),
                pool(tagged), "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY,
                statement("Allow", "ses:DeleteDedicatedIpPool", arn("dedicated-ip-pool/pool"))));
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    /** The Authorization header of a user of the account who may do what the statements say. */
    private String sesCaller(String statements) {
        return caller(statements).get("Authorization").replace("/cloudformation/", "/ses/");
    }

    /** Sends the reference percent-encoded, as the SDKs do. */
    private static RequestSpecification ses(String authorization) {
        return given().urlEncodingEnabled(false).contentType("application/json")
                .header("Authorization", authorization);
    }

    private String arn(String resource) {
        return "arn:aws:ses:" + REGION + ":" + account + ":" + resource;
    }

    private static String tenant(String more) {
        return resource("AWS::SES::Tenant", "\"TenantName\": \"tenant\"" + (more.isEmpty() ? "" : ", " + more));
    }

    private static String pool(String more) {
        return resource("AWS::SES::DedicatedIpPool", "\"PoolName\": \"pool\"" + more);
    }
}
