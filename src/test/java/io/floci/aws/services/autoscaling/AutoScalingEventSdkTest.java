package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.regions.Region;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.autoscaling.AutoScalingEventSdkFixture.LAUNCH;
import static io.floci.aws.services.autoscaling.AutoScalingEventSdkFixture.NAME;
import static io.floci.aws.services.autoscaling.AutoScalingEventSdkFixture.TERMINATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Real SDK and queue traffic with the standard EC2 mock profile; native teardown has its own class. */
@QuarkusTest
@Timeout(420)
class AutoScalingEventSdkTest {
    private static final String IMAGE = "ami-12345678";

    @Inject
    AutoScalingReconciler reconciler;

    @Test
    void desiredCapacityPublishesOneSuccessPerInstanceAndNoUnchangedStateEvents() {
        // Left to the background reconciler, so its scheduled sweep keeps a test of its own.
        try (AutoScalingEventSdkFixture owned = new AutoScalingEventSdkFixture(TestAccounts.randomId(),
                Region.US_EAST_1)) {
            owned.create(IMAGE);
            owned.desired(2);
            Set<String> launched = new HashSet<>(owned.ready(2));
            owned.receive(LAUNCH, launched);
            launched.forEach(id -> assertEquals("running", owned.state(id)));
            owned.desired(2);
            owned.quiet();

            owned.desired(0);
            owned.ready(0);
            owned.receive(TERMINATE, launched);
            launched.forEach(id -> assertEquals("terminated", owned.state(id)));
            owned.quiet();
        }
    }

    @Test
    void explicitTerminationPublishesTerminationAndReplacementLaunch() {
        try (AutoScalingEventSdkFixture owned = created()) {
            String original = owned.launchOne();
            owned.scaling.terminateInstanceInAutoScalingGroup(b -> b.instanceId(original)
                    .shouldDecrementDesiredCapacity(false));
            owned.receiveReplacement(original);
        }
    }

    @Test
    void instanceRefreshPublishesNativeReplacementEvents() {
        try (AutoScalingEventSdkFixture owned = created()) {
            String original = owned.launchOne();
            assertFalse(owned.scaling.startInstanceRefresh(b -> b.autoScalingGroupName(NAME)
                    .preferences(p -> p.minHealthyPercentage(0).instanceWarmup(0).skipMatching(false)))
                    .instanceRefreshId().isBlank());
            owned.receiveReplacement(original);
        }
    }

    @Test
    void groupDeletionRetainsEventGroupIdentity() {
        try (AutoScalingEventSdkFixture owned = created()) {
            String instance = owned.launchOne();
            owned.deleteGroup();
            owned.receive(TERMINATE, Set.of(instance));
            assertEquals("terminated", owned.state(instance));
        }
    }

    @Test
    void standbyReturnAndRejectedCapacityDoNotPublishLaunchSuccess() {
        try (AutoScalingEventSdkFixture owned = created()) {
            String instance = owned.launchOne();
            AwsSdkErrors.assertAwsError("ValidationError", 400, () -> owned.desired(3));
            owned.scaling.enterStandby(b -> b.autoScalingGroupName(NAME).instanceIds(instance)
                    .shouldDecrementDesiredCapacity(true));
            owned.until(() -> "Standby".equals(owned.group().instances().getFirst().lifecycleStateAsString()));
            owned.scaling.exitStandby(b -> b.autoScalingGroupName(NAME).instanceIds(instance));
            assertEquals(List.of(instance), owned.ready(1));
            owned.quiet();
        }
    }

    @Test
    void disabledRuleDoesNotReceiveLaunchButEnabledRuleReceivesTermination() {
        try (AutoScalingEventSdkFixture owned = created()) {
            owned.events.disableRule(b -> b.name(NAME));
            owned.desired(1);
            String instance = owned.ready(1).getFirst();
            owned.quiet();
            owned.events.enableRule(b -> b.name(NAME));
            owned.desired(0);
            owned.ready(0);
            owned.receive(TERMINATE, Set.of(instance));
        }
    }

    @Test
    void defaultBusRuleFiltersTheDocumentedDetailEnvelope() {
        try (AutoScalingEventSdkFixture owned = created()) {
            owned.rule("\"" + TERMINATE + "\"");
            owned.desired(1);
            String instance = owned.ready(1).getFirst();
            owned.quiet();
            owned.desired(0);
            owned.ready(0);
            owned.receive(TERMINATE, Set.of(instance));
        }
    }

    @Test
    void equalGroupNamesRemainIsolatedByAccountAndRegion() {
        String account = TestAccounts.randomId();
        try (AutoScalingEventSdkFixture east = created(account, Region.US_EAST_1);
             AutoScalingEventSdkFixture other = created();
             AutoScalingEventSdkFixture west = created(account, Region.US_WEST_2)) {
            List<AutoScalingEventSdkFixture> scopes = List.of(east, other, west);
            scopes.forEach(scope -> scope.desired(1));
            for (AutoScalingEventSdkFixture scope : scopes) {
                scope.receive(LAUNCH, Set.copyOf(scope.ready(1)));
                scope.quiet();
            }
            scopes.forEach(scope -> scope.desired(0));
            for (AutoScalingEventSdkFixture scope : scopes) {
                scope.ready(0);
                scope.receive(TERMINATE, Set.copyOf(scope.instances));
                scope.quiet();
            }
        }
    }

    private AutoScalingEventSdkFixture created() {
        return created(TestAccounts.randomId(), Region.US_EAST_1);
    }

    /** A new group, whose waits run the reconciler instead of waiting up to ten seconds for its sweep. */
    private AutoScalingEventSdkFixture created(String account, Region region) {
        AutoScalingEventSdkFixture fixture = new AutoScalingEventSdkFixture(account, region);
        fixture.beforeCheck = reconciler::reconcileAll;
        fixture.create(IMAGE);
        return fixture;
    }
}
