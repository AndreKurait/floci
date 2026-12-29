package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.sagemaker.SageMakerDomainService;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess.KeyUse;
import io.floci.aws.services.sagemaker.SageMakerModelPackageGroupService;
import io.floci.aws.services.sagemaker.SageMakerNotebookService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stack makes, changes and deletes SageMaker resources only for a caller who may do so and pass their roles. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSageMakerIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String TRUST_SAGEMAKER = TRUST_EC2.replace("ec2.", "sagemaker.");

    @Inject
    SageMakerDomainService studio;
    @Inject
    SageMakerNotebookService notebooks;
    @Inject
    SageMakerModelPackageGroupService groups;
    @Inject
    ObjectMapper mapper;

    @Test
    void aDomainIsMadeAndChangedOnlyByWhoMayDoItAndPassItsRole() {
        String first = role("first");
        String second = role("second");
        String passFirst = statement("Allow", "iam:PassRole", first);
        String passSecond = statement("Allow", "iam:PassRole", second);
        assertCreateRefused(caller(STACKS_ONLY, allow("sagemaker:*")), domain(first, "ENABLED"), "iam:PassRole",
                first);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("sagemaker:CreateDomain"), passFirst),
                domain(first, "ENABLED"), "CREATE_COMPLETE");

        assertUpdateRefused(caller(STACKS_ONLY, allow("sagemaker:*"), passFirst), domain(second, "ENABLED"),
                "iam:PassRole");
        assertUpdateRefused(caller(STACKS_ONLY, allow("sagemaker:CreateApp"), passFirst), domain(first, "DISABLED"),
                "sagemaker:UpdateDomain");
        assertUpdateRefused(caller(STACKS_ONLY, passFirst,
                        statement("Allow", "sagemaker:UpdateDomain", arn("domain/d-000000000000"))),
                domain(first, "DISABLED"), "sagemaker:UpdateDomain");
        String arn = arn("domain/" + domainId());
        deploy("UpdateStack", caller(STACKS_ONLY, passSecond, statement("Allow", "sagemaker:UpdateDomain", arn)),
                domain(second, "DISABLED"), "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "sagemaker:DeleteDomain", arn)));
    }

    @Test
    void aProfileIsMadeOnlyByWhoMayPassItsRole() {
        String role = role("user");
        String domain = RequestScopes.callAs(account, REGION, () -> studio.createDomain(mapper.readTree("""
                {"DomainName": "given", "AuthMode": "IAM", "DefaultUserSettings": {}}"""), REGION,
                KeyUse.UNASKED)).path("DomainId").asString();
        String template = resource("AWS::SageMaker::UserProfile", """
                "DomainId": "%s", "UserProfileName": "ada", "UserSettings": {"ExecutionRole": "%s"}"""
                .formatted(domain, role));
        String create = statement("Allow", "sagemaker:CreateUserProfile", arn("user-profile/" + domain + "/ada"));
        assertCreateRefused(caller(STACKS_ONLY, create), template, "iam:PassRole", role);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, create, statement("Allow", "iam:PassRole", role)), template,
                "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY,
                statement("Allow", "sagemaker:DeleteUserProfile", arn("user-profile/" + domain + "/ada"))));
    }

    /** A stack's request is checked with the condition keys the same request of the caller's own would be. */
    @Test
    void aModelOrADomainIsMadeAndChangedOnlyAsTheConditionsOfTheCallersPolicyAllow() {
        String isolated = """
                {"Effect": "Allow", "Action": "sagemaker:CreateModel", "Resource": "*",
                 "Condition": {"Bool": {"sagemaker:NetworkIsolation": "true"}}}""";
        assertCreateRefused(caller(STACKS_ONLY, isolated), model(false), "sagemaker:CreateModel", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, isolated), model(true), "CREATE_COMPLETE");
        deleteStack(root);

        String role = role("grouped");
        deploy("CreateStack", root, domain(role, "ENABLED"), "CREATE_COMPLETE");
        String passes = statement("Allow", "iam:PassRole", role);
        String denied = """
                {"Effect": "Deny", "Action": "sagemaker:UpdateDomain", "Resource": "*", "Condition":
                 {"ForAnyValue:StringEquals": {"sagemaker:VpcSecurityGroupIds": "sg-0123456789abcdef0"}}}""";
        assertUpdateRefused(caller(STACKS_ONLY, passes, allow("sagemaker:UpdateDomain"), denied),
                domain(role, "DISABLED", "sg-0123456789abcdef0"), "sagemaker:UpdateDomain");
        deploy("UpdateStack", caller(STACKS_ONLY, passes, allow("sagemaker:UpdateDomain"), denied),
                domain(role, "DISABLED", "sg-0fedcba9876543210"), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aNotebookThatRunsIsChangedAndDeletedOnlyByWhoMayStopAndStartIt() {
        String role = role("notebook");
        String passes = statement("Allow", "iam:PassRole", role);
        assertCreateRefused(caller(STACKS_ONLY, allow("sagemaker:*")), notebook(role, "ml.t3.medium"),
                "iam:PassRole", role);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("sagemaker:CreateNotebookInstance"), passes),
                notebook(role, "ml.t3.medium"), "CREATE_COMPLETE");

        String update = "sagemaker:UpdateNotebookInstance";
        String stop = "sagemaker:StopNotebookInstance";
        String start = "sagemaker:StartNotebookInstance";
        String larger = notebook(role, "ml.t3.large");
        assertNotebookKept(caller(STACKS_ONLY, passes, allow(stop, start)), larger, update);
        assertNotebookKept(caller(STACKS_ONLY, passes, allow(update, start)), larger, stop);
        assertNotebookKept(caller(STACKS_ONLY, passes, allow(update, stop)), larger, start);
        deploy("UpdateStack", caller(STACKS_ONLY, passes, allow(update, stop, start)), larger, "UPDATE_COMPLETE");
        assertNotebook("ml.t3.large");

        cfn("DeleteStack", caller(STACKS_ONLY, allow("sagemaker:DeleteNotebookInstance"))).when().post("/").then()
                .statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertNotebook("ml.t3.large");
        deleteStack(caller(STACKS_ONLY, allow("sagemaker:DeleteNotebookInstance", stop)));
    }

    /** Another caller may continue the rollback, who needs the right to stop and start the instance too. */
    @Test
    void aNotebookThatRunsIsPutBackOnlyByWhoMayStopAndStartIt() {
        String role = role("notebook");
        String passes = statement("Allow", "iam:PassRole", role);
        String tag = "sagemaker:AddTags";
        String update = "sagemaker:UpdateNotebookInstance";
        String stop = "sagemaker:StopNotebookInstance";
        String start = "sagemaker:StartNotebookInstance";
        deploy("CreateStack", root, notebook(role, "ml.t3.medium").replace("\"NotebookInstanceName\"",
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], \"NotebookInstanceName\""), "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, passes, allow(update, stop, start, "sagemaker:DeleteTags")),
                notebook(role, "ml.t3.large"), tag);
        continueRollback(caller(STACKS_ONLY, passes, allow(tag, update, start)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + stop));
        continueRollback(caller(STACKS_ONLY, passes, allow(tag, update, stop)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + start));
        assertNotebook("ml.t3.large");
        continueRollback(caller(STACKS_ONLY, passes, allow(tag, update, stop, start)), "UPDATE_ROLLBACK_COMPLETE");
        assertNotebook("ml.t3.medium");
        deleteStack(root);
    }

    @Test
    void aModelPackageGroupsPolicyIsWrittenAndTakenAwayOnlyByWhoMayDoThat() {
        String create = "sagemaker:CreateModelPackageGroup";
        String put = "sagemaker:PutModelPackageGroupPolicy";
        String take = "sagemaker:DeleteModelPackageGroupPolicy";
        String delete = "sagemaker:DeleteModelPackageGroup";
        assertCreateRefused(caller(STACKS_ONLY, allow(create, delete)), group("one"), put, "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create, put)), group("one"), "CREATE_COMPLETE");

        assertGroupKept(caller(STACKS_ONLY, allow(create, take)), group("two"), put);
        assertGroupKept(caller(STACKS_ONLY, allow(create, put)), group(null), take);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(take)), group(null), "UPDATE_COMPLETE");
        assertThat(assertThrows(AwsException.class, this::groupPolicy).getMessage(), containsString("Policy"));
        deleteStack(caller(STACKS_ONLY, allow(delete)));
    }

    private String role(String name) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name + "-" + suffix, TRUST_SAGEMAKER,
                NOTHING);
    }

    private String arn(String resource) {
        return "arn:aws:sagemaker:" + REGION + ":" + account + ":" + resource;
    }

    private String domainId() {
        return RequestScopes.callAs(account, REGION, () -> studio.listDomains(mapper.createObjectNode(), REGION))
                .path("Domains").path(0).path("DomainId").asString();
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
        assertEquals("ENABLED", RequestScopes.callAs(account, REGION, () -> studio.describeDomain(
                mapper.createObjectNode().put("DomainId", domainId()), REGION))
                .path("DomainSettings").path("DockerSettings").path("EnableDockerAccess").asString());
    }

    private void assertNotebookKept(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
        assertNotebook("ml.t3.medium");
    }

    private void assertNotebook(String instanceType) {
        JsonNode notebook = RequestScopes.callAs(account, REGION, () -> notebooks.describeNotebookInstance(
                mapper.createObjectNode().put("NotebookInstanceName", "notebook-" + suffix), REGION));
        assertEquals(instanceType, notebook.path("InstanceType").asString());
        assertEquals("InService", notebook.path("NotebookInstanceStatus").asString());
    }

    private void assertGroupKept(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
        assertThat(groupPolicy(), containsString("\"one\""));
    }

    private String groupPolicy() {
        return RequestScopes.callAs(account, REGION, () -> groups.getPolicy(mapper.createObjectNode()
                .put("ModelPackageGroupName", "models-" + suffix), REGION)).path("ResourcePolicy").asString();
    }

    private String notebook(String role, String instanceType) {
        return resource("AWS::SageMaker::NotebookInstance", """
                "NotebookInstanceName": "notebook-%s", "RoleArn": "%s", "InstanceType": "%s\""""
                .formatted(suffix, role, instanceType));
    }

    /** A group whose policy has one statement of that ID, or a group without a policy. */
    private String group(String sid) {
        String policy = sid == null ? "" : """
                , "ModelPackageGroupPolicy": {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Allow",
                  "Principal": {"AWS": "%s"}, "Action": "sagemaker:DescribeModelPackageGroup", "Resource": "*"}]}"""
                .formatted(sid, account);
        return resource("AWS::SageMaker::ModelPackageGroup", "\"ModelPackageGroupName\": \"models-" + suffix + "\""
                + policy);
    }

    private String model(boolean isolated) {
        return resource("AWS::SageMaker::Model", """
                "ModelName": "isolated-%s", "PrimaryContainer": {"Image": "image"},
                "EnableNetworkIsolation": %s""".formatted(suffix, isolated));
    }

    private static String domain(String role, String docker, String group) {
        return resource("AWS::SageMaker::Domain", """
                "DomainName": "studio", "AuthMode": "IAM", "DefaultUserSettings": {"ExecutionRole": "%s"},
                "DomainSettings": {"SecurityGroupIds": ["%s"],
                                   "DockerSettings": {"EnableDockerAccess": "%s"}}""".formatted(role, group, docker));
    }

    private static String domain(String role, String docker) {
        return resource("AWS::SageMaker::Domain", """
                "DomainName": "studio", "AuthMode": "IAM", "DefaultUserSettings": {"ExecutionRole": "%s"},
                "DomainSettings": {"DockerSettings": {"EnableDockerAccess": "%s"}}""".formatted(role, docker));
    }
}
