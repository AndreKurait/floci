package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.AccessControlAttribute;
import io.floci.aws.services.ssoadmin.model.SsoApplication;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stack's IAM Identity Center applications, their assignments and the attributes that control access. */
@QuarkusTest
class CloudFormationSsoApplicationIntegrationTest {

    /** IAM Identity Center allows an account one instance, so no other test may make one in this. */
    private static final String ACCOUNT = "417263958031";
    private static final String USER = "11111111-2222-4333-8444-555555555555";

    @Inject
    SsoAdminService sso;

    @Test
    void applicationsTheirAssignmentsAndTheAttributesFollowTheTemplate() {
        String stack = "cfn-sso-app-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, template("one", "ENABLED", "USER", ""),
                        "CREATE_COMPLETE");
                String application = output(created, "Application");
                assertEquals(application, output(created, "ApplicationArn"));
                assertEquals(application + "|USER|" + USER, output(created, "Assignment"));
                assertEquals(output(created, "Instance"), output(created, "Attributes"));
                inAccount(() -> assertHeld(created, "one", "ENABLED", "USER"));

                CfnStackWaits.updateStack(cfn, stack, template("two", "DISABLED", "GROUP",
                        failingResourceAfter("Settled")), "UPDATE_ROLLBACK_COMPLETE");
                inAccount(() -> assertHeld(created, "one", "ENABLED", "USER"));

                Stack updated = CfnStackWaits.updateStack(cfn, stack, template("two", "DISABLED", "GROUP", ""),
                        "UPDATE_COMPLETE");
                assertEquals(application, output(updated, "Application"));
                inAccount(() -> assertHeld(updated, "two", "DISABLED", "GROUP"));

                CfnStackWaits.updateStack(cfn, stack, """
                        {"Resources": {"Instance": {"Type": "AWS::SSO::Instance"}}}""", "UPDATE_COMPLETE");
                inAccount(() -> {
                    assertThrows(AwsException.class, () -> application(application));
                    assertThrows(AwsException.class, () -> sso.getInstanceAccessControlAttributeConfiguration(
                            output(created, "Instance")));
                });
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static void inAccount(Runnable check) {
        RequestScopes.runAs(ACCOUNT, Region.US_EAST_1.id(), check);
    }

    private void assertHeld(Stack stack, String step, String status, String principalType) {
        SsoApplication application = application(output(stack, "Application"));
        assertEquals(step, application.name());
        assertEquals("the " + step, application.description());
        assertEquals(status, application.status());
        assertEquals("ENABLED", application.portalOptions().visibility());
        assertEquals("https://example.com/" + step, application.portalOptions().signInOptions().applicationUrl());
        assertEquals(output(stack, "StoreArn"), application.identityStoreArn());
        assertEquals(Map.of("Step", step), StackTags.others(sso.storedTags(application.applicationArn())));
        assertEquals(List.of(new AccessControlAttribute(step, "${path:enterprise.costCenter}")),
                sso.getInstanceAccessControlAttributeConfiguration(output(stack, "Instance"))
                        .accessControlAttributes());
        assertEquals(1, sso.listApplicationAssignments(json("{\"ApplicationArn\": \"%s\"}"
                .formatted(application.applicationArn()))).items().size());
        assertEquals(principalType, sso.describeApplicationAssignment(json("""
                {"ApplicationArn": "%s", "PrincipalType": "%s", "PrincipalId": "%s"}"""
                .formatted(application.applicationArn(), principalType, USER))).principalType());
    }

    private SsoApplication application(String arn) {
        return sso.describeApplication(json("{\"ApplicationArn\": \"" + arn + "\"}"));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static String template(String step, String status, String principalType, String more) {
        return """
                {"Resources": {
                  "Instance": {"Type": "AWS::SSO::Instance"},
                  "Application": {"Type": "AWS::SSO::Application", "Properties": {
                    "InstanceArn": {"Ref": "Instance"}, "Name": "%1$s", "Description": "the %1$s", "Status": "%2$s",
                    "ApplicationProviderArn": "arn:aws:sso::aws:applicationProvider/custom",
                    "PortalOptions": {"Visibility": "ENABLED", "SignInOptions": {"Origin": "APPLICATION",
                      "ApplicationUrl": "https://example.com/%1$s"}},
                    "Tags": [{"Key": "Step", "Value": "%1$s"}]}},
                  "Assignment": {"Type": "AWS::SSO::ApplicationAssignment", "Properties": {
                    "ApplicationArn": {"Ref": "Application"}, "PrincipalType": "%3$s", "PrincipalId": "%4$s"}},
                  "Attributes": {"Type": "AWS::SSO::InstanceAccessControlAttributeConfiguration", "Properties": {
                    "InstanceArn": {"Ref": "Instance"}, "AccessControlAttributes": [
                      {"Key": "%1$s", "Value": {"Source": ["${path:enterprise.costCenter}"]}}]}},
                  "Settled": {"Type": "AWS::CloudFormation::WaitConditionHandle",
                    "DependsOn": ["Assignment", "Attributes"]}%5$s},
                 "Outputs": {
                  "Instance": {"Value": {"Ref": "Instance"}},
                  "Application": {"Value": {"Ref": "Application"}},
                  "ApplicationArn": {"Value": {"Fn::GetAtt": ["Application", "ApplicationArn"]}},
                  "StoreArn": {"Value": {"Fn::GetAtt": ["Application", "IdentityStoreArn"]}},
                  "Assignment": {"Value": {"Ref": "Assignment"}},
                  "Attributes": {"Value": {"Ref": "Attributes"}}}}""".formatted(step, status, principalType, USER, more);
    }
}
