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
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * An {@code AWS::Events::EventBusPolicy} puts a statement on an event bus, and takes it off again, only as far as the
 * caller of the stack operation may do so through EventBridge.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEventBusPolicyAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PUT = "events:PutPermission";
    private static final String REMOVE = "events:RemovePermission";
    private static final String FIRST = "111122223333";
    private static final String SECOND = "444455556666";

    private EventBridgeClient events;
    private String bus;

    @BeforeEach
    void bus() {
        events = AwsTestClients.create(EventBridgeClient.builder(), account, Region.US_EAST_1, baseUri);
        bus = "bus-" + suffix;
        events.createEventBus(request -> request.name(bus));
        cleanup.register(() -> events.deleteEventBus(request -> request.name(bus)));
    }

    @AfterEach
    void closeClient() {
        events.close();
    }

    @Test
    void theDocumentedPermissionsPutChangeAndRemoveTheStatement() {
        Map<String, String> caller = caller(STACKS_ONLY, allow(PUT, REMOVE));

        deploy("CreateStack", caller, template(FIRST), "CREATE_COMPLETE");
        assertThat(policy(), containsString(FIRST));
        deploy("UpdateStack", caller, template(SECOND), "UPDATE_COMPLETE");
        assertThat(policy(), containsString(SECOND));
        assertThat(policy(), not(containsString(FIRST)));

        deleteStack(caller);
        assertThat(policy(), not(containsString(SECOND)));
    }

    @Test
    void aCallerWithoutTheRightPutsNoStatement() {
        assertCreateRefused(caller(STACKS_ONLY), template(FIRST), PUT, "*");

        assertThat(policy(), not(containsString(FIRST)));
    }

    @Test
    void aRefusedChangeKeepsTheEarlierStatement() {
        deploy("CreateStack", root, template(FIRST), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY), template(SECOND), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(PUT));
        assertThat(policy(), containsString(FIRST));
        assertThat(policy(), not(containsString(SECOND)));
    }

    @Test
    void aDeleteIsRefusedWithoutTheRightToRemoveTheStatement() {
        Map<String, String> caller = caller(STACKS_ONLY, allow(PUT));
        deploy("CreateStack", caller, template(FIRST), "CREATE_COMPLETE");

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));

        assertThat(stackEvents(), containsString("is not authorized to perform: " + REMOVE));
        assertThat(policy(), containsString(FIRST));
    }

    @Test
    void aChangedStatementIdTakesTheOldStatementOffTheBusOnceTheUpdateCommits() {
        Map<String, String> caller = caller(STACKS_ONLY, allow(PUT, REMOVE));
        deploy("CreateStack", caller, template(FIRST), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(FIRST, "Renamed"), "UPDATE_COMPLETE");

        assertThat(policy(), containsString("Renamed"));
        assertThat(policy(), not(containsString("Partner")));
    }

    @Test
    void aChangedStatementIdWithoutTheRightToRemoveTheOldStatementIsRefusedAndKeepsIt() {
        deploy("CreateStack", root, template(FIRST), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow(PUT)), template(FIRST, "Renamed"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(REMOVE));
        assertThat(policy(), containsString("Partner"));
        assertThat(policy(), not(containsString("Renamed")));
    }

    @Test
    void aBusChangesItsOwnPolicyOnlyForACallerWhoMayPutAndRemoveIt() {
        String own = "own-" + suffix;
        String given = "\"Name\":\"" + own + "\"";
        String policy = given + """
                ,"Policy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "events:PutEvents",
                    "Principal": {"AWS": "%s"}, "Resource": "*"}]}""".formatted(FIRST);
        deploy("CreateStack", root, resource("AWS::Events::EventBus", policy), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("events:UpdateEventBus")),
                resource("AWS::Events::EventBus", policy.replace(FIRST, SECOND)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(PUT));
        assertThat(policy(own), containsString(FIRST));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("events:UpdateEventBus")),
                resource("AWS::Events::EventBus", given), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(policy(own), containsString(FIRST));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(PUT)),
                resource("AWS::Events::EventBus", policy.replace(FIRST, SECOND)), "UPDATE_COMPLETE");
        assertThat(policy(own), containsString(SECOND));
    }

    /** The policy of the bus, empty when it has none. */
    private String policy() {
        return policy(bus);
    }

    private String policy(String name) {
        String policy = events.describeEventBus(request -> request.name(name)).policy();
        return policy == null ? "" : policy;
    }

    private String template(String principal) {
        return template(principal, "Partner");
    }

    private String template(String principal, String statementId) {
        return resource("AWS::Events::EventBusPolicy", "\"EventBusName\":\"" + bus + "\",\"StatementId\":\""
                + statementId + "\",\"Action\":\"events:PutEvents\",\"Principal\":\"" + principal + "\"");
    }
}
