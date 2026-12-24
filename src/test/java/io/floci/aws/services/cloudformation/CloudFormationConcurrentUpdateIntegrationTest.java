package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same resources added to a stack by an update, which creates them at the same time as well. */
@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
class CloudFormationConcurrentUpdateIntegrationTest extends CloudFormationConcurrentResources {

    private static final String TOPIC = "'Topic':{'Type':'AWS::SNS::Topic','Properties':{'DisplayName':'%s'}}";

    @Override
    void create(String parents, String... children) {
        stack.create(template(TOPIC.formatted("before")));
        stack.update(template(TOPIC.formatted("before"), parents, String.join(",", children)), "UPDATE_COMPLETE");
    }

    // Catches: a resource that waits for the one before it, although neither needs the other.
    @Test
    void newResourcesOfAnUpdateAreCreatedAtTheSameTime() {
        stack.create(template(TOPIC.formatted("before")));
        update(TOPIC.formatted("before"), waiting("First"), waiting("Second"));

        signal("Second");
        await().atMost(Duration.ofSeconds(20)).until(() -> "CREATE_COMPLETE".equals(statuses().get("Second")));
        assertEquals("CREATE_IN_PROGRESS", statuses().get("First"));
        signal("First");
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_COMPLETE");
    }

    @Test
    void aFailureEndsWhatIsBeingCreatedAndTheUpdateRollsBack() {
        stack.create(template(TOPIC.formatted("before")));
        update(TOPIC.formatted("after"), waiting("Slow"),
                "'Broken':{'Type':'AWS::Fake::Missing','DependsOn':'Topic'}");

        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("Topic", "CREATE_COMPLETE"), statuses());
        assertEquals("before", stack.client(SnsClient.builder()).getTopicAttributes(request -> request.topicArn(
                resource("Topic").physicalResourceId())).attributes().get("DisplayName"));
        StackEvent slow = cloudFormation().describeStackEvents(request -> request.stackName(stack.name())).stackEvents()
                .stream().filter(event -> "Slow".equals(event.logicalResourceId())
                        && "CREATE_FAILED".equals(event.resourceStatusAsString())).findFirst().orElseThrow();
        assertEquals("Resource creation cancelled", slow.resourceStatusReason());
    }

    /** A replaced resource reaches the ones the stack holds, one after another, and the new ones beside them. */
    @Test
    void whatDependsOnAReplacedResourceSeesTheNewOne() {
        String parameters = IntStream.range(0, 12).mapToObj(this::parameter).collect(Collectors.joining(","));
        String more = IntStream.range(12, 36).mapToObj(this::parameter).collect(Collectors.joining(","));
        stack.create(template(named("first"), parameters));
        stack.update(template(named("second"), parameters, more), "UPDATE_COMPLETE");

        String topic = resource("Topic").physicalResourceId();
        assertTrue(topic.endsWith("second"), topic);
        SsmClient ssm = stack.client(SsmClient.builder());
        for (int number = 0; number < 36; number++) {
            String name = resource("Parameter" + number).physicalResourceId();
            assertEquals(topic, ssm.getParameter(request -> request.name(name)).parameter().value());
        }
    }

    /** Each of these changes fails, so a second one that was begun shows as a second failure. */
    @Test
    void noOtherHeldResourceIsChangedAfterOneFailed() {
        stack.create(template(limited("before", "before")));
        stack.update(template(limited("after", "before")), "UPDATE_ROLLBACK_COMPLETE");

        List<String> changed = cloudFormation().describeStackEvents(request -> request.stackName(stack.name()))
                .stackEvents().stream().filter(event -> "AWS::SSM::Parameter".equals(event.resourceType())
                        && event.resourceStatusAsString().startsWith("UPDATE_"))
                .map(StackEvent::logicalResourceId).distinct().toList();
        assertEquals(1, changed.size(), changed.toString());
    }

    private static String limited(String value, String allowed) {
        return IntStream.range(0, 24).mapToObj(number -> "'Limited" + number + "':{'Type':'AWS::SSM::Parameter',"
                + "'Properties':{'Type':'String','Value':'" + value + "','AllowedPattern':'" + allowed + "'}}")
                .collect(Collectors.joining(","));
    }

    private String named(String name) {
        return "'Topic':{'Type':'AWS::SNS::Topic','Properties':{'TopicName':'%s-%s'}}".formatted(stack.name(), name);
    }

    private String parameter(int number) {
        return "'Parameter" + number + "':{'Type':'AWS::SSM::Parameter','Properties':{'Type':'String',"
                + "'Value':{'Ref':'Topic'}}}";
    }

    /** A resource that is created once a signal for it arrives, which it waits for up to a minute. */
    private static String waiting(String name) {
        return "'" + name + "':{'Type':'AWS::CloudFormation::WaitCondition',"
                + "'CreationPolicy':{'ResourceSignal':{'Timeout':'PT1M'}}}";
    }

    /** Signals once the resource has begun; before, CloudFormation refuses it. */
    private void signal(String name) {
        await().atMost(Duration.ofSeconds(20)).ignoreExceptionsInstanceOf(CloudFormationException.class).until(() -> {
            cloudFormation().signalResource(request -> request.stackName(stack.name()).logicalResourceId(name)
                    .uniqueId("test").status("SUCCESS"));
            return true;
        });
    }

    private void update(String... resources) {
        cloudFormation().updateStack(request -> request.stackName(stack.name()).templateBody(template(resources)));
    }

    private Map<String, String> statuses() {
        return cloudFormation().describeStackResources(request -> request.stackName(stack.name())).stackResources()
                .stream().collect(Collectors.toMap(StackResource::logicalResourceId,
                        StackResource::resourceStatusAsString));
    }

    private StackResource resource(String name) {
        return cloudFormation().describeStackResources(request -> request.stackName(stack.name())
                .logicalResourceId(name)).stackResources().getFirst();
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }
}
