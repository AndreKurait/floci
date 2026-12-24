package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack changes an application, its assignments and a parameter's policy only for who may change that one. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSsoApplicationIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    SsoAdminService sso;
    @Inject
    SsmService ssm;

    @Test
    void anApplicationIsChangedAndTaggedOnlyByWhoMayChangeThatOne() {
        String instance = instance();
        String made = application(instance, "one", "");
        assertCreateRefused(caller(STACKS_ONLY, allow("sso:UpdateApplication")), made, "sso:CreateApplication", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("sso:CreateApplication")), made, "CREATE_COMPLETE");
        String arn = applications(instance);
        String other = arn.substring(0, arn.length() - 4) + "0000";

        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "sso:UpdateApplication", other)),
                application(instance, "two", ""), "sso:UpdateApplication");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "sso:UpdateApplication", arn)),
                application(instance, "two", ""), "UPDATE_COMPLETE");
        String tagged = application(instance, "two", ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]");
        assertUpdateRefused(caller(STACKS_ONLY, allow("sso:UpdateApplication"),
                statement("Allow", "sso:TagResource", other)), tagged, "sso:TagResource");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "sso:TagResource", instance)), tagged,
                "sso:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "sso:TagResource", instance),
                statement("Allow", "sso:TagResource", arn)), tagged, "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "sso:UntagResource", instance)),
                application(instance, "two", ""), "sso:UntagResource");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "sso:DeleteApplication", arn)));
    }

    @Test
    void anApplicationIsAssignedOnlyByWhoMayAssignIt() {
        String instance = instance();
        RequestScopes.runAs(account, REGION, () -> sso.createApplication(json("""
                {"InstanceArn": "%s", "Name": "app",
                  "ApplicationProviderArn": "arn:aws:sso::aws:applicationProvider/custom"}""".formatted(instance)),
                account, REGION));
        String arn = applications(instance);
        String assignment = resource("AWS::SSO::ApplicationAssignment", """
                "ApplicationArn": "%s", "PrincipalType": "USER",
                "PrincipalId": "11111111-2222-4333-8444-555555555555\"""".formatted(arn));
        assertCreateRefused(caller(STACKS_ONLY, allow("sso:DeleteApplicationAssignment")), assignment,
                "sso:CreateApplicationAssignment", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", "sso:CreateApplicationAssignment", arn)),
                assignment, "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "sso:DeleteApplicationAssignment", arn)));
    }

    @Test
    void aParameterIsSharedOnlyByWhoMayShareThatOne() {
        String arn = "arn:aws:ssm:us-east-1:" + account + ":parameter/shared";
        RequestScopes.runAs(account, REGION, () -> ssm.putParameter("/shared", "v", "String", null, true, null, null,
                null, "Advanced", null, REGION));
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", "ssm:PutResourcePolicy", arn + "-other")),
                sharing(arn, "ssm:GetParameter"), "ssm:PutResourcePolicy", arn);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", "ssm:PutResourcePolicy", arn)),
                sharing(arn, "ssm:GetParameter"), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "ssm:PutResourcePolicy", arn + "-other")),
                sharing(arn, "ssm:GetParameters"), "ssm:PutResourcePolicy");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "ssm:DeleteResourcePolicy", arn)));
    }

    private String instance() {
        return RequestScopes.callAs(account, REGION,
                () -> sso.createInstance(json("{}"), account, REGION).instanceArn());
    }

    private String applications(String instance) {
        return RequestScopes.callAs(account, REGION, () -> sso.listApplications(
                json("{\"InstanceArn\": \"" + instance + "\"}"), account).items().getFirst().applicationArn());
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private static String application(String instance, String name, String more) {
        return resource("AWS::SSO::Application", """
                "InstanceArn": "%s", "ApplicationProviderArn": "arn:aws:sso::aws:applicationProvider/custom",
                "Name": "%s"%s""".formatted(instance, name, more));
    }

    private static String sharing(String arn, String action) {
        return resource("AWS::SSM::ResourcePolicy", """
                "ResourceArn": "%s", "Policy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"AWS": "arn:aws:iam::111122223333:root"}, "Action": "%s", "Resource": "*"}]}"""
                .formatted(arn, action));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
