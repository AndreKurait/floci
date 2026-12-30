package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackInstance;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.cloudformation.model.StackSetStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSummary;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.trustPolicy;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An instance of a stack set with self-managed permissions is deployed and deleted as the execution role the stack set
 * names in the target account, which the administration role it names in its own account assumes
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-prereqs-self-managed.html). Every request
 * is the administrator account's root's, so what is refused is refused to the roles.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationStackSetRolesIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final AtomicLong TARGETS = new AtomicLong(869000000000L);
    private static final String REGION = "us-east-1";
    private static final String ADMINISTRATION = "AWSCloudFormationStackSetAdministrationRole";
    private static final String EXECUTION = "AWSCloudFormationStackSetExecutionRole";
    private static final String CLOUDFORMATION = serviceTrust("cloudformation.amazonaws.com");
    private static final String ASSUME = statement("Allow", "sts:AssumeRole", "*");
    private static final String ALL = statement("Allow", "*", "*");
    private static final String QUEUES = statement("Allow", "sqs:*", "*");
    private static final String QUEUE = "{\"Resources\":{\"Made\":{\"Type\":\"AWS::SQS::Queue\"}}}";
    private static final String TOPIC = "{\"Resources\":{\"Made\":{\"Type\":\"AWS::SQS::Queue\"},"
            + "\"More\":{\"Type\":\"AWS::SNS::Topic\"}}}";

    private final String set = "set-" + suffix;
    private final String named = "narrow-" + suffix;
    private final String target = Long.toString(TARGETS.incrementAndGet());
    private CloudFormationClient administrator;
    private CloudFormationClient owner;

    @BeforeEach
    void setUp() {
        administrator = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        owner = AwsTestClients.create(CloudFormationClient.builder(), target, Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        if (administrator.listStackSets(request -> request.status(StackSetStatus.ACTIVE)).summaries().stream()
                .anyMatch(left -> set.equals(left.stackSetName()))) {
            if (!administrator.listStackInstances(request -> request.stackSetName(set)).summaries().isEmpty()) {
                delete(true);
            }
            administrator.deleteStackSet(request -> request.stackSetName(set));
        }
        for (StackSummary stack : stacks()) {
            CfnStackWaits.deleteStack(owner, stack.stackName());
        }
        administrator.close();
        owner.close();
    }

    /** The default role is in the target account too, and may do everything. */
    @Test
    void anInstanceMayDoWhatTheExecutionRoleItsStackSetNamesMay() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(EXECUTION, account + ":root", ALL);
        executionRole(named, account + ":root", QUEUES);

        assertDeployed(deploy(named));

        // An update that names no role leaves the stack set the one it has.
        administrator.updateStackSet(request -> request.stackSetName(set).templateBody(TOPIC));
        assertFailed(instance());
        String refusal = CfnStackWaits.failedResourceReason(instance().stackId(), auth(target, "cloudformation"));
        assertThat(refusal, containsString("assumed-role/" + named + "/AWSCloudFormation"));
        assertThat(refusal, containsString("SNS:CreateTopic"));

        administrator.updateStackSet(request -> request.stackSetName(set).templateBody(TOPIC)
                .executionRoleName(EXECUTION));
        assertDeployed(instance());
        delete(false);
        assertDeleted();
    }

    @Test
    void theDefaultExecutionRoleIsNotNeededWhereTheStackSetNamesAnother() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(named, account + ":role/" + ADMINISTRATION, QUEUES);

        assertDeployed(deploy(named));
        delete(false);
        assertDeleted();
    }

    @Test
    void anInstanceIsRefusedWhereTheNamedExecutionRoleIsNotInItsAccount() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(EXECUTION, account + ":root", ALL);

        assertEquals(untrusted(named, ADMINISTRATION), assertFailed(deploy(named)));
        assertEquals(List.of(), stacks());

        executionRole(named, account + ":root", QUEUES);
        assertDeployed(retry());
    }

    @Test
    void anInstanceIsRefusedWhereItsExecutionRoleTrustsAnotherRoleThanTheOneThatAssumesIt() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        String other = "other-" + suffix;
        administrationRole(other, CLOUDFORMATION, ASSUME);
        executionRole(EXECUTION, account + ":role/" + other, ALL);

        assertEquals(untrusted(EXECUTION, ADMINISTRATION), assertFailed(deploy(null)));
        assertEquals(List.of(), stacks());

        administrator.updateStackSet(request -> request.stackSetName(set).usePreviousTemplate(true)
                .administrationRoleARN("arn:aws:iam::" + account + ":role/" + other));
        assertDeployed(instance());
    }

    @Test
    void anInstanceIsRefusedWithoutAnAdministrationRoleThatMayAssumeItsExecutionRole() {
        executionRole(EXECUTION, account + ":root", ALL);
        String noAdministration = "Account " + account + " should have '" + ADMINISTRATION
                + "' role with trust relationship to CloudFormation service.";

        assertEquals(noAdministration, assertFailed(deploy(null)));

        administrationRole(ADMINISTRATION, serviceTrust("lambda.amazonaws.com"), QUEUES);
        assertEquals(noAdministration, assertFailed(retry()));

        iam("UpdateAssumeRolePolicy", "RoleName", ADMINISTRATION, "PolicyDocument", CLOUDFORMATION).statusCode(200);
        assertEquals(untrusted(EXECUTION, ADMINISTRATION), assertFailed(retry()));
        assertEquals(List.of(), stacks());

        iam("PutRolePolicy", "RoleName", ADMINISTRATION, "PolicyName", "p", "PolicyDocument", policyOf(ASSUME))
                .statusCode(200);
        assertDeployed(retry());
    }

    @Test
    void anInstanceIsNotDeletedWithoutTheNamedExecutionRole() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(EXECUTION, account + ":root", ALL);
        executionRole(named, account + ":root", QUEUES);
        assertDeployed(deploy(named));
        EnforcementFixtures.removeRole(port(), auth(target, "iam"), named);

        delete(false);

        StackInstance kept = instance();
        assertEquals("INOPERABLE", kept.statusAsString());
        assertEquals(untrusted(named, ADMINISTRATION), assertFailed(kept));
        assertEquals(List.of("CREATE_COMPLETE"), stacks().stream().map(StackSummary::stackStatusAsString).toList());

        executionRole(named, account + ":root", QUEUES);
        delete(false);
        assertDeleted();
    }

    /** Leaving the stack takes nothing in the target account. */
    @Test
    void anInstanceWhoseStackIsRetainedNeedsNoExecutionRole() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(named, account + ":root", QUEUES);
        assertDeployed(deploy(named));
        EnforcementFixtures.removeRole(port(), auth(target, "iam"), named);

        delete(true);

        assertEquals(List.of(), administrator.listStackInstances(request -> request.stackSetName(set)).summaries());
        assertEquals(1, stacks().size());
    }

    /** The rollback of a stack's update deploys the instances again, as the roles the stack set had before it. */
    @Test
    void aStackGoesBackFromAnExecutionRoleTheTargetAccountLacks() {
        administrationRole(ADMINISTRATION, CLOUDFORMATION, ASSUME);
        executionRole(named, account + ":root", QUEUES);
        String holder = "holder-" + suffix;
        try {
            CfnStackWaits.createStack(administrator, holder, holding(named, QUEUE), "CREATE_COMPLETE");
            assertDeployed(instance());
            String stackId = instance().stackId();

            CfnStackWaits.updateStack(administrator, holder, holding("missing-" + suffix, TOPIC),
                    "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(named, administrator.describeStackSet(request -> request.stackSetName(set)).stackSet()
                    .executionRoleName());
            assertDeployed(instance());
            assertEquals(stackId, instance().stackId());
            assertEquals(List.of("Made"), owner.describeStackResources(request -> request.stackName(stackId))
                    .stackResources().stream().map(StackResource::logicalResourceId).toList());
        } finally {
            CfnStackWaits.deleteStack(administrator, holder);
        }
        assertEquals(List.of(), stacks());
    }

    /** A stack that holds the stack set with its one instance in the target account. */
    private String holding(String executionRoleName, String template) {
        return """
                {"Resources": {"Set": {"Type": "AWS::CloudFormation::StackSet", "Properties": {
                  "StackSetName": "%s", "PermissionModel": "SELF_MANAGED", "ExecutionRoleName": "%s",
                  "TemplateBody": "%s",
                  "StackInstancesGroup": [{"DeploymentTargets": {"Accounts": ["%s"]}, "Regions": ["%s"]}]}}}}"""
                .formatted(set, executionRoleName, template.replace("\"", "\\\""), target, REGION);
    }

    private void administrationRole(String name, String trust, String statements) {
        EnforcementFixtures.createRole(cleanup, port(), account, "/", name, trust, policyOf(statements));
    }

    /** A role of the target account that trusts {@code principal}, the account and resource of an IAM ARN. */
    private void executionRole(String name, String principal, String statements) {
        EnforcementFixtures.createRole(cleanup, port(), target, "/", name,
                trustPolicy("{\"AWS\":\"arn:aws:iam::" + principal + "\"}"), policyOf(statements));
    }

    /** Creates the stack set, with {@code executionRoleName} or none, and its one instance in the target account. */
    private StackInstance deploy(String executionRoleName) {
        administrator.createStackSet(request -> request.stackSetName(set).templateBody(QUEUE)
                .executionRoleName(executionRoleName));
        administrator.createStackInstances(request -> request.stackSetName(set).accounts(target).regions(REGION));
        return instance();
    }

    private StackInstance retry() {
        administrator.updateStackSet(request -> request.stackSetName(set).usePreviousTemplate(true));
        return instance();
    }

    private void delete(boolean retainStacks) {
        administrator.deleteStackInstances(request -> request.stackSetName(set).accounts(target).regions(REGION)
                .retainStacks(retainStacks));
    }

    private StackInstance instance() {
        return administrator.describeStackInstance(request -> request.stackSetName(set).stackInstanceAccount(target)
                .stackInstanceRegion(REGION)).stackInstance();
    }

    /** The stacks of the target account that are there. */
    private List<StackSummary> stacks() {
        Predicate<StackSummary> deleted = stack -> "DELETE_COMPLETE".equals(stack.stackStatusAsString());
        return owner.listStacks().stackSummaries().stream().filter(deleted.negate()).toList();
    }

    private String untrusted(String executionRole, String administrationRole) {
        return "Account " + target + " should have '" + executionRole + "' role with trust relationship to Role '"
                + administrationRole + "'.";
    }

    private static void assertDeployed(StackInstance instance) {
        assertEquals("SUCCEEDED", instance.stackInstanceStatus().detailedStatusAsString(), instance::statusReason);
        assertEquals("CURRENT", instance.statusAsString());
    }

    /** @return why */
    private static String assertFailed(StackInstance instance) {
        assertEquals("FAILED", instance.stackInstanceStatus().detailedStatusAsString());
        return instance.statusReason();
    }

    private void assertDeleted() {
        assertEquals(List.of(), administrator.listStackInstances(request -> request.stackSetName(set)).summaries());
        assertEquals(List.of(), stacks());
    }
}
