package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.DescribeRuleResponse;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a rule takes only a role EventBridge can assume, through PutRule and from a
 * stack. A refused PutRule stores no new rule and leaves a stored one as it was.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeRuleRoleIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String EVENTS = "events.amazonaws.com";
    private static final String EC2 = "ec2.amazonaws.com";
    private static final String OLD_PATTERN = "{\"source\":[\"before\"]}";
    private static final String NEW_PATTERN = "{\"source\":[\"after\"]}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private EventBridgeClient events;
    private String bus;

    @BeforeEach
    void createBus() {
        events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        bus = uniqueName("rule-role-bus");
        events.createEventBus(r -> r.name(bus));
    }

    @AfterEach
    void deleteBus() {
        events.listRules(r -> r.eventBusName(bus)).rules()
                .forEach(rule -> events.deleteRule(r -> r.name(rule.name()).eventBusName(bus)));
        events.deleteEventBus(r -> r.name(bus));
        events.close();
    }

    @Test
    void aNewRuleWithARoleEventBridgeCannotAssumeIsNotStored() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing");
        for (String role : List.of(missing, role(EC2))) {
            assertRefused(role, () -> putRule("rule", OLD_PATTERN, role));
            assertAwsError("ResourceNotFoundException", 400, () -> rule("rule"));
        }
    }

    @Test
    void aStoredRuleStaysWhenItsNewRoleCannotBeAssumed() {
        String role = role(EVENTS);
        String other = role(EC2);
        putRule("rule", OLD_PATTERN, role);

        assertRefused(other, () -> putRule("rule", NEW_PATTERN, other));

        assertEquals(role, rule("rule").roleArn());
        assertEquals(OLD_PATTERN, rule("rule").eventPattern());
    }

    @Test
    void theRolesTrustPolicySeesTheRulesArn() {
        String role = roleWithTrust(trust(EVENTS, """
                ,"Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:events:us-east-1:%s:rule/%s/blue*"},
                "StringEquals":{"aws:SourceAccount":"%s"}}""".formatted(ACCOUNT, bus, ACCOUNT)));

        assertRefused(role, () -> putRule("green", OLD_PATTERN, role));
        putRule("blue", OLD_PATTERN, role);

        assertEquals(role, rule("blue").roleArn());
    }

    @Test
    void aRuleThatNamesNoRoleIsNotChecked() {
        events.putRule(r -> r.name("rule").eventBusName(bus).eventPattern(OLD_PATTERN));

        assertEquals(OLD_PATTERN, rule("rule").eventPattern());
    }

    @Test
    void aStackWithSuchARoleFailsAndKeepsTheStoredRule() {
        String role = role(EVENTS);
        String other = role(EC2);
        String stack = uniqueName("rule-role");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            CfnStackWaits.createStack(cloudFormation, stack, ruleTemplate(OLD_PATTERN, other), "ROLLBACK_COMPLETE");
            assertReason(other, stack);
            assertAwsError("ResourceNotFoundException", 400, () -> rule("rule"));
            CfnStackWaits.deleteStack(cloudFormation, stack);

            CfnStackWaits.createStack(cloudFormation, stack, ruleTemplate(OLD_PATTERN, role), "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cloudFormation, stack, ruleTemplate(NEW_PATTERN, other),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertReason(other, stack);
                assertEquals(role, rule("rule").roleArn());
                assertEquals(OLD_PATTERN, rule("rule").eventPattern());
            } finally {
                CfnStackWaits.deleteStack(cloudFormation, stack);
            }
        }
    }

    /** CloudFormation makes no call for a rule whose properties stay as they are. */
    @Test
    void aStackUpdateChecksTheRoleOnlyOfARuleItChanges() {
        String role = role(EVENTS);
        String stack = uniqueName("rule-role");
        String template = ruleTemplate(OLD_PATTERN, role);
        String withMetadata = template.replace("\"Properties\"", "\"Metadata\": {\"Note\": \"new\"}, \"Properties\"");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            CfnStackWaits.createStack(cloudFormation, stack, template, "CREATE_COMPLETE");
            try {
                changeTrust(role, EC2);
                CfnStackWaits.updateStack(cloudFormation, stack, withMetadata, "UPDATE_COMPLETE");
                CfnStackWaits.updateStack(cloudFormation, stack, ruleTemplate(NEW_PATTERN, role),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertReason(role, stack);
                assertEquals(OLD_PATTERN, rule("rule").eventPattern());
            } finally {
                CfnStackWaits.deleteStack(cloudFormation, stack);
            }
        }
    }

    private String ruleTemplate(String pattern, String role) {
        return """
                {"Resources": {"Rule": {"Type": "AWS::Events::Rule", "Properties": {"Name": "rule",
                  "EventBusName": "%s", "EventPattern": %s, "RoleArn": "%s"}}}}
                """.formatted(bus, pattern, role);
    }

    private void putRule(String name, String pattern, String role) {
        events.putRule(r -> r.name(name).eventBusName(bus).eventPattern(pattern).roleArn(role));
    }

    private DescribeRuleResponse rule(String name) {
        return events.describeRule(r -> r.name(name).eventBusName(bus));
    }

    private String role(String principal) {
        return roleWithTrust(trust(principal, ""));
    }

    private String roleWithTrust(String trustPolicy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", uniqueName("rule-role"),
                trustPolicy, EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "events:*", "*")));
    }

    private void changeTrust(String role, String principal) {
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL, endpoint)) {
            iam.updateAssumeRolePolicy(r -> r.roleName(role.substring(role.lastIndexOf('/') + 1))
                    .policyDocument(trust(principal, "")));
        }
    }

    private static String trust(String principal, String condition) {
        return EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":"sts:AssumeRole"%s}"""
                .formatted(principal, condition));
    }

    private CloudFormationClient cloudFormation() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }

    private void assertReason(String role, String stack) {
        String reason = CfnStackWaits.failedResourceReason(stack, EnforcementFixtures.auth(ACCOUNT, "cloudformation"));
        assertTrue(reason.contains(refusal(role)), reason);
    }

    private static void assertRefused(String role, Executable call) {
        AwsServiceException error = assertAwsError("ValidationException", 400, call);
        assertEquals(refusal(role), error.awsErrorDetails().errorMessage());
    }

    private static String refusal(String role) {
        return "Provided role '" + role + "' cannot be assumed by principal 'events.amazonaws.com'.";
    }
}
