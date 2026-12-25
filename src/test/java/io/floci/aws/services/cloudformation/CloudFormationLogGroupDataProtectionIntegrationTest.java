package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DataProtectionPolicies;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroup;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The {@code DataProtectionPolicy} of an {@code AWS::Logs::LogGroup}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLogGroupDataProtectionIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PUT = "logs:PutDataProtectionPolicy";
    private static final String EMAIL = DataProtectionPolicies.masking("EmailAddress");
    private static final String ADDRESS = DataProtectionPolicies.masking("IpAddress");

    private CloudWatchLogsClient logs;
    private String name;

    @BeforeEach
    void createClient() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1, baseUri);
        name = "protected-" + suffix;
    }

    @AfterEach
    void closeClient() {
        logs.close();
    }

    @Test
    void theGroupHasThePolicyOfTheTemplate() {
        deploy("CreateStack", root, group(EMAIL, 1), "CREATE_COMPLETE");
        assertThat(policy(), containsString("EmailAddress"));

        deploy("UpdateStack", root, group(ADDRESS, 1), "UPDATE_COMPLETE");
        assertThat(policy(), containsString("IpAddress"));

        // One put outside the stack stays while the template leaves the policy alone, and so does one it drops.
        logs.putDataProtectionPolicy(request -> request.logGroupIdentifier(name).policyDocument(EMAIL));
        deploy("UpdateStack", root, group(ADDRESS, 3), "UPDATE_COMPLETE");
        assertEquals(EMAIL, policy());
        deploy("UpdateStack", root, group(null, 5), "UPDATE_COMPLETE");
        assertEquals(EMAIL, policy());
        deleteStack(root);
    }

    @Test
    void anUpdateThatFailsPutsThePolicyBack() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("logs:*"));
        deploy("CreateStack", root, group(null, 1), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, failingAfter("Resource", group(EMAIL, 1)), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(policy());

        deploy("UpdateStack", root, group(EMAIL, 1), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, failingAfter("Resource", group(ADDRESS, 1)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(policy(), containsString("EmailAddress"));
        deleteStack(root);
    }

    @Test
    void aPolicyThatIsNoneMakesAndChangesNothing() {
        deploy("CreateStack", root, group("{\"Name\":\"none\"}", 1), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Policy can only have two statements"));
        assertEquals(List.of(), groups());
        deleteStack(root);

        deploy("CreateStack", root, group(EMAIL, 1), "CREATE_COMPLETE");
        deploy("UpdateStack", root, group("{\"Name\":\"none\"}", 3), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, groups().getFirst().retentionInDays());
        assertThat(policy(), containsString("EmailAddress"));
        deleteStack(root);
    }

    @Test
    void theCallerNeedsToBeAllowedToPutIt() {
        String[] create = {"logs:CreateLogGroup", "logs:PutRetentionPolicy", "logs:DeleteLogGroup"};
        assertCreateRefused(caller(STACKS_ONLY, allow(create)), group(EMAIL, 1), PUT, name);
        assertEquals(List.of(), groups());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create), allow(PUT)), group(EMAIL, 1), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("logs:PutRetentionPolicy")), group(ADDRESS, 1),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + PUT));
        assertThat(policy(), containsString("EmailAddress"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(PUT)), group(ADDRESS, 1), "UPDATE_COMPLETE");
        assertThat(policy(), containsString("IpAddress"));
        deleteStack(root);
    }

    private String policy() {
        return logs.getDataProtectionPolicy(request -> request.logGroupIdentifier(name)).policyDocument();
    }

    private List<LogGroup> groups() {
        return logs.describeLogGroups(request -> request.logGroupNamePrefix(name)).logGroups();
    }

    private String group(String policy, int retention) {
        return resource("AWS::Logs::LogGroup", "\"LogGroupName\":\"" + name + "\",\"RetentionInDays\":" + retention
                + (policy == null ? "" : ",\"DataProtectionPolicy\":" + policy));
    }
}
