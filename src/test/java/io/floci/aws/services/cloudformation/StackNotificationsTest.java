package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which events of a stack are published to its topics, and the text of one. */
class StackNotificationsTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "told";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:first";
    private static final String OTHER = "arn:aws:sns:eu-west-1:000000000000:second";
    private static final String TEMPLATE = "Resources: {Made: {Type: AWS::Test::Resource, Properties: {Value: %s}}}";

    private record Published(String topic, String region, String subject, String message) {
        String line(String key) {
            return message.lines().filter(line -> line.startsWith(key + "='")).findFirst()
                    .map(line -> line.substring(key.length() + 2, line.length() - 1)).orElse(null);
        }

        String told() {
            return line("LogicalResourceId") + " " + line("ResourceStatus");
        }
    }

    private final List<Published> published = new CopyOnWriteArrayList<>();
    private final SnsService sns = mock(SnsService.class);
    private final CfnResourceAccess access = mock(CfnResourceAccess.class);
    private final StackNotifications notifications =
            new StackNotifications(sns, access, mock(SnsKeyAuthorizer.class));
    private final CloudFormationService service =
            CloudFormationServiceFixture.create(mock(S3Service.class), notifications, new TestProvisioner());

    @BeforeEach
    void publish() {
        when(sns.publish(anyString(), isNull(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            published.add(new Published(call.getArgument(0), call.getArgument(4), call.getArgument(3),
                    call.getArgument(2)));
            return "id";
        });
    }

    @AfterEach
    void stop() {
        service.stop();
        notifications.stop();
    }

    @Test
    void everyEventOfAStackIsPublishedToEachOfItsTopics() throws Exception {
        run("CreateStack", "one", "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC,
                "NotificationARNs.member.2", OTHER, "ClientRequestToken", "create-it"));

        List<StackEvent> events = CloudFormationServiceFixture.stack(service, STACK).eventsSnapshot();
        awaitPublished(2 * events.size());
        for (String topic : List.of(TOPIC, OTHER)) {
            assertEquals(events.stream().map(StackEvent::getEventId).toList(), published.stream()
                    .filter(sent -> topic.equals(sent.topic())).map(sent -> sent.line("EventId")).toList());
        }
        assertEquals(Set.of("us-east-1", "eu-west-1"), Set.copyOf(published.stream().map(Published::region).toList()));

        StackEvent begun = events.getFirst();
        assertEquals("AWS CloudFormation Notification", published.getFirst().subject());
        assertEquals("""
                StackId='%1$s'
                Timestamp='%2$s'
                EventId='%3$s'
                LogicalResourceId='told'
                Namespace='000000000000'
                PhysicalResourceId='%1$s'
                PrincipalId='000000000000'
                ResourceProperties='null'
                ResourceStatus='CREATE_IN_PROGRESS'
                ResourceStatusReason='User Initiated'
                DetailedStatus=''
                ResourceType='AWS::CloudFormation::Stack'
                StackName='told'
                ClientRequestToken='create-it'
                """.formatted(begun.getStackId(), begun.getTimestamp().truncatedTo(ChronoUnit.MILLIS),
                begun.getEventId()), published.getFirst().message());
        assertEquals(List.of("StackId", "Timestamp", "EventId", "LogicalResourceId", "Namespace",
                "ResourceProperties", "ResourceStatus", "ResourceStatusReason", "DetailedStatus", "ResourceType",
                "StackName", "ClientRequestToken"), keys(sent("Made CREATE_IN_PROGRESS")));
        assertEquals("made-one", sent("Made CREATE_COMPLETE").line("PhysicalResourceId"));
    }

    @Test
    void anUpdateThatDropsTheTopicPublishesAllButItsLastEvent() throws Exception {
        run("CreateStack", "one", "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC));
        assertEquals(List.of("told CREATE_IN_PROGRESS", "Made CREATE_IN_PROGRESS", "Made CREATE_COMPLETE",
                "told CREATE_COMPLETE"), told());

        run("UpdateStack", "two", "UPDATE_COMPLETE", Map.of("NotificationARNs", ""));
        assertEquals(List.of("told UPDATE_IN_PROGRESS", "Made UPDATE_IN_PROGRESS", "Made UPDATE_COMPLETE"), told());

        run("UpdateStack", "three", "UPDATE_COMPLETE", Map.of());
        assertEquals(List.of(), told());

        run("UpdateStack", "four", "UPDATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC));
        assertEquals(List.of("told UPDATE_IN_PROGRESS", "Made UPDATE_IN_PROGRESS", "Made UPDATE_COMPLETE",
                "told UPDATE_COMPLETE"), told());

        Stack stack = CloudFormationServiceFixture.stack(service, STACK);
        service.deleteStack(STACK, REGION, "000000000000").get();
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertEquals(List.of("told DELETE_IN_PROGRESS", "Made DELETE_IN_PROGRESS", "Made DELETE_COMPLETE",
                "told DELETE_COMPLETE"), told());
    }

    @Test
    void aTopicOfAnUpdateThatIsRolledBackHearsOfThatUpdateAlone() throws Exception {
        run("CreateStack", "one", "CREATE_COMPLETE", Map.of());
        assertEquals(List.of(), told());

        run("UpdateStack", "refused", "UPDATE_ROLLBACK_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC));
        List<String> rolledBack = told();
        assertEquals("told UPDATE_IN_PROGRESS", rolledBack.getFirst());
        assertEquals("told UPDATE_ROLLBACK_COMPLETE", rolledBack.getLast());

        run("UpdateStack", "two", "UPDATE_COMPLETE", Map.of());
        assertEquals(List.of(), told());
    }

    @Test
    void theStackAChangeSetMakesIsPublishedFromItsReviewOn() throws Exception {
        Map<String, String> request = Map.of("StackName", STACK, "ChangeSetType", "CREATE", "TemplateBody",
                TEMPLATE.formatted("one"), "NotificationARNs.member.1", TOPIC);
        query("CreateChangeSet", with(request, "ChangeSetName", "first"));
        assertEquals(List.of("told REVIEW_IN_PROGRESS"), told());

        query("CreateChangeSet", with(request, "ChangeSetName", "second"));
        assertEquals(List.of(), told());

        service.executeChangeSetForRequest(STACK, "second", REGION).get();
        assertEquals("told CREATE_IN_PROGRESS", told().getFirst());
    }

    @Test
    void anEventThatMayNotBePublishedStopsNeitherTheOperationNorTheOtherTopic() throws Exception {
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access)
                .require(eq("sns:Publish"), any(), eq("us-east-1"));

        run("CreateStack", "one", "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC,
                "NotificationARNs.member.2", OTHER));

        awaitPublished(CloudFormationServiceFixture.stack(service, STACK).eventsSnapshot().size());
        assertEquals(Set.of(OTHER), Set.copyOf(published.stream().map(Published::topic).toList()));
    }

    /** What was published since the last call: all that was given before one more event. */
    private List<String> told() {
        StackEvent last = new StackEvent();
        last.setLogicalResourceId("last");
        Stack stack = new Stack();
        stack.setRegion(REGION);
        notifications.send(List.of(OTHER), stack, last, false, "000000000000", null);
        await().atMost(Duration.ofSeconds(20))
                .until(() -> !published.isEmpty() && "last".equals(published.getLast().line("LogicalResourceId")));
        List<String> told = published.stream().map(Published::told).toList();
        published.clear();
        return told.subList(0, told.size() - 1);
    }

    private void awaitPublished(int count) {
        await().atMost(Duration.ofSeconds(20)).until(() -> published.size() == count);
    }

    private Published sent(String told) {
        return published.stream().filter(sent -> told.equals(sent.told())).findFirst().orElseThrow();
    }

    private static List<String> keys(Published sent) {
        return sent.message().lines().map(line -> line.substring(0, line.indexOf('='))).toList();
    }

    private void run(String action, String value, String status, Map<String, String> settings) throws Exception {
        Map<String, String> request = with(settings, "StackName", STACK);
        request.put("TemplateBody", TEMPLATE.formatted(value));
        query(action, request);
        Stack stack = CloudFormationServiceFixture.stack(service, STACK);
        await().atMost(Duration.ofSeconds(20)).until(() -> status.equals(stack.getStatus()));
    }

    private void query(String action, Map<String, String> request) {
        CloudFormationServiceFixture.query(service, action, request, REGION);
    }

    private static Map<String, String> with(Map<String, String> request, String name, String value) {
        Map<String, String> added = new HashMap<>(request);
        added.put(name, value);
        return added;
    }

    private static final class TestProvisioner implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String value = ctx.resolveOptional(properties, "Value");
            if ("refused".equals(value)) {
                throw new IllegalStateException("refused");
            }
            resource.setPhysicalId("made-" + value);
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
