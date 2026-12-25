package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DataProtectionPolicies;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.AccountPolicy;
import software.amazon.awssdk.services.cloudwatchlogs.model.Destination;
import software.amazon.awssdk.services.cloudwatchlogs.model.PolicyType;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Destinations for the logs of other accounts and account policies in a stack, with the rights both need. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLogsPoliciesIntegrationTest extends CloudFormationEnforcementFixture {

    private final String name = "logs-" + suffix;
    private CloudWatchLogsClient logs;

    @BeforeEach
    void client() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        logs.close();
    }

    @Test
    void aDestinationLetsInTheAccountsItsPolicyNames() {
        String role = role();
        deploy("CreateStack", root, destination(role, "", ""), "CREATE_COMPLETE");
        Destination made = destination();
        assertEquals(role, made.roleArn());
        assertNull(made.accessPolicy());
        assertEquals(name, output("Ref"));
        assertEquals(made.arn(), output("Arn"));

        deploy("UpdateStack", root, destination(role, policy("111122223333"),
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(destination().accessPolicy());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:PassRole", "logs:PutDestination")),
                destination(role, policy("111122223333"), ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString("is not authorized to perform: logs:PutDestinationPolicy"));
        assertNull(destination().accessPolicy());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:PassRole", "logs:PutDestinationPolicy")),
                destination(role, policy("111122223333"), ""), "UPDATE_COMPLETE");
        assertThat(destination().accessPolicy(), containsString("111122223333"));

        deploy("UpdateStack", root, destination(role, policy("444455556666"),
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(destination().accessPolicy(), containsString("111122223333"));

        deleteStack(root);
        assertEquals(List.of(), logs.describeDestinations(r -> r.destinationNamePrefix(name)).destinations());
    }

    @Test
    void anAccountPolicyOfATypeWithRoomForOneIsReplaced() {
        deploy("CreateStack", root, accountPolicy("a", "one", ""), "CREATE_COMPLETE");
        AccountPolicy made = accountPolicies().getFirst();
        assertEquals(name + "a", made.policyName());
        assertEquals(account + "|DATA_PROTECTION_POLICY|" + name + "a", output("Ref"));
        assertEquals(account, output("Account"));

        deploy("UpdateStack", root, accountPolicy("b", "two", CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(made), accountPolicies().stream()
                .map(policy -> policy.toBuilder().lastUpdatedTime(made.lastUpdatedTime()).build()).toList());

        deploy("UpdateStack", root, accountPolicy("a", "two", ""), "UPDATE_COMPLETE");
        assertThat(accountPolicies().getFirst().policyDocument(), containsString("two"));
        String[] puts = {"logs:PutAccountPolicy", "logs:PutDataProtectionPolicy"};
        deploy("UpdateStack", caller(STACKS_ONLY, allow(puts)), accountPolicy("b", "two", ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString("is not authorized to perform: logs:DeleteAccountPolicy"));
        assertEquals(List.of(name + "a"), accountPolicies().stream().map(AccountPolicy::policyName).toList());
        deploy("UpdateStack", caller(STACKS_ONLY, allow(puts), allow("logs:DeleteAccountPolicy")),
                accountPolicy("b", "two", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(name + "b"), accountPolicies().stream().map(AccountPolicy::policyName).toList());

        deleteStack(root);
        assertEquals(List.of(), accountPolicies());
    }

    @Test
    void theRoleInASubscriptionFilterPolicyHasToBePassed() {
        String role = role();
        String policy = """
                {"Resources": {"It": {"Type": "AWS::Logs::AccountPolicy", "Properties": {"PolicyName": "%s",
                  "PolicyType": "SUBSCRIPTION_FILTER_POLICY", "PolicyDocument": {"Fn::Sub":
                  "{\\"RoleArn\\":\\"%s\\",\\"FilterPattern\\":\\"\\",\\"DestinationArn\\":\\"%s\\"}"}}}}}"""
                .formatted(name, role, "arn:aws:kinesis:us-east-1:" + account + ":stream/" + name);

        assertCreateRefused(caller(STACKS_ONLY, allow("logs:PutAccountPolicy")), policy, "iam:PassRole", role);

        assertEquals(List.of(), logs.describeAccountPolicies(r -> r.policyType(PolicyType.SUBSCRIPTION_FILTER_POLICY))
                .accountPolicies());
    }

    private String role() {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name,
                TRUST_EC2.replace("ec2.", "logs."), policyOf(statement("Allow", "kinesis:PutRecord", "*")));
    }

    private Destination destination() {
        return logs.describeDestinations(r -> r.destinationNamePrefix(name)).destinations().getFirst();
    }

    private List<AccountPolicy> accountPolicies() {
        return logs.describeAccountPolicies(r -> r.policyType(PolicyType.DATA_PROTECTION_POLICY)).accountPolicies();
    }

    private String output(String key) {
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), key);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private String destination(String role, String policy, String more) {
        return """
                {"Resources": {"Stream": {"Type": "AWS::Kinesis::Stream", "Properties": {"ShardCount": 1}},
                  "It": {"Type": "AWS::Logs::Destination", "Properties": {"DestinationName": "%s", %s
                    "RoleArn": "%s", "TargetArn": {"Fn::GetAtt": ["Stream", "Arn"]}}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "It"}}, "Arn": {"Value": {"Fn::GetAtt": ["It", "Arn"]}}}}"""
                .formatted(name, policy, role, more);
    }

    private String policy(String sender) {
        String policy = policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + sender
                + "\"},\"Action\":\"logs:PutSubscriptionFilter\",\"Resource\":\"*\"}");
        return "\"DestinationPolicy\": \"" + policy.replace("\"", "\\\"") + "\",";
    }

    private String accountPolicy(String end, String description, String more) {
        String policy = DataProtectionPolicies.masking("EmailAddress")
                .replace("\"Description\":\"\"", "\"Description\":\"" + description + "\"");
        return """
                {"Resources": {"It": {"Type": "AWS::Logs::AccountPolicy", "Properties": {"PolicyName": "%s",
                    "PolicyType": "DATA_PROTECTION_POLICY",
                    "PolicyDocument": "%s"}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "It"}},
                  "Account": {"Value": {"Fn::GetAtt": ["It", "AccountId"]}}}}"""
                .formatted(name + end, policy.replace("\"", "\\\""), more);
    }
}
