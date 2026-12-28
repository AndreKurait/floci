package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code BearerTokenAuthenticationEnabled} of an {@code AWS::Logs::LogGroup}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLogGroupBearerTokensIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PUT = "logs:PutBearerTokenAuthentication";

    private CloudWatchLogsClient logs;
    private String name;

    @BeforeEach
    void createClient() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1, baseUri);
        name = "bearer-" + suffix;
    }

    @AfterEach
    void closeClient() {
        logs.close();
    }

    @Test
    void theGroupTakesBearerTokensAsItsTemplateSays() {
        deploy("CreateStack", root, group(true, 1), "CREATE_COMPLETE");
        assertTrue(takesBearerTokens());
        deploy("UpdateStack", root, group(false, 1), "UPDATE_COMPLETE");
        assertFalse(takesBearerTokens());
        deploy("UpdateStack", root, group(true, 1), "UPDATE_COMPLETE");
        assertTrue(takesBearerTokens());

        // What was set outside the stack stays while the template leaves the property alone.
        logs.putBearerTokenAuthentication(request -> request.logGroupIdentifier(name)
                .bearerTokenAuthenticationEnabled(false));
        deploy("UpdateStack", root, group(true, 3), "UPDATE_COMPLETE");
        assertFalse(takesBearerTokens());
        logs.putBearerTokenAuthentication(request -> request.logGroupIdentifier(name)
                .bearerTokenAuthenticationEnabled(true));
        deploy("UpdateStack", root, group(null, 3), "UPDATE_COMPLETE");
        assertFalse(takesBearerTokens());
        deleteStack(root);
    }

    @Test
    void anUpdateThatFailsPutsItBack() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("logs:*"));
        deploy("CreateStack", root, group(null, 1), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, failingAfter("Resource", group(true, 1)), "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(takesBearerTokens());

        deploy("UpdateStack", root, group(true, 1), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, failingAfter("Resource", group(null, 1)), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(takesBearerTokens());
        deleteStack(root);
    }

    @Test
    void theCallerNeedsToBeAllowedToPutIt() {
        String[] create = {"logs:CreateLogGroup", "logs:PutRetentionPolicy", "logs:DeleteLogGroup"};
        assertCreateRefused(caller(STACKS_ONLY, allow(create)), group(true, 1), PUT, name);
        assertEquals(List.of(), groups());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create), allow(PUT)), group(true, 1), "CREATE_COMPLETE");

        Map<String, String> without = caller(STACKS_ONLY, allow("logs:PutRetentionPolicy"));
        for (Boolean changed : new Boolean[] {false, null}) {
            deploy("UpdateStack", without, group(changed, 1), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + PUT));
            assertTrue(takesBearerTokens());
        }
        deploy("UpdateStack", without, group(true, 3), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(PUT)), group(null, 3), "UPDATE_COMPLETE");
        assertFalse(takesBearerTokens());
        deleteStack(root);
    }

    private boolean takesBearerTokens() {
        return groups().getFirst().bearerTokenAuthenticationEnabled();
    }

    private List<LogGroup> groups() {
        return logs.describeLogGroups(request -> request.logGroupNamePrefix(name)).logGroups();
    }

    private String group(Boolean bearerTokens, int retention) {
        return resource("AWS::Logs::LogGroup", "\"LogGroupName\":\"" + name + "\",\"RetentionInDays\":" + retention
                + (bearerTokens == null ? "" : ",\"BearerTokenAuthenticationEnabled\":" + bearerTokens));
    }
}
