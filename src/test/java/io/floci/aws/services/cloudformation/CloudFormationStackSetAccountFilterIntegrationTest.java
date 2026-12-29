package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.AccountFilterType;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceSummary;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The accounts that a stack's service-managed stack set takes of an organizational unit. */
@QuarkusTest
class CloudFormationStackSetAccountFilterIntegrationTest {

    private static final String MANAGEMENT = "444444444409";
    private static final String TEMPLATE = """
            {"Resources":{"Handle":{"Type":"AWS::CloudFormation::WaitConditionHandle"}}}""";
    private static final String FAILS_AFTER_THE_SET = """
            ,"Broken":{"Type":"AWS::CloudFormation::Stack","DependsOn":"Set","Properties":{}}}}""";

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final String name = "filtered-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;
    private String root;
    private String unit;
    private String one;
    private String two;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createOrganization() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), MANAGEMENT, Region.US_EAST_1);
        root = organizations.createWithTrustedAccess(MANAGEMENT);
        unit = organizations.createOu(MANAGEMENT, root, "Filtered");
        one = organizations.createAccount(MANAGEMENT, "one-" + name + "@example.com", "One", unit, root);
        two = organizations.createAccount(MANAGEMENT, "two-" + name + "@example.com", "Two", unit, root);
    }

    @AfterEach
    void deleteOrganization() {
        CfnStackWaits.deleteStack(cloudFormation, name);
        organizations.cleanup();
        cloudFormation.close();
    }

    @Test
    void theFilterTellsTheAccountsThatHaveAnInstance() {
        CfnStackWaits.createStack(cloudFormation, name, stack(group("INTERSECTION", one)), "CREATE_COMPLETE");
        assertEquals(Set.of(one), accounts());

        String others = stack(group("DIFFERENCE", one));
        CfnStackWaits.updateStack(cloudFormation, name, failing(others), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(one), accounts());

        CfnStackWaits.updateStack(cloudFormation, name, others, "UPDATE_COMPLETE");
        assertEquals(Set.of(two), accounts());

        CfnStackWaits.updateStack(cloudFormation, name, stack(group("NONE", null)), "UPDATE_COMPLETE");
        assertEquals(Set.of(one, two), accounts());

        CfnStackWaits.updateStack(cloudFormation, name, stack(group("INTERSECTION", two)), "UPDATE_COMPLETE");
        assertEquals(Set.of(two), accounts());
    }

    @Test
    void aGroupThatNamesAnInstanceOfAnotherIsRefused() {
        String whole = group("NONE", null).replace(",\"AccountFilterType\":\"NONE\"", "");
        CfnStackWaits.createStack(cloudFormation, name, stack(whole), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cloudFormation, name, stack(whole + "," + whole), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of(one, two), accounts());
        String reasons = cloudFormation.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).map(String::valueOf).collect(Collectors.joining("\n"));
        assertTrue(reasons.contains("Stack instance [" + unit + ",us-east-1] is duplicated"), reasons);
    }

    @Test
    void aRollbackLeavesTheInstancesFromBeforeTheUpdate() {
        CfnStackWaits.createStack(cloudFormation, name, stack(group("INTERSECTION", one)), "CREATE_COMPLETE");
        cloudFormation.createStackInstances(request -> request.stackSetName(name).regions("us-east-1")
                .deploymentTargets(targets -> targets.organizationalUnitIds(unit)
                        .accountFilterType(AccountFilterType.INTERSECTION).accounts(two)));
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> stacks().keySet().equals(Set.of(one, two)));
        Map<String, String> before = stacks();

        CfnStackWaits.updateStack(cloudFormation, name, failing(stack(group("NONE", null))),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, stacks());
        assertEquals(Set.of(unit), targets());
    }

    @Test
    void aRollbackLeavesAnInstanceTheUpdateGaveToAUnitBelow() {
        String ofTheRoot = group("NONE", null).replace(unit, root);
        CfnStackWaits.createStack(cloudFormation, name, stack(ofTheRoot), "CREATE_COMPLETE");
        Map<String, String> before = stacks();
        assertEquals(Set.of(one, two), before.keySet());

        CfnStackWaits.updateStack(cloudFormation, name, failing(stack(group("DIFFERENCE", one).replace(unit, root)
                + "," + group("INTERSECTION", one))), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, stacks());
        assertEquals(Set.of(root), targets());
    }

    private static String failing(String stack) {
        return stack.substring(0, stack.length() - 2) + FAILS_AFTER_THE_SET;
    }

    /** The stack of each account's instance. */
    private Map<String, String> stacks() {
        return cloudFormation.listStackInstances(request -> request.stackSetName(name)).summaries().stream()
                .collect(Collectors.toMap(StackInstanceSummary::account, StackInstanceSummary::stackId));
    }

    private Set<String> targets() {
        return cloudFormation.listStackSetAutoDeploymentTargets(request -> request.stackSetName(name)).summaries()
                .stream().map(target -> target.organizationalUnitId()).collect(Collectors.toSet());
    }

    private Set<String> accounts() {
        return cloudFormation.listStackInstances(request -> request.stackSetName(name)).summaries().stream()
                .map(instance -> instance.account()).collect(Collectors.toSet());
    }

    private String stack(String groups) {
        return """
                {"Resources":{"Set":{"Type":"AWS::CloudFormation::StackSet","Properties":{"StackSetName":"%s",
                 "PermissionModel":"SERVICE_MANAGED","AutoDeployment":{"Enabled":false},"TemplateBody":%s,
                 "StackInstancesGroup":[%s]}}}}""".formatted(name,
                JacksonConfig.jsonMapper().writeValueAsString(TEMPLATE), groups);
    }

    private String group(String filter, String account) {
        return """
                {"DeploymentTargets":{"OrganizationalUnitIds":["%s"],"AccountFilterType":"%s"%s},
                 "Regions":["us-east-1"]}""".formatted(unit, filter,
                account == null ? "" : ",\"Accounts\":[\"" + account + "\"]");
    }
}
