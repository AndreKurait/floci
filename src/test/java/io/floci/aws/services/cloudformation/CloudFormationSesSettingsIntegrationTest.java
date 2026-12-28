package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ses.SesAccountService;
import io.floci.aws.services.ses.SesCvetService;
import io.floci.aws.services.ses.SesDedicatedIpService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesTenantService;
import io.floci.aws.services.ses.model.AccountVdmAttributes;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.ReceiptFilter;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Tenant;
import io.floci.aws.services.ses.model.TenantResourceAssociation;
import io.floci.aws.services.ses.model.TenantSuppressionAttributes;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SES's tenants, dedicated IP pools, verification email templates, receipt filters and deliverability manager. */
@QuarkusTest
class CloudFormationSesSettingsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:ses:us-east-1:000000000000:";
    private static final String POLICY = "arn:aws:ses:us-east-1:aws:reputation-policy/";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ses");

    @Inject
    SesService ses;
    @Inject
    SesTenantService tenants;
    @Inject
    SesDedicatedIpService pools;
    @Inject
    SesCvetService templates;
    @Inject
    SesReceiptRuleService receipts;
    @Inject
    SesAccountService accounts;

    @Test
    void aTenantFollowsTheTemplateAndKeepsWhatIsAssociatedOutsideTheStack() {
        String name = stack.name();
        Stack created = stack.create(tenant("one", "strict", suppression("BOUNCE", "TENANT"), ""));
        assertEquals(name, output(created, "Ref"));
        assertEquals(tenants.getTenant(name, REGION).tenantArn(), output(created, "Arn"));
        assertTenant("one", "strict", new TenantSuppressionAttributes(List.of("BOUNCE"), "TENANT"), "set-one");
        ses.createTenantResourceAssociation(name, ARN + "configuration-set/" + name + "-own", "000000000000", REGION);

        stack.update(tenant("two", "none", suppression("COMPLAINT", "ACCOUNT"), failingResourceAfter("Tenant")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTenant("one", "strict", new TenantSuppressionAttributes(List.of("BOUNCE"), "TENANT"), "own", "set-one");

        stack.update(tenant("two", "none", "", ""), "UPDATE_COMPLETE");
        assertTenant("two", "none", null, "own", "set-two");

        CfnStackWaits.deleteStack(name);
        assertEquals(Optional.empty(), tenants.find(name, REGION));
    }

    private void assertTenant(String step, String policy, TenantSuppressionAttributes suppression, String... sets) {
        Tenant tenant = tenants.getTenant(stack.name(), REGION);
        assertEquals(POLICY + policy, tenant.reputationPolicy());
        assertEquals(suppression, tenant.suppressionAttributes());
        assertEquals(List.of(new Tag("Step", step)), StackTags.others(tenant.tags(), Tag::key));
        assertEquals(List.of(sets).stream().map(set -> ARN + "configuration-set/" + stack.name() + "-" + set).toList(),
                tenants.listTenantResources(tenant, null, REGION).stream()
                        .map(TenantResourceAssociation::resourceArn).toList());
    }

    @Test
    void poolsTemplatesAndFiltersChangeAndRollBack() {
        String name = stack.name();
        Stack created = stack.create(settings("one", "STANDARD", ""));
        assertEquals(name, output(created, "Pool"));
        assertEquals(name, output(created, "Template"));
        assertEquals(name + "-one", output(created, "Filter"));
        assertEquals(output(created, "Filter"), output(created, "FilterId"));
        assertSettings("one", "STANDARD");

        stack.update(settings("two", "MANAGED", failingResourceAfter("Settled")), "UPDATE_ROLLBACK_COMPLETE");
        assertSettings("one", "STANDARD");

        stack.update(settings("two", "MANAGED", ""), "UPDATE_COMPLETE");
        assertSettings("two", "MANAGED");
        stack.update(settings("three", "STANDARD", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertSettings("two", "MANAGED");

        CfnStackWaits.deleteStack(name);
        assertFalse(pools.dedicatedIpPoolExists(name, REGION));
        assertEquals(Optional.empty(), templates.find(name, REGION));
        assertEquals(List.of(), filters());
    }

    private void assertSettings(String step, String mode) {
        assertEquals(mode, pools.getDedicatedIpPool(stack.name(), REGION).getScalingMode());
        assertEquals(List.of(new Tag("Step", step)),
                StackTags.others(pools.getDedicatedIpPool(stack.name(), REGION).getTags(), Tag::key));
        CustomVerificationEmailTemplate template = templates.getCustomVerificationEmailTemplate(stack.name(), REGION);
        assertEquals(step, template.getTemplateSubject());
        assertEquals("https://example.com/" + step, template.getSuccessRedirectionURL());
        assertEquals(List.of(new Tag("Step", step)), StackTags.others(template.getTags(), Tag::key));
        assertEquals(List.of(stack.name() + "-" + step), filters());
    }

    private List<String> filters() {
        return receipts.listReceiptFilters(REGION).stream().map(ReceiptFilter::getName)
                .filter(filter -> filter.startsWith(stack.name())).toList();
    }

    @Test
    void theDeliverabilityManagerIsTurnedOnAndOffAndAFailedStackLeavesIt() {
        AccountVdmAttributes before = accounts.findAccountVdmAttributes(REGION).orElse(null);
        AccountVdmAttributes own = new AccountVdmAttributes(true, false, true);
        try {
            CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
            accounts.restoreAccountVdmAttributes(REGION, null);
            CfnStackWaits.createStack(stacks, stack.name(), manager("ENABLED", failingResourceAfter("Vdm")),
                    "ROLLBACK_COMPLETE");
            assertNull(accounts.findAccountVdmAttributes(REGION).orElse(null));
            CfnStackWaits.deleteStack(stack.name());

            accounts.putAccountVdmAttributes(REGION, own);
            CfnStackWaits.createStack(stacks, stack.name(), manager("ENABLED", failingResourceAfter("Vdm")),
                    "ROLLBACK_COMPLETE");
            assertEquals(own, accounts.findAccountVdmAttributes(REGION).orElseThrow());
            CfnStackWaits.deleteStack(stack.name());

            stack.create(manager("ENABLED", ""));
            assertEquals(new AccountVdmAttributes(true, true, false),
                    accounts.findAccountVdmAttributes(REGION).orElseThrow());
            stack.update(manager("DISABLED", failingResourceAfter("Vdm")), "UPDATE_ROLLBACK_COMPLETE");
            assertTrue(accounts.findAccountVdmAttributes(REGION).orElseThrow().engagementMetrics());
            stack.update(manager("DISABLED", ""), "UPDATE_COMPLETE");
            assertEquals(new AccountVdmAttributes(true, false, false),
                    accounts.findAccountVdmAttributes(REGION).orElseThrow());
            CfnStackWaits.deleteStack(stack.name());
            assertFalse(accounts.isVdmEnabled(REGION));
        } finally {
            accounts.restoreAccountVdmAttributes(REGION, before);
        }
    }

    private static String suppression(String reason, String scope) {
        return "\"SuppressionAttributes\": {\"SuppressedReasons\": [\"" + reason + "\"], \"SuppressionScope\": \""
                + scope + "\"},";
    }

    private String tenant(String step, String policy, String suppression, String more) {
        return """
                {"Resources": {
                  "One": {"Type": "AWS::SES::ConfigurationSet", "Properties": {"Name": "%1$s-set-one"}},
                  "Two": {"Type": "AWS::SES::ConfigurationSet", "Properties": {"Name": "%1$s-set-two"}},
                  "Own": {"Type": "AWS::SES::ConfigurationSet", "Properties": {"Name": "%1$s-own"}},
                  "Tenant": {"Type": "AWS::SES::Tenant", "DependsOn": ["One", "Two", "Own"], "Properties": {
                    "TenantName": "%1$s", "ResourceAssociations": [
                      {"ResourceArn": "%5$sconfiguration-set/%1$s-set-%2$s"}], %4$s
                    "ReputationEntity": {"Policy": {"ReputationEntityPolicy": "%6$s%3$s"}},
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}}%7$s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Tenant"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Tenant", "Arn"]}}}}"""
                .formatted(stack.name(), step, policy, suppression, ARN, POLICY, more);
    }

    private String settings(String step, String mode, String more) {
        return """
                {"Resources": {
                  "Sender": {"Type": "AWS::SES::EmailIdentity", "Properties": {"EmailIdentity": "%1$s@example.com"}},
                  "Template": {"Type": "AWS::SES::CustomVerificationEmailTemplate", "Properties": {
                    "TemplateName": "%1$s", "FromEmailAddress": {"Ref": "Sender"}, "TemplateSubject": "%2$s",
                    "TemplateContent": "<p>%2$s</p>", "SuccessRedirectionURL": "https://example.com/%2$s",
                    "FailureRedirectionURL": "https://example.com/failed",
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Filter": {"Type": "AWS::SES::ReceiptFilter", "DependsOn": "Template", "Properties": {
                    "Filter": {"Name": "%1$s-%2$s", "IpFilter": {"Policy": "Block", "Cidr": "10.0.0.1/24"}}}},
                  "Pool": {"Type": "AWS::SES::DedicatedIpPool", "DependsOn": "Filter", "Properties": {
                    "PoolName": "%1$s", "ScalingMode": "%3$s", "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Settled": {"Type": "AWS::CloudFormation::WaitConditionHandle", "DependsOn": "Pool"}%4$s},
                 "Outputs": {"Template": {"Value": {"Ref": "Template"}}, "Filter": {"Value": {"Ref": "Filter"}},
                  "FilterId": {"Value": {"Fn::GetAtt": ["Filter", "Id"]}}, "Pool": {"Value": {"Ref": "Pool"}}}}"""
                .formatted(stack.name(), step, mode, more);
    }

    private static String manager(String metrics, String more) {
        return """
                {"Resources": {"Vdm": {"Type": "AWS::SES::VdmAttributes", "Properties": {
                   "DashboardAttributes": {"EngagementMetrics": "%s"}}}%s}}""".formatted(metrics, more);
    }
}
