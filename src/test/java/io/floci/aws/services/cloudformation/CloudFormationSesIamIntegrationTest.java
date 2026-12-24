package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack makes the SES requests a tenant or a dedicated IP pool needs only for a caller who may make those. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSesIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    SesService ses;

    @Test
    void aTenantGetsAndLosesItsPartsOnlyByWhoMayGiveAndTakeThem() {
        RequestScopes.runAs(account, REGION, () -> ses.createConfigurationSet(new ConfigurationSet("set"), REGION));
        String associated = "\"ResourceAssociations\": [{\"ResourceArn\": \"" + arn("configuration-set/set") + "\"}]";
        String policy = "\"ReputationEntity\": {\"Policy\": {\"ReputationEntityPolicy\": "
                + "\"arn:aws:ses:us-east-1:aws:reputation-policy/none\"}}";
        assertCreateRefused(caller(STACKS_ONLY, allow("ses:CreateTenant")), tenant(associated),
                "ses:CreateTenantResourceAssociation", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ses:CreateTenant")), tenant(policy),
                "ses:UpdateReputationEntityPolicy", "");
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
