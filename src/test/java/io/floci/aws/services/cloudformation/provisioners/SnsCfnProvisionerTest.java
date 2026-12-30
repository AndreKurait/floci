package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.CfnStackWaits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::SNS::Topic}, {@code AWS::SNS::Subscription} and {@code AWS::SNS::TopicPolicy}. */
class SnsCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:events";
    private static final String CALLER_ACCOUNT = "111111111111";
    private static final String REPLACEMENT_ARN = "arn:aws:sns:us-east-1:000000000000:events:replacement";
    private static final String SET_TOPIC_ATTRIBUTES = "sns:SetTopicAttributes";
    private static final String SUBSCRIBE = "sns:Subscribe";
    private static final String SET_SUBSCRIPTION_ATTRIBUTES = "sns:SetSubscriptionAttributes";
    private static final String UNSUBSCRIBE = "sns:Unsubscribe";
    private static final String QUEUE_ENTRY = "[{\"Protocol\":\"sqs\",\"Endpoint\":\"arn:queue\"}]";
    private static final String ARCHIVE_7 = "{\"MessageRetentionPeriod\":\"7\"}";
    private static final String ARCHIVE_30 = "{\"MessageRetentionPeriod\":\"30\"}";
    private static final String FIFO_TOPIC_WITH_ARCHIVE = """
            {"TopicName": "events.fifo", "ArchivePolicy": {"MessageRetentionPeriod": "%s"}%s}
            """;

    private SnsService sns;
    private CfnResourceAccess access;
    private SnsCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;
    private ProvisionContext ctx;
    /** Whether CreateTopic makes the topic; an update finds the one it has. */
    private boolean creating;

    @BeforeEach
    void setUp() {
        sns = mock(SnsService.class);
        access = mock(CfnResourceAccess.class);
        provisioner = new SnsCfnProvisioner(sns, access);
        engine = mock(CloudFormationTemplateEngine.class);
        // The two resolvers are stubbed with the semantics that distinguish them, so a body that
        // reaches for the wrong one is visible: resolve() is scalar (an object node flattens to
        // ""), resolveJsonAttribute() serializes the document.
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveJsonAttribute(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null ? null : MAPPER.writeValueAsString(node);
        });
        when(engine.resolveStringList(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> values.add(element.asString()));
            }
            return values;
        });
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(i -> i.getArgument(0));
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(sns.listTopics(REGION)).thenReturn(List.of());
        when(sns.createTopicWithStatus(anyString(), anyMap(), anyMap(), eq(REGION)))
                .thenAnswer(i -> new SnsService.TopicCreation(
                        sns.createTopic(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3)),
                        creating));
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION)).thenReturn(List.of());
        when(sns.subscribeWithStatus(anyString(), anyString(), anyString(), eq(REGION), anyMap()))
                .thenAnswer(i -> new SnsService.SubscriptionCreation(
                        sns.subscribe(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3),
                                i.getArgument(4)), true));
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(subscription("arn:prior"));
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private StackResource provision(String type, String json) {
        StackResource r = new StackResource();
        r.setLogicalId(type.endsWith("Topic") ? "Topic" : "Sub");
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        creating = true;
        try {
            provisioner.provision(r, props(json), ctx);
        } finally {
            creating = false;
        }
        return r;
    }

    private static Topic topic(String arn) {
        Topic t = new Topic();
        t.setTopicArn(arn);
        return t;
    }

    private static Subscription subscription(String arn) {
        Subscription s = new Subscription();
        s.setSubscriptionArn(arn);
        return s;
    }

    @Test
    void topicRefIsTheArnNotTheName() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);

        // Ref on an SNS topic returns the ARN, unlike most types where it is the name.
        assertEquals(TOPIC_ARN, r.getPhysicalId());
        // TopicArn is the attribute aws-sns-topic.json declares; Arn is kept for templates written
        // against earlier releases.
        assertEquals(Map.of("TopicArn", TOPIC_ARN, "Arn", TOPIC_ARN, "TopicName", "events",
                SnsCfnProvisioner.TAG_KEYS_ATTR, "[]"), r.getAttributes());
    }

    @Test
    void anUpdateWritesOnlyTheTagKeysTheStackOwns() {
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        Topic live = topic(TOPIC_ARN);
        live.setTags(Map.of("team", "core", "env", "dev", "owner", "ops"));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(live, false));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(TOPIC_ARN);
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                SnsCfnProvisioner.TAG_KEYS_ATTR, "[\"team\",\"env\"]")));

        provisioner.provision(r, props("""
                {"TopicName": "events", "Tags": [{"Key": "team", "Value": "platform"}]}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).untagResource(TOPIC_ARN, List.of("env"), REGION);
        verify(sns).tagResource(TOPIC_ARN, Map.of("team", "platform"), REGION);
        assertEquals("[\"team\"]", r.getAttributes().get(SnsCfnProvisioner.TAG_KEYS_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(sns).tagResource(TOPIC_ARN, Map.of("team", "core", "env", "dev"), REGION);
        assertEquals("[\"team\",\"env\"]", r.getAttributes().get(SnsCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void topicCreatesInlineSubscriptions() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.subscribe(eq(TOPIC_ARN), eq("lambda"), eq("arn:lambda"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "Subscription": [
                  {"Protocol": "lambda", "Endpoint": "arn:lambda"}
                ]}
                """);

        verify(sns).subscribe(TOPIC_ARN, "lambda", "arn:lambda", REGION, Map.of());
    }

    @Test
    void topicWithoutPropertiesStillCreates() {
        when(sns.createTopic(anyString(), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>());

        creating = true;
        provisioner.provision(r, null, ctx);

        assertEquals(TOPIC_ARN, r.getPhysicalId());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void topicUpdateRemovesOnlyItsDroppedInlineSubscription() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        Subscription old = subscription("arn:old");
        old.setProtocol("sqs");
        old.setEndpoint("arn:old-queue");
        Subscription manual = subscription("arn:manual");
        manual.setProtocol("sqs");
        manual.setEndpoint("arn:manual-queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION))
                .thenReturn(List.of(), List.of(old, manual));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:old-queue"), eq(REGION), anyMap()))
                .thenReturn(old);
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:new-queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:new"));

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:old-queue"}]}
                """);
        provisioner.provision(r, props("""
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:new-queue"}]}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).discardSubscription("arn:old", REGION);
        verify(sns, never()).discardSubscription("arn:manual", REGION);
        verify(sns).subscribe(TOPIC_ARN, "sqs", "arn:new-queue", REGION, Map.of());
    }

    @Test
    void topicUpdateRemovesInlineSubscriptionWhenPropertyIsDropped() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        Subscription old = subscription("arn:old");
        old.setProtocol("sqs");
        old.setEndpoint("arn:old-queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION))
                .thenReturn(List.of(), List.of(old));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:old-queue"), eq(REGION), anyMap()))
                .thenReturn(old);

        StackResource r = provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[{"Protocol":"sqs","Endpoint":"arn:old-queue"}]}
                """);
        provisioner.provision(r, props("""
                {"TopicName":"events"}
                """),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns).discardSubscription("arn:old", REGION);
    }

    @Test
    void failedInlineSubscriptionRemovesNewTopic() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), true));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:first"));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"sqs","Endpoint":"arn:queue"},
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns).deleteTopic(TOPIC_ARN, REGION);
    }

    @Test
    void topicCreationStatusAvoidsListThenCreateRace() {
        Topic createdByAnotherCaller = topic(TOPIC_ARN);
        createdByAnotherCaller.setName("events");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(createdByAnotherCaller);
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(createdByAnotherCaller, false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":[
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns, never()).deleteTopic(TOPIC_ARN, REGION);
        verify(sns, never()).listTopics(REGION);
    }

    // Catches: a create that goes on with the topic CreateTopic answered, which somebody else made.
    @Test
    void aTopicSomebodyElseMadeIsNotTakenOver() {
        doReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), false))
                .when(sns).createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION));

        AwsException refused = assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName":"events","DisplayName":"mine","Tags":[{"Key":"team","Value":"a"}],
                 "Subscription":[{"Protocol":"sqs","Endpoint":"arn:queue"}]}
                """));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Topic creation failed because the topic already exists", refused.getMessage());
        verifyTopicLeftAlone(TOPIC_ARN);
    }

    // Catches: an update that gives the topic a name somebody else's topic has and moves onto that topic.
    @Test
    void aRenameOntoATopicSomebodyElseMadeIsRefused() {
        String oldArn = "arn:aws:sns:us-east-1:000000000000:old";
        doReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), false))
                .when(sns).createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION));
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(oldArn);
        r.setAttributes(new HashMap<>(Map.of("TopicName", "old", "TopicArn", oldArn)));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"TopicName":"events","DisplayName":"mine"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", oldArn, e -> { },
                props("{\"TopicName\":\"old\"}"))));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(oldArn, r.getPhysicalId());
        verifyTopicLeftAlone(TOPIC_ARN);
        verify(sns, never()).deleteTopic(oldArn, REGION);
    }

    private void verifyTopicLeftAlone(String topicArn) {
        verify(sns, never()).setTopicAttributes(eq(topicArn), anyString(), any(), anyString());
        verify(sns, never()).tagResource(eq(topicArn), anyMap(), anyString());
        verify(sns, never()).subscribeWithStatus(eq(topicArn), anyString(), anyString(), anyString(), anyMap());
        verify(sns, never()).deleteTopic(topicArn, REGION);
    }

    @Test
    void inlineSubscriptionCreationStatusProtectsAnotherCaller() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.createTopicWithStatus(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(new SnsService.TopicCreation(topic(TOPIC_ARN), false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:other"));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:other"), false));
        when(sns.subscribe(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));
        when(sns.subscribeWithStatus(eq(TOPIC_ARN), eq("https"), eq("http://wrong"), eq(REGION), anyMap()))
                .thenThrow(new AwsException("InvalidParameter", "Endpoint scheme mismatch", 400));

        assertThrows(AwsException.class, () -> provisionUpdate("""
                {"TopicName":"events","Subscription":[
                  {"Protocol":"sqs","Endpoint":"arn:queue"},
                  {"Protocol":"https","Endpoint":"http://wrong"}]}
                """));

        verify(sns, never()).discardSubscription("arn:other", REGION);
        verify(sns, never()).deleteTopic(TOPIC_ARN, REGION);
    }

    @Test
    void topicResolvesConditionalSubscriptionList() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION)))
                .thenReturn(topic(TOPIC_ARN));
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:selected"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:selected-sub"));
        when(engine.resolveNodeOmittingNoValue(any())).thenReturn(props("""
                [{"Protocol":"sqs","Endpoint":"arn:selected"}]
                """));

        provision("AWS::SNS::Topic", """
                {"TopicName":"events","Subscription":{"Fn::If":["Include",
                  [{"Protocol":"sqs","Endpoint":"arn:selected"}],{"Ref":"AWS::NoValue"}]}}
                """);

        verify(sns).subscribe(TOPIC_ARN, "sqs", "arn:selected", REGION, Map.of());
    }

    @Test
    void anUnnamedTopicGetsAGeneratedStackScopedName() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", "{}");

        assertTrue(name.getValue().startsWith("my-stack-Topic-"), name.getValue());
    }

    /**
     * The topic's physical id is its ARN, so the prior name is read back from the TopicName
     * attribute. Without that an unnamed topic would be recreated under a new name on every update,
     * orphaning the old topic and every subscription attached to it.
     */
    @Test
    void anUnnamedTopicKeepsItsNameAcrossUpdates() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "my-stack-Topic-abc123def456")));
        r.setPhysicalId(TOPIC_ARN);
        provisioner.provision(r, props("{}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN));

        assertEquals("my-stack-Topic-abc123def456", name.getValue(),
                "the prior name must come from the attribute, not from the ARN physical id");
    }

    @Test
    void contentBasedDeduplicationIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "t", "ContentBasedDeduplication": "true"}
                """);
        assertEquals("true", attrs.getValue().get("ContentBasedDeduplication"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "t"}
                """);
        assertFalse(plain.getValue().containsKey("ContentBasedDeduplication"),
                "an absent flag must not be sent as an empty attribute");
    }

    @Test
    void fifoThroughputScopeIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events.fifo", "FifoTopic": true, "FifoThroughputScope": "MessageGroup"}
                """);
        assertEquals("MessageGroup", attrs.getValue().get("FifoThroughputScope"));
        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events.fifo", "FifoTopic": true}
                """);
        assertFalse(plain.getValue().containsKey("FifoThroughputScope"),
                "an absent scope must not be sent as an empty attribute");
    }

    @Test
    void anUnnamedFifoTopicGetsAGeneratedNameEndingInFifo() {
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(name.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"FifoTopic": true, "FifoThroughputScope": "MessageGroup"}
                """);
        assertTrue(name.getValue().startsWith("my-stack-Topic-"));
        assertTrue(name.getValue().endsWith(".fifo"),
                "SnsService refuses FifoTopic=true for a name without the suffix");

        setUp();
        ArgumentCaptor<String> standard = ArgumentCaptor.forClass(String.class);
        when(sns.createTopic(standard.capture(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", "{}");
        assertFalse(standard.getValue().endsWith(".fifo"),
                "a standard topic must not be renamed into a FIFO one");
    }

    /** A custom-named topic cannot be replaced under the same name, so turning it FIFO is refused. */
    @Test
    void aNamedTopicTurningFifoIsRefusedAsItsNameIsTaken() {
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events")));
        r.setPhysicalId(TOPIC_ARN);
        ProvisionContext update = new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                TOPIC_ARN, e -> { }, props("""
                {"TopicName": "events"}
                """));
        JsonNode turningFifo = props("""
                {"TopicName": "events", "FifoTopic": true}
                """);

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, turningFifo, update));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertEquals("Topic creation failed because the topic already exists", e.getMessage());
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    /** What the template declares goes to CreateTopic, which refuses it when the name does not match. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"FifoTopic": true}                             | true
            {"TopicName": "events.fifo", "FifoTopic": true} | true
            {"TopicName": "events", "FifoTopic": true}      | true
            {"TopicName": "events.fifo"}                    |
            {"TopicName": "events", "FifoTopic": false}     |
            """)
    void aCreateSendsFifoTopicOnlyWhenTheTemplateTurnsItOn(String properties, String sent) {
        ArgumentCaptor<Map<String, String>> attributes = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attributes.capture(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", properties);

        assertEquals(sent, attributes.getValue().get("FifoTopic"));
    }

    /** The template of a topic that an earlier version made from its name alone can say that it is FIFO. */
    @ParameterizedTest
    @ValueSource(strings = {"", ", \"FifoTopic\": false"})
    void aFifoTopicMadeFromItsNameTakesTheFlagInPlace(String flag) {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        StackResource r = namedTopic("events.fifo");

        provisioner.provision(r, props("""
                {"TopicName": "events.fifo", "FifoTopic": true}
                """), updateOf("{\"TopicName\": \"events.fifo\"" + flag + "}"));

        assertEquals(TOPIC_ARN, r.getPhysicalId());
        verify(sns).createTopic("events.fifo", Map.of("FifoTopic", "true"), Map.of(), REGION);
    }

    @Test
    void aFifoTopicThatDropsTheFlagIsRefusedAsItsNameIsTaken() {
        StackResource r = namedTopic("events.fifo");
        JsonNode withoutFlag = props("""
                {"TopicName": "events.fifo"}
                """);
        ProvisionContext update = updateOf("""
                {"TopicName": "events.fifo", "FifoTopic": true}
                """);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, withoutFlag, update));

        assertEquals("Topic creation failed because the topic already exists", e.getMessage());
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    private static StackResource namedTopic(String name) {
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", name)));
        r.setPhysicalId(TOPIC_ARN);
        return r;
    }

    private ProvisionContext updateOf(String priorProperties) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN, e -> { },
                props(priorProperties));
    }

    /** Earlier versions created a stack's FIFO topic from its name alone; such a stack still updates in place. */
    @Test
    void anExplicitlyNamedFifoTopicUpdatesWithoutTheFlag() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events.fifo"}
                """);

        verify(sns).createTopic("events.fifo", Map.of("FifoTopic", "true"), Map.of(), REGION);
        verify(sns, never()).setTopicAttributes(anyString(), eq("FifoTopic"), any(), anyString());
    }

    @Test
    void anUpdateThatDropsAPropertyResetsItToItsDefault() {
        Topic topic = topic(TOPIC_ARN);
        topic.setAttributes(Map.of("FifoThroughputScope", "MessageGroup", "ContentBasedDeduplication", "true"));
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic);

        // The template dropped both properties, so both go back to their create-time values.
        provisionUpdate("""
                {"TopicName": "events.fifo", "FifoTopic": true}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "FifoThroughputScope", "Topic", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "ContentBasedDeduplication", "false", REGION);
    }

    @Test
    void anUpdateWritesNoThroughputScopeOnATopicWithoutOne() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events.fifo", "FifoTopic": true, "DisplayName": "events"}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "events", REGION);
        verify(sns, never()).setTopicAttributes(eq(TOPIC_ARN), eq("FifoThroughputScope"), any(), any());
    }

    @Test
    void maximumMessageSizeIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "MaximumMessageSize": 1048576}
                """);
        assertEquals("1048576", attrs.getValue().get("MaximumMessageSize"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);
        assertFalse(plain.getValue().containsKey("MaximumMessageSize"),
                "an absent size must not be sent as an empty attribute");
    }

    /**
     * Dropping the property returns the topic to the AWS default -- but only where the topic
     * actually carries one, since real SNS omits the attribute until it is set.
     */
    @Test
    void anUpdateThatDropsMaximumMessageSizeResetsItOnlyWhenSet() {
        Topic raised = topic(TOPIC_ARN);
        raised.getAttributes().put("MaximumMessageSize", "1048576");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(raised);

        provisionUpdate("""
                {"TopicName": "events"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "262144", REGION);

        setUp();
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        provisionUpdate("""
                {"TopicName": "events"}
                """);
        verify(sns, never()).setTopicAttributes(anyString(), eq("MaximumMessageSize"),
                anyString(), anyString());
    }

    @Test
    void displayNameIsForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "DisplayName": "Expected Name"}
                """);
        assertEquals("Expected Name", attrs.getValue().get("DisplayName"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);
        assertFalse(plain.getValue().containsKey("DisplayName"));
    }

    @Test
    void anUpdateThatDropsDisplayNameClearsItButContinuedOmissionDoesNot() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "DisplayName": "Expected Name"}
                """, """
                {"TopicName": "events"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "", REGION);

        setUp();
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        provisionUpdate("""
                {"TopicName": "events"}
                """, """
                {"TopicName": "events"}
                """);
        verify(sns, never()).setTopicAttributes(anyString(), eq("DisplayName"), anyString(), anyString());
    }

    @Test
    void displayNameOverOneHundredCharactersIsRejectedBeforeAnythingIsCreated() {
        String atLimit = "x".repeat(100);
        when(sns.createTopic(anyString(), anyMap(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", "{\"TopicName\": \"events\", \"DisplayName\": \"" + atLimit + "\"}");

        setUp();
        assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic",
                "{\"TopicName\": \"events\", \"DisplayName\": \"" + atLimit + "x\"}"));
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    /** Real SNS rejects both attributes on a standard topic, so an update must not invent them. */
    @Test
    void aStandardTopicUpdateWritesNoFifoDefaults() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events"}
                """);

        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aNewTopicIsTaggedFromTheTemplate() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "Tags": [{"Key": "env", "Value": "prod"}]}
                """);

        verify(sns).createTopicWithStatus(eq("events"), anyMap(), eq(Map.of("env", "prod")), eq(REGION));
        verify(sns, never()).untagResource(anyString(), anyList(), anyString());
    }

    @Test
    void aTopicWithoutTagsIsNotTagged() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);

        verify(sns, never()).tagResource(anyString(), anyMap(), anyString());
        verify(sns, never()).untagResource(anyString(), anyList(), anyString());
    }

    @Test
    void anUpdateUntagsAKeyTheTemplateDroppedAndRetagsTheRest() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.listTagsForResource(TOPIC_ARN, REGION)).thenReturn(Map.of("env", "dev", "owner", "me"));

        provisionUpdate("""
                {"TopicName": "events", "Tags": [{"Key": "env", "Value": "dev"}, {"Key": "owner", "Value": "me"}]}
                """, """
                {"TopicName": "events", "Tags": [{"Key": "env", "Value": "prod"}]}
                """);

        verify(sns).untagResource(TOPIC_ARN, List.of("owner"), REGION);
        verify(sns).tagResource(TOPIC_ARN, Map.of("env", "prod"), REGION);
    }

    @Test
    void anUpdateWithoutTagsLeavesTheTopicUntagged() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.listTagsForResource(TOPIC_ARN, REGION)).thenReturn(Map.of("env", "dev"));

        provisionUpdate("""
                {"TopicName": "events", "Tags": [{"Key": "env", "Value": "dev"}]}
                """, """
                {"TopicName": "events"}
                """);

        verify(sns).untagResource(TOPIC_ARN, List.of("env"), REGION);
        verify(sns, never()).tagResource(anyString(), anyMap(), anyString());
    }

    @Test
    void tracingConfigAndSignatureVersionAreForwardedOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "TracingConfig": "Active", "SignatureVersion": "2"}
                """);
        assertEquals("Active", attrs.getValue().get("TracingConfig"));
        assertEquals("2", attrs.getValue().get("SignatureVersion"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);
        assertFalse(plain.getValue().containsKey("TracingConfig"));
        assertFalse(plain.getValue().containsKey("SignatureVersion"));
    }

    @Test
    void anUpdateWritesTracingConfigAndSignatureVersionOnTheExistingTopic() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "TracingConfig": "Active", "SignatureVersion": "2"}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "TracingConfig", "Active", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "SignatureVersion", "2", REGION);
    }

    @Test
    void anUpdateThatDropsTracingConfigAndSignatureVersionRemovesThem() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "TracingConfig": "Active", "SignatureVersion": "2"}
                """, """
                {"TopicName": "events"}
                """);

        verify(sns).removeTopicAttribute(TOPIC_ARN, "TracingConfig", REGION);
        verify(sns).removeTopicAttribute(TOPIC_ARN, "SignatureVersion", REGION);
    }

    @Test
    void anUpdateThatNeverDeclaredTracingConfigLeavesItAlone() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events"}
                """, """
                {"TopicName": "events"}
                """);

        verify(sns, never()).removeTopicAttribute(anyString(), anyString(), anyString());
    }

    private static String archived(String days) {
        return FIFO_TOPIC_WITH_ARCHIVE.formatted(days, "");
    }

    // Catches: an ArchivePolicy the template sets that never reaches the topic, or one written onto a topic
    // whose template has none.
    @Test
    void anArchivePolicyIsStoredOnTheTopicOnlyWhenSet() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", archived("30"));
        assertEquals(ARCHIVE_30, attrs.getValue().get("ArchivePolicy"));

        setUp();
        ArgumentCaptor<Map<String, String>> plain = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), plain.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));
        provision("AWS::SNS::Topic", """
                {"TopicName": "events.fifo"}
                """);
        assertFalse(plain.getValue().containsKey("ArchivePolicy"));
    }

    // Catches: an update that changes the ArchivePolicy and leaves the topic with the old one.
    @Test
    void anUpdateWritesAChangedArchivePolicyOnTheExistingTopic() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate(archived("7"), archived("30"));

        verify(sns).setTopicAttributes(TOPIC_ARN, "ArchivePolicy", ARCHIVE_30, REGION);
    }

    // Catches: an update of something else that writes the ArchivePolicy again, over what was set outside
    // the stack.
    @Test
    void anUpdateThatLeavesTheArchivePolicyAsItIsDoesNotWriteIt() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate(FIFO_TOPIC_WITH_ARCHIVE.formatted("7", ", \"DisplayName\": \"one\""),
                FIFO_TOPIC_WITH_ARCHIVE.formatted("7", ", \"DisplayName\": \"two\""));

        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "two", REGION);
        verify(sns, never()).setTopicAttributes(eq(TOPIC_ARN), eq("ArchivePolicy"), anyString(), eq(REGION));
        verify(sns, never()).removeTopicAttribute(eq(TOPIC_ARN), eq("ArchivePolicy"), eq(REGION));
    }

    // Catches: an update that drops the ArchivePolicy and leaves the topic archiving.
    @Test
    void anUpdateThatDropsTheArchivePolicyRemovesIt() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate(archived("7"), """
                {"TopicName": "events.fifo"}
                """);

        verify(sns).removeTopicAttribute(TOPIC_ARN, "ArchivePolicy", REGION);
    }

    // Catches: a rollback that leaves the ArchivePolicy the failed update set, instead of the earlier one.
    @Test
    void rollingBackAnUpdateGivesTheTopicTheArchivePolicyItHad() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("ArchivePolicy", ARCHIVE_7);
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate(archived("7"), archived("30"));

        assertTrue(provisioner.rollbackUpdate(resource));

        InOrder order = inOrder(sns);
        order.verify(sns).setTopicAttributes(TOPIC_ARN, "ArchivePolicy", ARCHIVE_30, REGION);
        order.verify(sns).setTopicAttributes(TOPIC_ARN, "ArchivePolicy", ARCHIVE_7, REGION);
    }

    // Catches: a rollback that leaves an ArchivePolicy the failed update added to a topic that had none.
    @Test
    void rollingBackAnUpdateThatAddedAnArchivePolicyRemovesIt() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate("""
                {"TopicName": "events.fifo"}
                """, archived("30"));
        verify(sns).setTopicAttributes(TOPIC_ARN, "ArchivePolicy", ARCHIVE_30, REGION);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).removeTopicAttribute(TOPIC_ARN, "ArchivePolicy", REGION);
    }

    private static String policyDenying(String action) {
        return """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": ["%s"], "Resource": "*"}]}""".formatted(action);
    }

    /** An update of the existing topic from {@code prior} to {@code next}, as the caller's access lets it. */
    private StackResource updateAs(CfnResourceAccess caller, String prior, String next) {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.readTopicForDrift(TOPIC_ARN, REGION, "000000000000"))
                .thenReturn(new SnsService.DriftTopic(TOPIC_ARN, "events.fifo", Instant.EPOCH, Map.of(), Map.of(),
                        false));
        return new CfnResourceDispatcher(MAPPER, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, caller).provision("Topic", "AWS::SNS::Topic",
                MAPPER.readTree(next), CloudFormationTemplateEngine.standalone("000000000000", REGION, "my-stack",
                        MAPPER, value -> value),
                REGION, "000000000000", "my-stack", TOPIC_ARN, Map.of(), event -> { },
                MAPPER.readTree(prior), null, null, null, null, null, null);
    }

    // Catches: a changed ArchivePolicy that reaches the topic for a caller who may not set its attributes, or
    // that is serialized differently from the document the template holds.
    @Test
    void aChangedArchivePolicyIsAskedAsSetTopicAttributesBeforeTheTopicIsChanged() {
        StackResource refused = updateAs(CfnResourceAccesses.enforcing(policyDenying(SET_TOPIC_ATTRIBUTES)),
                archived("7"), archived("30"));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getStatusReason().contains(CfnStackWaits.refusalOf(SET_TOPIC_ATTRIBUTES)),
                refused.getStatusReason());
        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());
        verify(sns, never()).removeTopicAttribute(anyString(), anyString(), anyString());

        StackResource allowed = updateAs(CfnResourceAccesses.unchecked(), archived("7"), archived("30"));

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(sns).setTopicAttributes(TOPIC_ARN, "ArchivePolicy", ARCHIVE_30, REGION);
    }

    // Catches: an ArchivePolicy that the update leaves as it is, asked for the attribute action again.
    @Test
    void anUnchangedArchivePolicyNeedsNoSetTopicAttributesAction() {
        StackResource updated = updateAs(CfnResourceAccesses.enforcing(policyDenying(SET_TOPIC_ATTRIBUTES)),
                FIFO_TOPIC_WITH_ARCHIVE.formatted("7", ", \"Tags\": [{\"Key\": \"a\", \"Value\": \"1\"}]"),
                FIFO_TOPIC_WITH_ARCHIVE.formatted("7", ", \"Tags\": [{\"Key\": \"a\", \"Value\": \"2\"}]"));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        verify(sns, never()).setTopicAttributes(eq(TOPIC_ARN), eq("ArchivePolicy"), anyString(), eq(REGION));
    }

    @Test
    void deliveryStatusLoggingIsWrittenUnderEachProtocolsFeedbackAttributes() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.createTopic(anyString(), attrs.capture(), anyMap(), anyString())).thenReturn(topic(TOPIC_ARN));

        provision("AWS::SNS::Topic", """
                {"TopicName": "events", "DeliveryStatusLogging": [
                  {"Protocol": "sqs", "SuccessFeedbackRoleArn": "arn:aws:iam::000000000000:role/ok",
                   "SuccessFeedbackSampleRate": "50", "FailureFeedbackRoleArn": "arn:aws:iam::000000000000:role/bad"},
                  {"Protocol": "http/s", "SuccessFeedbackRoleArn": "arn:aws:iam::000000000000:role/web"}]}
                """);

        assertEquals(Map.of(
                "SQSSuccessFeedbackRoleArn", "arn:aws:iam::000000000000:role/ok",
                "SQSSuccessFeedbackSampleRate", "50",
                "SQSFailureFeedbackRoleArn", "arn:aws:iam::000000000000:role/bad",
                "HTTPSuccessFeedbackRoleArn", "arn:aws:iam::000000000000:role/web"), attrs.getValue());
    }

    @Test
    void deliveryStatusLoggingForAProtocolSnsDoesNotOfferIsRejectedBeforeAnythingIsCreated() {
        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::Topic", """
                {"TopicName": "events", "DeliveryStatusLogging": [
                  {"Protocol": "email", "SuccessFeedbackRoleArn": "arn:aws:iam::000000000000:role/ok"}]}
                """));

        assertEquals("ValidationError", e.getErrorCode());
        verify(sns, never()).createTopic(anyString(), anyMap(), anyMap(), anyString());
    }

    @Test
    void anUpdateRemovesTheFeedbackAttributesOfAProtocolTheTemplateNoLongerLists() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "DeliveryStatusLogging": [
                  {"Protocol": "sqs", "SuccessFeedbackRoleArn": "r1"},
                  {"Protocol": "lambda", "SuccessFeedbackRoleArn": "r2"}]}
                """, """
                {"TopicName": "events", "DeliveryStatusLogging": [
                  {"Protocol": "sqs", "SuccessFeedbackRoleArn": "r1"}]}
                """);

        verify(sns).setTopicAttributes(TOPIC_ARN, "SQSSuccessFeedbackRoleArn", "r1", REGION);
        verify(sns).removeTopicAttribute(TOPIC_ARN, "LambdaSuccessFeedbackRoleArn", REGION);
        verify(sns, never()).removeTopicAttribute(TOPIC_ARN, "SQSSuccessFeedbackRoleArn", REGION);
    }

    @Test
    void anUpdateThatDropsDeliveryStatusLoggingRemovesEveryFeedbackAttribute() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        provisionUpdate("""
                {"TopicName": "events", "DeliveryStatusLogging": [
                  {"Protocol": "sqs", "SuccessFeedbackRoleArn": "r1"}]}
                """, """
                {"TopicName": "events"}
                """);

        verify(sns).removeTopicAttribute(TOPIC_ARN, "SQSSuccessFeedbackRoleArn", REGION);
        verify(sns).removeTopicAttribute(TOPIC_ARN, "HTTPFailureFeedbackRoleArn", REGION);
        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void rollingBackAnUpdateRestoresTheTagsAndTracingItChanged() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("TracingConfig", "PassThrough");
        live.setTags(Map.of("env", "dev"));
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        Map<String, String> tags = new HashMap<>(live.getTags());
        when(sns.listTagsForResource(TOPIC_ARN, REGION)).thenAnswer(i -> new HashMap<>(tags));
        doAnswer(i -> {
            Map<String, String> added = i.getArgument(1);
            tags.putAll(added);
            return null;
        }).when(sns).tagResource(eq(TOPIC_ARN), anyMap(), eq(REGION));
        doAnswer(i -> {
            List<String> removed = i.getArgument(1);
            removed.forEach(tags::remove);
            return null;
        }).when(sns).untagResource(eq(TOPIC_ARN), anyList(), eq(REGION));

        StackResource resource = provisionUpdate(null, """
                {"TopicName": "events", "TracingConfig": "Active",
                 "Tags": [{"Key": "env", "Value": "prod"}, {"Key": "team", "Value": "a"}]}
                """);
        assertEquals(Map.of("env", "prod", "team", "a"), tags);

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals(Map.of("env", "dev"), tags);
        verify(sns).setTopicAttributes(TOPIC_ARN, "TracingConfig", "Active", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "TracingConfig", "PassThrough", REGION);
    }

    /** Provisions an existing topic again, the way UpdateStack re-invokes the provisioner. */
    private void provisionUpdate(String json) {
        provisionUpdate(null, json);
    }

    private StackResource provisionUpdate(String priorJson, String json) {
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        JsonNode resolved = props(json);
        String priorName = resolved.path("TopicName").asString(null);
        r.setAttributes(new HashMap<>(Map.of("TopicName", priorName)));
        r.setPhysicalId(TOPIC_ARN);
        JsonNode prior = priorJson == null ? null : props(priorJson);
        when(sns.readTopicForDrift(TOPIC_ARN, REGION, "000000000000"))
                .thenReturn(new SnsService.DriftTopic(TOPIC_ARN, priorName, Instant.EPOCH,
                        Map.of("DisplayName", prior == null ? "" : prior.path("DisplayName").asText("")),
                        Map.of(), false));
        provisioner.provision(r, resolved,
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN, null, prior));
        return r;
    }

    /** Every topic of a stack has the tags CloudFormation gives it, which tell nothing about whose name it is. */
    @Test
    void theUndoOfADisplayNameLeavesATopicMadeAgainAlone() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("DisplayName", "one");
        live.setTags(Map.of("cost", "1"));
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.listTagsForResource(TOPIC_ARN, REGION)).thenReturn(Map.of("cost", "1"));
        StackResource resource = provisionUpdate("{\"TopicName\": \"events\", \"DisplayName\": \"one\"}", """
                {"TopicName": "events", "DisplayName": "two", "Tags": [{"Key": "cost", "Value": "1"}]}""");
        SnsService.DriftTopic updated = sns.readTopicForDrift(TOPIC_ARN, REGION, "000000000000");
        when(sns.readTopicForDrift(TOPIC_ARN, REGION, "000000000000")).thenReturn(new SnsService.DriftTopic(TOPIC_ARN,
                "events", Instant.EPOCH.plusSeconds(1), Map.of("DisplayName", "theirs"), Map.of(), false));

        assertFalse(provisioner.rollbackUpdate(resource));
        verify(sns, never()).setTopicAttributes(TOPIC_ARN, "DisplayName", "one", REGION);

        when(sns.readTopicForDrift(TOPIC_ARN, REGION, "000000000000")).thenReturn(updated);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "one", REGION);
    }

    @Test
    void keyRollbackFailsWhenTheStackTopicIsGone() {
        Topic original = topic(TOPIC_ARN);
        original.getAttributes().put("KmsMasterKeyId", "alias/original");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(original);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","KmsMasterKeyId":"alias/orders"}
                """);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(false);

        assertFalse(provisioner.rollbackUpdate(resource));

        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(sns).setTopicAttributes(TOPIC_ARN, "KmsMasterKeyId", "alias/original", REGION);
    }

    @Test
    void rollingBackAnAddedSubscriptionDoesNotBlockTheNextKeyRollback() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","KmsMasterKeyId":"alias/orders",
                 "Subscription":[{"Protocol":"sqs","Endpoint":"arn:orders"}]}
                """);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(sns).discardSubscription("arn:prior", REGION);

        provisioner.provision(resource, props("""
                {"TopicName":"events","KmsMasterKeyId":"alias/alerts"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));
        assertTrue(provisioner.rollbackUpdate(resource));
    }

    // Catches: an update that only changed the message size was reported as not rolled back and left the new
    // size, as no snapshot was taken unless a key, a tag or a feedback attribute changed with it.
    @Test
    void rollingBackAnUpdateThatOnlyChangedTheMessageSizeGivesTheSizeBack() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("MaximumMessageSize", "1024");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """);
        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "2048", REGION);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "1024", REGION);
    }

    // A stack that an earlier version paused holds a snapshot without the endpoint, so the rollback has to
    // report the topic as not rolled back.
    @Test
    void aStoredSnapshotThatNamesNoRemovedSubscriptionDoesNotCountAsRolledBack() {
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = new StackResource();
        resource.setLogicalId("Topic");
        resource.setResourceType("AWS::SNS::Topic");
        resource.setPhysicalId(TOPIC_ARN);
        resource.setAttributes(new HashMap<>(Map.of(CfnRollback.SNS_ADOPTED_TOPIC_UPDATE_SNAPSHOT_ATTR, """
                {"removedSubscription":true,"topicArn":"%s","region":"%s","attributes":{"DisplayName":"before"}}
                """.formatted(TOPIC_ARN, REGION))));

        assertFalse(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "DisplayName", "before", REGION);
    }

    // Catches: a subscriber the update added stayed after the rollback, as an update that changed no key,
    // tag or feedback attribute took no record of what it subscribed.
    @Test
    void rollingBackAnUpdateThatOnlyAddedAnInlineSubscriptionUnsubscribesIt() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource resource = provisionUpdate(null, """
                {"TopicName":"events","MaximumMessageSize":"2048",
                 "Subscription":[{"Protocol":"sqs","Endpoint":"arn:orders"}]}
                """);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(sns).discardSubscription("arn:prior", REGION);
    }

    // The subscription an update removed cannot be recreated from a snapshot of attributes, so the rollback
    // puts the attributes back and reports false, which leaves the subscription to the engine's replay of
    // the previous properties.
    @Test
    void anUpdateThatRemovedAnInlineSubscriptionLeavesItsReturnToTheReplay() {
        Topic live = topic(TOPIC_ARN);
        live.getAttributes().put("MaximumMessageSize", "1024");
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(live);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        Subscription inline = subscription("arn:old");
        inline.setProtocol("sqs");
        inline.setEndpoint("arn:queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION)).thenReturn(List.of(inline));
        StackResource resource = new StackResource();
        resource.setLogicalId("Topic");
        resource.setResourceType("AWS::SNS::Topic");
        resource.setPhysicalId(TOPIC_ARN);
        resource.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                "__FlociInlineSubscription:arn:old", "true")));
        provisioner.provision(resource, props("""
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));
        verify(sns).discardSubscription("arn:old", REGION);

        assertFalse(provisioner.rollbackUpdate(resource));

        verify(sns).setTopicAttributes(TOPIC_ARN, "MaximumMessageSize", "1024", REGION);
    }

    /** A subscription of the topic that a {@code AWS::SNS::Subscription} resource of the stack made. */
    private StackResource subscriptionOfTheStackOnTheTopic() {
        StackResource resource = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:queue"}
                """.formatted(TOPIC_ARN));
        Subscription live = subscription(resource.getPhysicalId());
        live.setProtocol("sqs");
        live.setEndpoint("arn:queue");
        when(sns.listSubscriptionsByTopic(TOPIC_ARN, REGION)).thenReturn(List.of(live));
        doReturn(new SnsService.SubscriptionCreation(live, false)).when(sns)
                .subscribeWithStatus(TOPIC_ARN, "sqs", "arn:queue", REGION, Map.of());
        when(engine.attributesOfOtherResources(anyString())).thenReturn(List.of(resource.getAttributes()));
        return resource;
    }

    private StackResource updateTopicToList(String subscriptions) {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        return provisionUpdate(null, """
                {"TopicName":"events","Subscription":%s}
                """.formatted(subscriptions));
    }

    // Catches: a subscription moved from its own resource into the topic's list was unsubscribed by the delete of
    // that resource, which an update runs after the topic took the subscription over.
    @Test
    void aSubscriptionTheTopicsListTakesOverFromAResourceOfTheStackStaysWhenThatResourceIsDeleted() {
        StackResource moved = subscriptionOfTheStackOnTheTopic();

        StackResource topic = updateTopicToList(QUEUE_ENTRY);

        assertEquals("true", topic.getAttributes().get("__FlociInlineSubscription:arn:prior"));
        assertEquals(CfnWrittenPolicy.digest(null) + "\tarn:prior",
                topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        provisioner.delete(moved, REGION, CfnWrittenPolicy.claimingPeers(moved, List.of(moved, topic)));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    @Test
    void aTopicThatCreatedAnInlineSubscriptionNamesItToTheOtherResourcesOfTheStack() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource topic = provision("AWS::SNS::Topic", """
                {"TopicName": "events", "Subscription": %s}
                """.formatted(QUEUE_ENTRY));

        assertEquals(CfnWrittenPolicy.digest(null) + "\tarn:prior",
                topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
    }

    @Test
    void aTopicWithNoInlineSubscriptionsClaimsNone() {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource topic = provision("AWS::SNS::Topic", """
                {"TopicName": "events"}
                """);

        assertFalse(topic.getAttributes().containsKey(CfnWrittenPolicy.CLAIMS_ATTR));
    }

    // Catches: the rollback of that update put the subscription in the topic's name, so a later removal of the
    // entry took the resource's subscription with it, or unsubscribed what the update never created.
    @Test
    void rollingBackTheTakeoverOfASubscriptionGivesItBackToItsResourceAndUnsubscribesNothing() {
        subscriptionOfTheStackOnTheTopic();
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        StackResource topic = updateTopicToList(QUEUE_ENTRY);

        assertTrue(provisioner.rollbackUpdate(topic));

        assertFalse(topic.getAttributes().containsKey("__FlociInlineSubscription:arn:prior"));
        assertFalse(topic.getAttributes().containsKey(CfnWrittenPolicy.CLAIMS_ATTR));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    @Test
    void anUpdateThatKeepsASubscriptionTheTopicAlreadyTookOverLeavesItInTheTopicsNameWhenItIsRolledBack() {
        subscriptionOfTheStackOnTheTopic();
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        StackResource topic = new StackResource();
        topic.setLogicalId("Topic");
        topic.setResourceType("AWS::SNS::Topic");
        topic.setPhysicalId(TOPIC_ARN);
        String claims = CfnWrittenPolicy.digest(null) + "\tarn:prior";
        topic.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                "__FlociInlineSubscription:arn:prior", "true", CfnWrittenPolicy.CLAIMS_ATTR, claims)));
        provisioner.provision(topic, props("""
                {"TopicName":"events","MaximumMessageSize":"2048","Subscription":%s}
                """.formatted(QUEUE_ENTRY)), new ProvisionContext(engine, REGION, "000000000000", "my-stack",
                TOPIC_ARN));

        assertTrue(provisioner.rollbackUpdate(topic));

        assertEquals("true", topic.getAttributes().get("__FlociInlineSubscription:arn:prior"));
        assertEquals(claims, topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    // Catches: an entry that left the topic's list unsubscribed a subscription a resource of the stack still names.
    @Test
    void anEntryThatLeavesTheTopicsListKeepsTheSubscriptionAResourceOfTheStackStillNames() {
        subscriptionOfTheStackOnTheTopic();
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        StackResource topic = new StackResource();
        topic.setLogicalId("Topic");
        topic.setResourceType("AWS::SNS::Topic");
        topic.setPhysicalId(TOPIC_ARN);
        String claims = CfnWrittenPolicy.digest(null) + "\tarn:prior";
        topic.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                "__FlociInlineSubscription:arn:prior", "true", CfnWrittenPolicy.CLAIMS_ATTR, claims)));
        provisioner.provision(topic, props("""
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns, never()).discardSubscription(anyString(), anyString());
        assertFalse(topic.getAttributes().containsKey("__FlociInlineSubscription:arn:prior"));
        assertFalse(topic.getAttributes().containsKey(CfnWrittenPolicy.CLAIMS_ATTR));

        assertTrue(provisioner.rollbackUpdate(topic));

        assertEquals("true", topic.getAttributes().get("__FlociInlineSubscription:arn:prior"));
        assertEquals(claims, topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    /** A topic as a stack last updated before topics claimed what their lists name stored it: the mark, no claims. */
    private StackResource topicStoredBeforeItClaimedItsSubscriptions(String markedSubscriptionArn) {
        StackResource topic = new StackResource();
        topic.setLogicalId("Topic");
        topic.setResourceType("AWS::SNS::Topic");
        topic.setPhysicalId(TOPIC_ARN);
        topic.setStatus("CREATE_COMPLETE");
        topic.setAttributes(new HashMap<>(Map.of("TopicName", "events",
                "__FlociInlineSubscription:" + markedSubscriptionArn, "true")));
        return topic;
    }

    // Catches: a topic stored with its marks and no claims did not count as a peer, so deleting a subscription
    // resource that names the same subscription unsubscribed the topic's entry.
    @Test
    void aSubscriptionResourceThatNamesWhatAnOlderTopicsListMadeLeavesItWhenItIsDeleted() {
        StackResource twin = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:queue"}
                """.formatted(TOPIC_ARN));
        StackResource topic = topicStoredBeforeItClaimedItsSubscriptions("arn:prior");

        provisioner.delete(twin, REGION, CfnWrittenPolicy.claimingPeers(twin, List.of(twin, topic)));

        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    @Test
    void aSubscriptionResourceThatNamesNothingATopicsListMadeIsDeletedWithTheTopicsMarksAround() {
        StackResource other = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:other"}
                """.formatted(TOPIC_ARN));
        StackResource topic = topicStoredBeforeItClaimedItsSubscriptions("arn:made-by-the-list");

        provisioner.delete(other, REGION, CfnWrittenPolicy.claimingPeers(other, List.of(other, topic)));

        verify(sns).discardSubscription("arn:prior", REGION);
    }

    // Catches: a subscription resource stored without claims was not taken over by the list that now names its
    // subscription, so the delete of that resource took the subscription away.
    @Test
    void aSubscriptionTheTopicsListTakesOverFromAResourceStoredBeforeClaimsWereKeptStaysWhenItIsDeleted() {
        StackResource moved = subscriptionOfTheStackOnTheTopic();
        moved.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);

        StackResource topic = updateTopicToList(QUEUE_ENTRY);

        assertEquals("true", topic.getAttributes().get("__FlociInlineSubscription:arn:prior"));
        assertEquals(CfnWrittenPolicy.digest(null) + "\tarn:prior",
                topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        provisioner.delete(moved, REGION, CfnWrittenPolicy.claimingPeers(moved, List.of(moved, topic)));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    @Test
    void anEntryThatLeavesTheTopicsListKeepsTheSubscriptionAResourceStoredBeforeClaimsWereKeptNames() {
        StackResource twin = subscriptionOfTheStackOnTheTopic();
        twin.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        StackResource topic = topicStoredBeforeItClaimedItsSubscriptions("arn:prior");

        provisioner.provision(topic, props("""
                {"TopicName":"events","MaximumMessageSize":"2048"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", TOPIC_ARN));

        verify(sns, never()).discardSubscription(anyString(), anyString());
        assertFalse(topic.getAttributes().containsKey("__FlociInlineSubscription:arn:prior"));
    }

    // Catches: the rollback of an update of a topic stored without claims left it with none, though its marks
    // name subscriptions the other resources of the stack must leave alone.
    @Test
    void rollingBackAnUpdateOfATopicStoredBeforeItClaimedItsSubscriptionsLeavesItClaimingWhatItsMarksName() {
        subscriptionOfTheStackOnTheTopic();
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(true);
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        StackResource topic = topicStoredBeforeItClaimedItsSubscriptions("arn:prior");
        provisioner.provision(topic, props("""
                {"TopicName":"events","MaximumMessageSize":"2048","Subscription":%s}
                """.formatted(QUEUE_ENTRY)), new ProvisionContext(engine, REGION, "000000000000", "my-stack",
                TOPIC_ARN));

        assertTrue(provisioner.rollbackUpdate(topic));

        assertEquals("true", topic.getAttributes().get("__FlociInlineSubscription:arn:prior"));
        assertEquals(CfnWrittenPolicy.digest(null) + "\tarn:prior",
                topic.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    @Test
    void mutableTopicAttributesAreWrittenOnUpdate() {
        when(sns.createTopic(eq("events.fifo"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));

        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setAttributes(new HashMap<>(Map.of("TopicName", "events.fifo")));
        r.setPhysicalId(TOPIC_ARN);
        provisioner.provision(r, props("""
                {"TopicName": "events.fifo", "FifoTopic": true, "FifoThroughputScope": "MessageGroup",
                 "ContentBasedDeduplication": "true"}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", TOPIC_ARN));

        // createTopic returns the existing topic, so without this a changed scope would be lost.
        verify(sns).setTopicAttributes(TOPIC_ARN, "FifoThroughputScope", "MessageGroup", REGION);
        verify(sns).setTopicAttributes(TOPIC_ARN, "ContentBasedDeduplication", "true", REGION);
    }

    @Test
    void firehoseSubscriptionForwardsTheResolvedRoleArn() {
        String roleArn = "arn:aws:iam::000000000000:role/sns-firehose";
        JsonNode properties = props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e",
                 "SubscriptionRoleArn":{"Fn::GetAtt":["Role","Arn"]}}
                """);
        when(engine.resolve(properties.path("SubscriptionRoleArn"))).thenReturn(roleArn);
        when(sns.subscribe(eq("t"), eq("firehose"), eq("e"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setAttributes(new HashMap<>());

        provisioner.provision(resource, properties, ctx);

        verify(sns).subscribe("t", "firehose", "e", REGION, Map.of("SubscriptionRoleArn", roleArn));
        assertEquals("arn:sub", resource.getPhysicalId());
        assertEquals("arn:sub", resource.getAttributes().get("Arn"));
    }

    @Test
    void nullSubscriptionRoleArnIsNotForwarded() {
        when(sns.subscribe(eq("t"), eq("sqs"), eq("e"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","SubscriptionRoleArn":null}
                """);

        verify(sns).subscribe("t", "sqs", "e", REGION, Map.of());
    }

    @ParameterizedTest
    @CsvSource({"us-west-2, us-west-2", "us-east-1, us-east-1", "'', us-east-1"})
    void aSubscriptionIsMadeInTheRegionTheTopicResidesIn(String declared, String expected) {
        when(sns.subscribeWithStatus(anyString(), anyString(), anyString(), eq(expected), anyMap()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:sub"), true));

        StackResource r = provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e", "Region": "%s"}
                """.formatted(declared));

        verify(sns).subscribeWithStatus("t", "sqs", "e", expected, Map.of());
        assertEquals("arn:sub", r.getPhysicalId());
    }

    @Test
    void aSubscriptionIsUpdatedAndDeletedInTheRegionOfItsTopic() {
        String arn = "arn:aws:sns:us-west-2:000000000000:events:1";
        StackResource r = new StackResource();
        r.setLogicalId("Sub");
        r.setResourceType("AWS::SNS::Subscription");
        r.setPhysicalId(arn);
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("""
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e", "Region": "us-west-2", "RawMessageDelivery": "true"}
                """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", arn));
        provisioner.delete("AWS::SNS::Subscription", arn, REGION);

        verify(sns).setSubscriptionAttribute(arn, "RawMessageDelivery", "true", "us-west-2");
        verify(sns).discardSubscription(arn, "us-west-2");
        verify(sns, never()).subscribeWithStatus(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void subscriptionRefIsTheSubscriptionArn() {
        when(sns.subscribe(eq(TOPIC_ARN), eq("sqs"), eq("arn:queue"), eq(REGION), anyMap()))
                .thenReturn(subscription("arn:sub"));

        StackResource r = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:queue"}
                """.formatted(TOPIC_ARN));

        assertEquals("arn:sub", r.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:sub", CfnWrittenPolicy.CLAIMS_ATTR, CfnWrittenPolicy.digest(null) + "\tarn:sub"),
                r.getAttributes());
    }

    /**
     * FilterPolicy is a JSON document, and SNS expects it as a JSON string. It must be serialized
     * once: handing over an already-encoded string would give SNS a quoted blob and silently break
     * message filtering.
     */
    @Test
    void filterPolicyIsSerializedAsJsonNotAsAQuotedString() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "FilterPolicy": {"eventType": ["created", "updated"]}}
                """);

        String filterPolicy = attrs.getValue().get("FilterPolicy");
        assertEquals("{\"eventType\":[\"created\",\"updated\"]}", filterPolicy);
        assertFalse(filterPolicy.startsWith("\"\\{") || filterPolicy.startsWith("\"{"),
                "double-encoded FilterPolicy: " + filterPolicy);
    }

    @Test
    void redrivePolicyIsSerializedTheSameWay() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "RedrivePolicy": {"deadLetterTargetArn": "arn:dlq"}}
                """);

        assertEquals("{\"deadLetterTargetArn\":\"arn:dlq\"}", attrs.getValue().get("RedrivePolicy"));
    }

    @Test
    void deliveryPolicyIsSerializedAsJson() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "https", "Endpoint": "https://example.test/hook",
                 "DeliveryPolicy": {"healthyRetryPolicy": {"numRetries": 5}}}
                """);

        assertEquals("{\"healthyRetryPolicy\":{\"numRetries\":5}}", attrs.getValue().get("DeliveryPolicy"));
    }

    @Test
    void scalarSubscriptionAttributesStayScalar() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e",
                 "RawMessageDelivery": "true", "FilterPolicyScope": "MessageBody"}
                """);

        assertEquals("true", attrs.getValue().get("RawMessageDelivery"));
        assertEquals("MessageBody", attrs.getValue().get("FilterPolicyScope"));
    }

    @Test
    void absentPolicyAttributesAreOmittedEntirely() {
        ArgumentCaptor<Map<String, String>> attrs = ArgumentCaptor.forClass(Map.class);
        when(sns.subscribe(anyString(), anyString(), anyString(), anyString(), attrs.capture()))
                .thenReturn(subscription("arn:sub"));

        provision("AWS::SNS::Subscription", """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e"}
                """);

        assertEquals(Map.of(), attrs.getValue(),
                "unset optional attributes must not be sent as empty strings");
    }

    @Test
    void subscriptionUpdateSetsMutableAttributesOnThePriorIdentity() {
        StackResource resource = existingSubscription("arn:prior");
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","FilterPolicy":{"kind":["updated"]},
                 "RawMessageDelivery":true,"FilterPolicyScope":"MessageBody",
                 "RedrivePolicy":{"deadLetterTargetArn":"arn:dlq"},
                 "DeliveryPolicy":{"healthyRetryPolicy":{"numRetries":5}}}
                """), subscriptionUpdate("arn:prior", null));

        verify(sns).setSubscriptionAttribute("arn:prior", "DeliveryPolicy",
                "{\"healthyRetryPolicy\":{\"numRetries\":5}}", REGION);
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicy", "{\"kind\":[\"updated\"]}", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RawMessageDelivery", "true", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageBody", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RedrivePolicy", "{\"deadLetterTargetArn\":\"arn:dlq\"}", REGION);
        assertEquals("arn:prior", resource.getPhysicalId());
        assertEquals("arn:prior", resource.getAttributes().get("Arn"));
    }

    @Test
    void subscriptionUpdateResetsDroppedDeclaredProperties() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(existingSubscription("arn:prior"), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e",
                 "FilterPolicy":{"kind":["created"]},"RawMessageDelivery":true,
                 "FilterPolicyScope":"MessageBody","RedrivePolicy":{"deadLetterTargetArn":"arn:dlq"},
                 "DeliveryPolicy":{"healthyRetryPolicy":{"numRetries":5}}}
                """)));

        verify(sns).setSubscriptionAttribute("arn:prior", "DeliveryPolicy", "", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicy", "", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RawMessageDelivery", "false", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "FilterPolicyScope", "MessageAttributes", REGION);
        verify(sns).setSubscriptionAttribute("arn:prior", "RedrivePolicy", "", REGION);
        verify(sns, never()).setSubscriptionAttribute(anyString(), eq("SubscriptionRoleArn"), anyString(), anyString());
    }

    @Test
    void subscriptionUpdatePreservesUndeclaredExternalAttributes() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e",
                        "FilterPolicy", "{\"kind\":[\"external\"]}"));

        provisioner.provision(existingSubscription("arn:prior"), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));

        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void subscriptionReplacementStillUsesSubscribeValidation() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));
        when(sns.subscribe("t", "sqs", "replacement", REGION, Map.of("RawMessageDelivery", "true")))
                .thenReturn(subscription(REPLACEMENT_ARN));
        StackResource resource = existingSubscription("arn:prior");

        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"replacement","RawMessageDelivery":true}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));

        assertEquals(REPLACEMENT_ARN, resource.getPhysicalId());
        verify(sns).subscribe("t", "sqs", "replacement", REGION, Map.of("RawMessageDelivery", "true"));
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());

        // A replacement that only adopted a subscription somebody else made is not unsubscribed on rollback.
        doReturn(new SnsService.SubscriptionCreation(subscription("arn:adopted"), false))
                .when(sns).subscribeWithStatus("t", "sqs", "adopted", REGION, Map.of());
        StackResource adopting = existingSubscription("arn:prior");
        provisioner.provision(adopting, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"adopted"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));
        assertEquals("arn:adopted", adopting.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(adopting));

        assertEquals("arn:prior", adopting.getPhysicalId());
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    /** What the subscription had before is put back as it was, a value that SNS refuses now too. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStackThatGoesBackPutsBackWhatTheSubscriptionHad(boolean failedUpdate) {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));
        when(sns.restoreSubscription("t", "sqs", "other", REGION, Map.of()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:again"), true));
        JsonNode before = props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """);

        JsonNode attribute = props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":"sideways"}
                """);
        provisioner.provision(existingSubscription("arn:prior"), attribute,
                goingBack("AWS::SNS::Subscription", "arn:prior", before, attribute, failedUpdate));
        StackResource moved = existingSubscription("arn:prior");
        JsonNode endpoint = props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"other"}
                """);
        provisioner.provision(moved, endpoint,
                goingBack("AWS::SNS::Subscription", "arn:prior", before, endpoint, failedUpdate));

        verify(sns).restoreSubscriptionAttribute("arn:prior", "RawMessageDelivery", "sideways", REGION);
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
        verify(sns, never()).subscribeWithStatus(anyString(), anyString(), anyString(), anyString(), anyMap());
        assertEquals("arn:again", moved.getPhysicalId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTopicThatGoesBackSubscribesWhoItsListHad(boolean failedUpdate) {
        when(sns.createTopic(eq("events"), anyMap(), anyMap(), eq(REGION))).thenReturn(topic(TOPIC_ARN));
        when(sns.restoreSubscription(TOPIC_ARN, "carrierpigeon", "nest-42", REGION, Map.of()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:again"), true));
        StackResource topic = provision("AWS::SNS::Topic", "{\"TopicName\":\"events\"}");
        JsonNode list = props("""
                {"TopicName":"events","Subscription":[{"Protocol":"carrierpigeon","Endpoint":"nest-42"}]}
                """);

        provisioner.provision(topic, list, goingBack("AWS::SNS::Topic", TOPIC_ARN,
                props("{\"TopicName\":\"events\"}"), list, failedUpdate));

        verify(sns).restoreSubscription(TOPIC_ARN, "carrierpigeon", "nest-42", REGION, Map.of());
        verify(sns, never()).subscribeWithStatus(anyString(), anyString(), anyString(), anyString(), anyMap());
    }

    /** As the rollback of a failed update provisions a resource, or else as RollbackStack does. */
    private ProvisionContext goingBack(String type, String physicalId, JsonNode from, JsonNode to,
                                       boolean failedUpdate) {
        PropertyChanges changes = PropertyChanges.between(type, true, from, to);
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", physicalId, event -> { }, from,
                failedUpdate ? changes : changes.goingBack(), null, null, null, null,
                new CfnPassedRoles(CfnResourceAccesses.unchecked(), failedUpdate), null);
    }

    @Test
    void missingPriorSubscriptionDoesNotAdoptAnotherCallersSubscription() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenThrow(new AwsException("NotFound", "Subscription does not exist.", 404));
        StackResource resource = existingSubscription("arn:prior");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":true}
                """), subscriptionUpdate("arn:prior", null)));

        assertEquals("NotFound", error.getErrorCode());
        assertEquals("arn:prior", resource.getPhysicalId());
        verify(sns, never()).subscribe(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void removedFirehoseRoleFailsBeforeOtherAttributesChange() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "firehose", "Endpoint", "e"));
        doThrow(new AwsException("InvalidParameter", "A role is required.", 400)).when(sns)
                .setSubscriptionAttribute("arn:prior", "SubscriptionRoleArn", "", REGION);
        StackResource resource = existingSubscription("arn:prior");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e","RawMessageDelivery":true}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"firehose","Endpoint":"e",
                 "SubscriptionRoleArn":"arn:aws:iam::000000000000:role/previous"}
                """))));

        assertEquals("InvalidParameter", error.getErrorCode());
        assertEquals("arn:prior", resource.getPhysicalId());
        verify(sns, never()).setSubscriptionAttribute(anyString(), eq("RawMessageDelivery"), anyString(), anyString());
    }

    /** A topic is any account's, so subscribing asks with every value the request has, in the subscription's Region. */
    @Test
    void aSubscriptionAsksToSubscribeWithItsValuesBeforeItSubscribes() {
        String topic = "arn:aws:sns:us-west-2:111111111111:events";
        when(sns.subscribeWithStatus(anyString(), anyString(), anyString(), eq("us-west-2"), anyMap()))
                .thenReturn(new SnsService.SubscriptionCreation(subscription("arn:sub"), true));

        StackResource r = provision("AWS::SNS::Subscription", """
                {"TopicArn": "%s", "Protocol": "sqs", "Endpoint": "arn:queue", "Region": "us-west-2",
                 "RawMessageDelivery": true, "FilterPolicy": {"kind": ["a"]}}
                """.formatted(topic));

        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(access, sns);
        order.verify(access).require(eq(SUBSCRIBE), asked.capture(), eq("us-west-2"));
        order.verify(sns).subscribeWithStatus(eq(topic), eq("sqs"), eq("arn:queue"), eq("us-west-2"), anyMap());
        JsonNode body = asked.getValue();
        assertEquals(topic, body.path("TopicArn").asString());
        assertEquals("sqs", body.path("Protocol").asString());
        assertEquals("arn:queue", body.path("Endpoint").asString());
        assertEquals("true", body.path("Attributes").path("RawMessageDelivery").asString());
        assertEquals("{\"kind\":[\"a\"]}", body.path("Attributes").path("FilterPolicy").asString());
        assertEquals("arn:sub", r.getPhysicalId());
    }

    @Test
    void aSubscriptionTheCallerMayNotMakeIsNotMadeAndKeepsNoId() {
        doThrow(denied()).when(access).require(eq(SUBSCRIBE), any(), eq(REGION));
        StackResource r = new StackResource();
        r.setLogicalId("Sub");
        r.setResourceType("AWS::SNS::Subscription");
        r.setAttributes(new HashMap<>());

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"TopicArn": "arn:aws:sns:us-east-1:111111111111:events", "Protocol": "sqs", "Endpoint": "arn:queue"}
                """), ctx));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).subscribeWithStatus(anyString(), anyString(), anyString(), anyString(), anyMap());
        assertNull(r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey("Arn"));
    }

    @Test
    void aReplacementAsksToSubscribeBeforeItSubscribesAndKeepsTheOldOneWhenRefused() {
        doThrow(denied()).when(access).require(eq(SUBSCRIBE), any(), eq(REGION));
        StackResource resource = existingSubscription("arn:prior");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"replacement"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """))));

        assertEquals("AccessDenied", e.getErrorCode());
        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.forClass(JsonNode.class);
        verify(access).require(eq(SUBSCRIBE), asked.capture(), eq(REGION));
        assertEquals("replacement", asked.getValue().path("Endpoint").asString());
        verify(sns, never()).subscribeWithStatus(anyString(), anyString(), anyString(), anyString(), anyMap());
        assertEquals("arn:prior", resource.getPhysicalId());
    }

    @Test
    void anInPlaceUpdateAsksForEachAttributeItSetsBeforeItReadsOrWritesAny() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(existingSubscription("arn:prior"), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":true,
                 "FilterPolicy":{"kind":["updated"]}}
                """), subscriptionUpdate("arn:prior", null));

        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(access, sns);
        order.verify(access, times(2)).require(eq(SET_SUBSCRIPTION_ATTRIBUTES), asked.capture(), eq(REGION));
        order.verify(sns).getSubscriptionAttributes("arn:prior", REGION);
        order.verify(sns, times(2)).setSubscriptionAttribute(eq("arn:prior"), anyString(), anyString(), eq(REGION));
        assertEquals(Set.of("RawMessageDelivery", "FilterPolicy"), asked.getAllValues().stream()
                .map(body -> body.path("AttributeName").asString()).collect(Collectors.toSet()));
        asked.getAllValues().forEach(body -> assertEquals("arn:prior", body.path("SubscriptionArn").asString()));
        verify(access, never()).require(eq(SUBSCRIBE), any(), anyString());
    }

    @Test
    void anInPlaceUpdateTheCallerMayNotMakeChangesNothing() {
        doThrow(denied()).when(access).require(eq(SET_SUBSCRIPTION_ATTRIBUTES), any(), eq(REGION));

        StackResource prior = existingSubscription("arn:prior");
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(prior, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e","RawMessageDelivery":true}
                """), subscriptionUpdate("arn:prior", null)));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).getSubscriptionAttributes(anyString(), anyString());
        verify(sns, never()).setSubscriptionAttribute(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anInPlaceUpdateWithNothingToSetAsksForNothing() {
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));

        provisioner.provision(existingSubscription("arn:prior"), props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));

        verifyNoInteractions(access);
    }

    @Test
    void deletingASubscriptionAsksToUnsubscribeInItsRegionBeforeItUnsubscribes() {
        String arn = "arn:aws:sns:us-west-2:111111111111:events:1";
        when(sns.subscriptionOwner(arn)).thenReturn(Optional.of(CALLER_ACCOUNT));

        provisioner.delete("AWS::SNS::Subscription", arn, REGION);

        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(access, sns);
        order.verify(access).require(eq(UNSUBSCRIBE), asked.capture(), eq("us-west-2"));
        order.verify(sns).discardSubscription(arn, "us-west-2");
        assertEquals(arn, asked.getValue().path("SubscriptionArn").asString());
    }

    @Test
    void aSubscriptionTheCallerMayNotRemoveIsKept() {
        String arn = "arn:aws:sns:us-east-1:111111111111:events:1";
        when(sns.subscriptionOwner(arn)).thenReturn(Optional.of(CALLER_ACCOUNT));
        doThrow(denied()).when(access).require(eq(UNSUBSCRIBE), any(), eq(REGION));

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SNS::Subscription", arn, REGION));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    // Catches: a record the caller's own account holds under another account's topic ARN, which Unsubscribe removes,
    // was removed without asking sns:Unsubscribe, because only the topic's account was read for it.
    @Test
    void aSubscriptionRecordTheCallersOwnAccountHoldsUnderAnotherAccountsArnIsAskedFor() {
        String arn = "arn:aws:sns:us-east-1:222222222222:events:1";
        when(sns.subscriptionOwner(arn)).thenReturn(Optional.empty());
        when(sns.subscriptionHeldByCaller(arn, REGION)).thenReturn(true);
        doThrow(denied()).when(access).require(eq(UNSUBSCRIBE), any(), eq(REGION));

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SNS::Subscription", arn, REGION));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).discardSubscription(anyString(), anyString());
    }

    // Catches: a caller who may not unsubscribe was refused the delete of a resource whose subscription another
    // resource of the stack names, which removes nothing.
    @Test
    void aSubscriptionAnotherResourceOfTheStackNamesIsNeitherAskedForNorRemoved() {
        String properties = """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e"}
                """;
        StackResource first = provision("AWS::SNS::Subscription", properties);
        StackResource second = provision("AWS::SNS::Subscription", properties);
        reset(access);

        provisioner.delete(first, REGION, List.of(second));

        verifyNoInteractions(access);
        verify(sns, never()).discardSubscription(anyString(), anyString());

        provisioner.delete(second, REGION, List.of());

        verify(sns).discardSubscription("arn:prior", REGION);
    }

    // Catches: a resource put back at its old subscription still told the others of the stack that it names the
    // one the failed update gave it, so the old one was removed with another resource that named it too.
    @Test
    void aResourcePutBackAtItsSubscriptionNamesThatOneAgain() {
        when(sns.subscribe("t", "sqs", "replacement", REGION, Map.of())).thenReturn(subscription("arn:replacement"));
        String before = """
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "e"}
                """;
        StackResource resource = provision("AWS::SNS::Subscription", before);
        StackResource other = provision("AWS::SNS::Subscription", before);
        provisioner.provision(resource, props("""
                {"TopicArn": "t", "Protocol": "sqs", "Endpoint": "replacement"}
                """), subscriptionUpdate("arn:prior", props(before)));
        assertTrue(provisioner.rollbackUpdate(resource));

        provisioner.delete(other, REGION, List.of(resource));

        verify(sns).discardSubscription("arn:replacement", REGION);
        verify(sns, never()).discardSubscription("arn:prior", REGION);
    }

    /** The owner of the topic deleted it and its subscriptions with it: nothing is left to ask about or to remove. */
    @Test
    void deletingASubscriptionThatIsGoneAsksForNothingAndCountsItDeleted() {
        String arn = "arn:aws:sns:us-west-2:111111111111:events:1";
        doThrow(denied()).when(access).require(eq(UNSUBSCRIBE), any(), anyString());
        doThrow(new AwsException("NotFound", "Subscription does not exist.", 404))
                .when(sns).discardSubscription(arn, "us-west-2");

        provisioner.delete("AWS::SNS::Subscription", arn, REGION);

        verifyNoInteractions(access);
    }

    @Test
    void deletingASubscriptionThatIsGoneForAnotherReasonStillFails() {
        String arn = "arn:aws:sns:us-west-2:111111111111:events:1";
        doThrow(new AwsException("InternalError", "The store is down.", 500))
                .when(sns).discardSubscription(arn, "us-west-2");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SNS::Subscription", arn, REGION));

        assertEquals("InternalError", e.getErrorCode());
    }

    @Test
    void undoingAReplacementAsksToUnsubscribeTheSubscriptionItMade() {
        when(sns.subscriptionOwner(REPLACEMENT_ARN)).thenReturn(Optional.of(CALLER_ACCOUNT));
        when(sns.getSubscriptionAttributes("arn:prior", REGION))
                .thenReturn(Map.of("TopicArn", "t", "Protocol", "sqs", "Endpoint", "e"));
        when(sns.subscribe("t", "sqs", "replacement", REGION, Map.of())).thenReturn(subscription(REPLACEMENT_ARN));
        StackResource resource = existingSubscription("arn:prior");
        provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"replacement"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """)));
        doThrow(denied()).when(access).require(eq(UNSUBSCRIBE), any(), eq(REGION));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).discardSubscription(anyString(), anyString());
        reset(access);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(access).require(eq(UNSUBSCRIBE), argThat(body -> REPLACEMENT_ARN
                .equals(body.path("SubscriptionArn").asString())), eq(REGION));
        verify(sns).discardSubscription(REPLACEMENT_ARN, REGION);
    }

    /** A replacement the caller was refused made nothing, so undoing it asks for nothing and removes nothing. */
    @Test
    void undoingARefusedReplacementAsksForNothingAndRemovesNothing() {
        doThrow(denied()).when(access).require(eq(SUBSCRIBE), any(), eq(REGION));
        StackResource resource = existingSubscription("arn:prior");
        assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"replacement"}
                """), subscriptionUpdate("arn:prior", props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """))));
        reset(access);

        provisioner.rollbackUpdate(resource);

        verifyNoInteractions(access);
        verify(sns, never()).discardSubscription(anyString(), anyString());
        assertEquals("arn:prior", resource.getPhysicalId());
    }

    @Test
    void undoingARefusedCreateAsksForNothingAndRemovesNothing() {
        doThrow(denied()).when(access).require(eq(SUBSCRIBE), any(), eq(REGION));
        StackResource resource = new StackResource();
        resource.setLogicalId("Sub");
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setAttributes(new HashMap<>());
        assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"TopicArn":"t","Protocol":"sqs","Endpoint":"e"}
                """), ctx));
        reset(access);

        provisioner.rollbackUpdate(resource);

        verifyNoInteractions(access);
        verify(sns, never()).discardSubscription(anyString(), anyString());
        assertNull(resource.getPhysicalId());
    }

    private static StackResource existingSubscription(String arn) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Sub");
        resource.setResourceType("AWS::SNS::Subscription");
        resource.setPhysicalId(arn);
        resource.setAttributes(new HashMap<>(Map.of("Arn", arn)));
        return resource;
    }

    private ProvisionContext subscriptionUpdate(String arn, JsonNode priorProperties) {
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", arn, event -> { }, priorProperties);
    }

    @Test
    void topicPolicyWritesTheDocumentToEveryListedTopic() {
        StackResource r = provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a", "arn:aws:sns:us-east-1:000000000000:b"],
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                   {"Sid": "AllowPublish", "Effect": "Allow", "Principal": "*", "Action": "sns:Publish", "Resource": "*"}]}}
                """);

        // The document reaches SNS as serialized JSON, one SetTopicAttributes per topic.
        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:a"), eq("Policy"),
                contains("\"Sid\":\"AllowPublish\""), eq(REGION));
        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:b"), eq("Policy"),
                contains("\"Sid\":\"AllowPublish\""), eq(REGION));
        assertTrue(r.getPhysicalId().startsWith("topic-policy-"), r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Id"));
    }

    @Test
    void aTopicPolicyResetsTheTopicsItLeaves() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        Map<String, String> held = topicPolicyStore();
        String template = "{\"Topics\": [\"%s\"], \"PolicyDocument\": {\"Version\": \"2012-10-17\", \"Statement\": []}}";
        StackResource r = provision("AWS::SNS::TopicPolicy", template.formatted(a));
        provisioner.provision(r, props(template.formatted(b)),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId()));
        verify(sns).setTopicAttributes(a, "Policy", "", REGION);
        verify(sns, never()).setTopicAttributes(b, "Policy", "", REGION);

        provisioner.delete(r, REGION);
        verify(sns).setTopicAttributes(b, "Policy", "", REGION);
        assertEquals("", held.get(a));
        assertEquals("", held.get(b));
    }

    /**
     * An update that moves a topic from one policy resource to a new one writes the new resource first and
     * deletes the old one after, and that delete must not take the new policy off, a Deny in it too.
     */
    @Test
    void deletingATopicPolicyLeavesATopicThatNowHoldsAnotherResourcesPolicy() {
        Map<String, String> held = topicPolicyStore();
        StackResource old = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        StackResource replacement = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "DenyPublish", "Deny"));

        provisioner.delete(old, REGION, List.of(replacement));

        assertTrue(held.get(TOPIC_ARN).contains("DenyPublish"), held.get(TOPIC_ARN));
        verify(sns, never()).setTopicAttributes(TOPIC_ARN, "Policy", "", REGION);
        provisioner.delete(replacement, REGION);
        assertEquals("", held.get(TOPIC_ARN));
    }

    @Test
    void deletingATopicPolicyResetsATopicStillHoldingWhatItWrote() {
        Map<String, String> held = topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        assertTrue(held.get(TOPIC_ARN).contains("AllowPublish"), held.get(TOPIC_ARN));

        provisioner.delete(r, REGION);

        assertEquals("", held.get(TOPIC_ARN));
    }

    /** AddPermission rewrites the whole policy, so what the topic holds is no longer the text the resource wrote. */
    @Test
    void deletingATopicPolicyResetsATopicAnAddPermissionEditedMeanwhile() {
        Map<String, String> held = topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        held.put(TOPIC_ARN, held.get(TOPIC_ARN).replace("AllowPublish", "AllowPublish-and-another-statement"));

        provisioner.delete(r, REGION);

        assertEquals("", held.get(TOPIC_ARN));
    }

    // Catches: a topic that loses a policy edited by hand while the stack still has one for it.
    @Test
    void deletingATopicPolicyLeavesATopicThatWasEditedSinceWhileAPeerHasOneForIt() {
        Map<String, String> held = topicPolicyStore();
        StackResource old = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        StackResource replacement = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "DenyPublish", "Deny"));
        String edited = held.get(TOPIC_ARN).replace("DenyPublish", "DenyPublish-and-another-statement");
        held.put(TOPIC_ARN, edited);

        provisioner.delete(old, REGION, List.of(replacement));

        assertEquals(edited, held.get(TOPIC_ARN));
    }

    @Test
    void deletingATopicPolicyResetsATopicNoPeerClaims() {
        String other = "arn:aws:sns:us-east-1:000000000000:other";
        Map<String, String> held = topicPolicyStore();
        StackResource old = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        StackResource peer = provision("AWS::SNS::TopicPolicy", topicPolicy(other, "DenyPublish", "Deny"));

        provisioner.delete(old, REGION, List.of(peer));

        assertEquals("", held.get(TOPIC_ARN));
        assertTrue(held.get(other).contains("DenyPublish"), held.get(other));
    }

    /** A resource stored before claims were kept, and a peer stored like it, have nothing to compare: reset as always. */
    @Test
    void aTopicPolicyFromBeforeItsClaimsResetsItsTopicsWhateverTheyHold() {
        Map<String, String> held = topicPolicyStore();
        held.put(TOPIC_ARN, "{\"Statement\":[{\"Sid\":\"Other\"}]}");
        StackResource legacy = new StackResource();
        legacy.setLogicalId("Policy");
        legacy.setResourceType("AWS::SNS::TopicPolicy");
        legacy.setPhysicalId("topic-policy-abc12345");
        legacy.setAttributes(new HashMap<>(Map.of("__FlociTopicPolicyTopics", TOPIC_ARN)));
        StackResource legacyPeer = new StackResource();
        legacyPeer.setLogicalId("Peer");
        legacyPeer.setResourceType("AWS::SNS::TopicPolicy");
        legacyPeer.setPhysicalId("topic-policy-def67890");
        legacyPeer.setAttributes(new HashMap<>(Map.of("__FlociTopicPolicyTopics", TOPIC_ARN)));

        provisioner.delete(legacy, REGION, List.of(legacyPeer));

        assertEquals("", held.get(TOPIC_ARN));
    }

    @Test
    void aTopicLeavingAPolicyKeepsThePolicyAnotherResourceWroteToIt() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        Map<String, String> held = topicPolicyStore();
        StackResource first = provision("AWS::SNS::TopicPolicy", topicPolicy(a, "AllowPublish", "Allow"));
        StackResource second = provision("AWS::SNS::TopicPolicy", topicPolicy(a, "DenyPublish", "Deny"));
        when(engine.attributesOfOtherResources(anyString())).thenReturn(List.of(second.getAttributes()));

        provisioner.provision(first, props(topicPolicy(b, "AllowPublish", "Allow")),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", first.getPhysicalId()));

        assertTrue(held.get(a).contains("DenyPublish"), held.get(a));
        assertTrue(held.get(b).contains("AllowPublish"), held.get(b));
        verify(sns, never()).setTopicAttributes(a, "Policy", "", REGION);
    }

    @Test
    void aTopicLeavingAPolicyKeepsAnEditedPolicyWhileAnotherResourceHasOneForIt() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        Map<String, String> held = topicPolicyStore();
        StackResource first = provision("AWS::SNS::TopicPolicy", topicPolicy(a, "AllowPublish", "Allow"));
        StackResource second = provision("AWS::SNS::TopicPolicy", topicPolicy(a, "DenyPublish", "Deny"));
        String edited = held.get(a).replace("DenyPublish", "DenyPublish-and-another-statement");
        held.put(a, edited);
        when(engine.attributesOfOtherResources(anyString())).thenReturn(List.of(second.getAttributes()));

        provisioner.provision(first, props(topicPolicy(b, "AllowPublish", "Allow")),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", first.getPhysicalId()));

        assertEquals(edited, held.get(a));
    }

    /** A rolled-back update puts back the policy it had written, so what the resource wrote is that policy again. */
    @Test
    void aRolledBackTopicPolicyUpdateRestoresWhatTheResourceWrote() {
        Map<String, String> held = topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        provisioner.provision(r, props(topicPolicy(TOPIC_ARN, "DenyPublish", "Deny")),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId()));
        assertTrue(held.get(TOPIC_ARN).contains("DenyPublish"), held.get(TOPIC_ARN));

        assertTrue(provisioner.rollbackUpdate(r));
        assertTrue(held.get(TOPIC_ARN).contains("AllowPublish"), held.get(TOPIC_ARN));
        provisioner.delete(r, REGION);

        assertEquals("", held.get(TOPIC_ARN));
    }

    /**
     * An update moves a topic's policy to a new resource, which writes over the old resource's policy, and then fails.
     * The old resource was not touched by the update, so the topic has to hold its policy again.
     */
    @Test
    void anUndoneTopicPolicyCreatePutsBackThePolicyAnotherResourceHadWrittenToTheTopic() {
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        StackResource moved = topicPolicyResource("NewPolicy");
        createTopicPolicyBesides(old, topicPolicy(TOPIC_ARN, "DenyPublish", "Deny"));
        createTopicPolicyBesides(moved, topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"), old);

        UndoneCreates.undo(provisioner, moved, old);

        // Catches: a rollback of the new resource's create that resets the topic to the default policy, as the topic
        // holds what the new resource wrote, so the old resource, which the update never touched, has lost the policy
        // it wrote, a Deny in it too.
        assertTrue(held.get(TOPIC_ARN).contains("DenyPublish"), held.get(TOPIC_ARN));
    }

    @Test
    void anUndoneTopicPolicyCreateThatFailedPartwayPutsBackWhatItOverwroteAndResetsTheRest() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        String c = "arn:aws:sns:us-east-1:000000000000:c";
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        createTopicPolicyBesides(old, topicPolicyOn("DenyPublish", "Deny", a));
        doThrow(new AwsException("InternalFailure", "injected failure", 500))
                .when(sns).setTopicAttributes(eq(c), eq("Policy"), anyString(), eq(REGION));
        StackResource moved = topicPolicyResource("NewPolicy");
        assertThrows(AwsException.class,
                () -> createTopicPolicyBesides(moved, topicPolicyOn("AllowPublish", "Allow", a, b, c), old));

        UndoneCreates.undo(provisioner, moved, old);

        // Catches: a create that failed after it overwrote the other resource's policy, which neither put it back nor
        // reset the topic it wrote before the failure, because a create that fails keeps neither record.
        assertTrue(held.get(a).contains("DenyPublish"), held.get(a));
        assertEquals("", held.get(b));
    }

    @Test
    void anUndoneTopicPolicyCreateLeavesAPolicyAnotherResourceWroteAfterIt() {
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        StackResource moved = topicPolicyResource("NewPolicy");
        StackResource later = topicPolicyResource("LaterPolicy");
        createTopicPolicyBesides(old, topicPolicy(TOPIC_ARN, "DenyPublish", "Deny"));
        createTopicPolicyBesides(moved, topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"), old);
        createTopicPolicyBesides(later, topicPolicy(TOPIC_ARN, "LaterPublish", "Deny"));

        UndoneCreates.undo(provisioner, moved, old, later);

        // Catches: an undo that puts the old policy back over the one a third resource of the stack wrote to the
        // topic after the create, as the create is no longer what the topic holds.
        assertTrue(held.get(TOPIC_ARN).contains("LaterPublish"), held.get(TOPIC_ARN));
    }

    /** A second policy resource of the stack for two topics, whose create fails at the second topic. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Id\":\"by hand\"}", ""})
    void aFailedTopicPolicyCreateLeavesATopicWhatNoResourceWroteWhileThereIsAnotherForIt(String had) {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        StackResource added = topicPolicyResource("NewPolicy");
        createTopicPolicyBesides(old, topicPolicyOn("DenyPublish", "Deny", a, b));
        held.put(a, had);
        held.put(b, had);
        String before = sns.getTopicAttributes(a, REGION).get("Policy");
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(sns).setTopicAttributes(eq(b), eq("Policy"), contains("AllowPublish"), eq(REGION));

        assertThrows(AwsException.class, () ->
                createTopicPolicyBesides(added, topicPolicyOn("AllowPublish", "Allow", a, b), old));
        assertTrue(held.get(a).contains("AllowPublish"), held.get(a));
        UndoneCreates.undo(provisioner, added, old);

        // Catches: the policy of the failed create left on the topic, as the old resource has one for it.
        assertEquals(before, held.get(a));
        assertEquals(had, held.get(b));
    }

    @Test
    void anUndoneTopicPolicyCreateThatCannotPutAPolicyBackKeepsItForARetry() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:000000000000:b";
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        StackResource moved = topicPolicyResource("NewPolicy");
        createTopicPolicyBesides(old, topicPolicyOn("DenyPublish", "Deny", a, b));
        String oldPolicy = held.get(a);
        createTopicPolicyBesides(moved, topicPolicyOn("AllowPublish", "Allow", a, b), old);
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(sns).setTopicAttributes(a, "Policy", oldPolicy, REGION);

        AwsException failure = assertThrows(AwsException.class, () -> UndoneCreates.undo(provisioner, moved, old));
        storeTopicPolicies(held);
        UndoneCreates.undo(provisioner, moved, old);

        // Catches: an undo that stopped at the first topic it could not restore and then forgot what the create had
        // overwritten, so the retry reset the topic instead.
        assertEquals("AccessDenied", failure.getErrorCode());
        assertEquals(oldPolicy, held.get(a));
        assertEquals(oldPolicy, held.get(b));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFinishedUpdateDoesNotKeepWhatATopicPolicyCreateOverwrote(boolean committed) {
        Map<String, String> held = topicPolicyStore();
        StackResource old = topicPolicyResource("OldPolicy");
        StackResource moved = topicPolicyResource("NewPolicy");
        createTopicPolicyBesides(old, topicPolicy(TOPIC_ARN, "DenyPublish", "Deny"));
        createTopicPolicyBesides(moved, topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"), old);
        if (committed) {
            provisioner.completeUpdate(moved);
        } else {
            provisioner.clearUpdate(moved);
        }

        // Catches: a resource that keeps the old policy of a finished update, which a later undo would put back over
        // the policy the stack has now.
        assertFalse(provisioner.undoTakeover(moved, REGION));
        assertTrue(held.get(TOPIC_ARN).contains("AllowPublish"), held.get(TOPIC_ARN));
    }

    /** A topic is any account's, so the right to set its policy is asked for each one before any is read or written. */
    @Test
    void aTopicPolicyAsksForEveryListedTopicBeforeAnyIsWritten() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:111111111111:b";
        provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["%s", "%s"], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """.formatted(a, b));

        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(access, sns);
        order.verify(access, times(2)).require(eq(SET_TOPIC_ATTRIBUTES), asked.capture(), eq(REGION));
        order.verify(sns).setTopicAttributes(eq(a), eq("Policy"), anyString(), eq(REGION));
        order.verify(sns).setTopicAttributes(eq(b), eq("Policy"), anyString(), eq(REGION));
        assertEquals(a, asked.getAllValues().get(0).path("TopicArn").asString());
        assertEquals(b, asked.getAllValues().get(1).path("TopicArn").asString());
        assertEquals("Policy", asked.getAllValues().get(1).path("AttributeName").asString());
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[]}",
                asked.getAllValues().get(1).path("AttributeValue").asString());
    }

    @Test
    void aTopicPolicyWritesNoTopicWhenOneOfThemIsRefused() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:111111111111:b";
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), policyOf(b), eq(REGION));

        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["%s", "%s"], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """.formatted(a, b)));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(sns, never()).setTopicAttributes(anyString(), anyString(), anyString(), anyString());
        verify(sns, never()).getTopicAttributes(anyString(), anyString());
    }

    @Test
    void anUpdateAsksForTheTopicsItAddsAndTheOnesItDropsBeforeItReadsOrWritesAny() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:111111111111:b";
        String template = "{\"Topics\": [\"%s\"], \"PolicyDocument\": {\"Version\": \"2012-10-17\", \"Statement\": []}}";
        StackResource r = provision("AWS::SNS::TopicPolicy", template.formatted(a));
        clearInvocations(sns);
        when(sns.topicExists(a, REGION)).thenReturn(true);
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), resetOf(a), eq(REGION));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props(template.formatted(b)),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId())));

        assertEquals("AccessDenied", e.getErrorCode());
        verify(access).require(eq(SET_TOPIC_ATTRIBUTES), policyOf(b), eq(REGION));
        verify(sns).topicExists(a, REGION);
        verifyNoMoreInteractions(sns);
    }

    /** The owner deleted a topic the update drops: there is no policy to reset, so the update asks nothing for it. */
    @Test
    void anUpdateThatDropsATopicThatIsGoneAsksNothingForItAndStillAsksForTheOthers() {
        String a = "arn:aws:sns:us-east-1:000000000000:a";
        String b = "arn:aws:sns:us-east-1:111111111111:b";
        String template = "{\"Topics\": [\"%s\"], "
                + "\"PolicyDocument\": {\"Version\": \"2012-10-17\", \"Statement\": []}}";
        topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", template.formatted(a));
        when(sns.topicExists(a, REGION)).thenReturn(false);
        when(sns.getTopicAttributes(a, REGION)).thenThrow(new AwsException("NotFound", "Topic does not exist.", 404));
        reset(access);
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), resetOf(a), eq(REGION));

        provisioner.provision(r, props(template.formatted(b)),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId()));

        verify(access).require(eq(SET_TOPIC_ATTRIBUTES), policyOf(b), eq(REGION));
        verifyNoMoreInteractions(access);
        verify(sns).setTopicAttributes(eq(b), eq("Policy"), anyString(), eq(REGION));
    }

    @Test
    void deletingATopicPolicyAsksBeforeItResetsAnyTopic() {
        Map<String, String> held = topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), resetOf(TOPIC_ARN), eq(REGION));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete(r, REGION));

        assertEquals("AccessDenied", e.getErrorCode());
        assertTrue(held.get(TOPIC_ARN).contains("AllowPublish"), held.get(TOPIC_ARN));
        verify(sns, never()).setTopicAttributes(TOPIC_ARN, "Policy", "", REGION);
    }

    /** A topic its owner deleted holds no policy: the stack's delete asks for nothing and the policy counts as gone. */
    @Test
    void deletingATopicPolicyOfATopicThatIsGoneAsksForNothing() {
        topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(false);
        reset(access);
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), any(), anyString());
        doThrow(new AwsException("NotFound", "Topic does not exist.", 404))
                .when(sns).setTopicAttributes(TOPIC_ARN, "Policy", "", REGION);

        provisioner.delete(r, REGION);

        verifyNoInteractions(access);
    }

    @Test
    void aTopicPolicyOfATopicThatIsGoneIsRolledBackWithoutAsking() {
        topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        provisioner.provision(r, props(topicPolicy(TOPIC_ARN, "DenyPublish", "Deny")),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId()));
        when(sns.topicExists(TOPIC_ARN, REGION)).thenReturn(false);
        reset(access);
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), any(), anyString());

        provisioner.rollbackUpdate(r);

        verifyNoInteractions(access);
    }

    @Test
    void aTopicPolicyUpdateIsRolledBackOnlyWhereTheRestoreIsAllowed() {
        Map<String, String> held = topicPolicyStore();
        StackResource r = provision("AWS::SNS::TopicPolicy", topicPolicy(TOPIC_ARN, "AllowPublish", "Allow"));
        provisioner.provision(r, props(topicPolicy(TOPIC_ARN, "DenyPublish", "Deny")),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", r.getPhysicalId()));
        doThrow(denied()).when(access).require(eq(SET_TOPIC_ATTRIBUTES), policyOf(TOPIC_ARN), eq(REGION));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("AccessDenied", e.getErrorCode());
        assertTrue(held.get(TOPIC_ARN).contains("DenyPublish"), held.get(TOPIC_ARN));
        reset(access);
        assertTrue(provisioner.rollbackUpdate(r));
        assertTrue(held.get(TOPIC_ARN).contains("AllowPublish"), held.get(TOPIC_ARN));
    }

    private static AwsException denied() {
        return new AwsException("AccessDenied", "User is not authorized to perform: sns:SetTopicAttributes", 403);
    }

    /** The request that sets the policy of {@code topic}, to anything. */
    private static JsonNode policyOf(String topic) {
        return argThat(body -> topic.equals(body.path("TopicArn").asString()));
    }

    /** The request that gives {@code topic} the default policy back. */
    private static JsonNode resetOf(String topic) {
        return argThat(body -> topic.equals(body.path("TopicArn").asString())
                && "".equals(body.path("AttributeValue").asString()));
    }

    /** SetTopicAttributes stores a policy, an empty one the reset, and GetTopicAttributes gives back what is stored. */
    private Map<String, String> topicPolicyStore() {
        Map<String, String> held = new HashMap<>();
        when(sns.topicExists(anyString(), eq(REGION))).thenReturn(true);
        storeTopicPolicies(held);
        when(sns.getTopicAttributes(anyString(), eq(REGION))).thenAnswer(i -> {
            String stored = held.get(i.<String>getArgument(0));
            return Map.of("Policy", stored == null || stored.isEmpty() ? "{\"Id\":\"__default_policy_ID\"}" : stored);
        });
        return held;
    }

    /** SetTopicAttributes stores the policy in {@code held}, over any failure stubbed on it before. */
    private void storeTopicPolicies(Map<String, String> held) {
        doAnswer(i -> {
            held.put(i.getArgument(0), i.getArgument(2));
            return null;
        }).when(sns).setTopicAttributes(anyString(), eq("Policy"), anyString(), eq(REGION));
    }

    private static StackResource topicPolicyResource(String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType("AWS::SNS::TopicPolicy");
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** Creates the policy resource while {@code peers} are the other resources of the stack, then stops listing them. */
    private void createTopicPolicyBesides(StackResource r, String json, StackResource... peers) {
        when(engine.attributesOfOtherResources(anyString()))
                .thenReturn(Arrays.stream(peers).map(StackResource::getAttributes).toList());
        try {
            provisioner.provision(r, props(json), ctx);
        } finally {
            when(engine.attributesOfOtherResources(anyString())).thenReturn(List.of());
        }
    }

    private static String topicPolicyOn(String sid, String effect, String... topics) {
        String arns = Arrays.stream(topics).map(topic -> "\"" + topic + "\"").collect(Collectors.joining(", "));
        return """
                {"Topics": [%s], "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Sid": "%s", "Effect": "%s", "Principal": "*", "Action": "sns:Publish", "Resource": "*"}]}}
                """.formatted(arns, sid, effect);
    }

    private static String topicPolicy(String topic, String sid, String effect) {
        return """
                {"Topics": ["%s"], "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Sid": "%s", "Effect": "%s", "Principal": "*", "Action": "sns:Publish", "Resource": "%s"}]}}
                """.formatted(topic, sid, effect, topic);
    }

    @Test
    void topicPolicyKeepsItsPhysicalIdAcrossUpdates() {
        StackResource r = new StackResource();
        r.setLogicalId("Policy");
        r.setResourceType("AWS::SNS::TopicPolicy");
        r.setPhysicalId("topic-policy-abc12345");
        r.setAttributes(new HashMap<>(Map.of("Id", "topic-policy-abc12345")));
        ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack", "topic-policy-abc12345");

        provisioner.provision(r, props("""
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a"], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), update);

        verify(sns).setTopicAttributes(eq("arn:aws:sns:us-east-1:000000000000:a"), eq("Policy"), anyString(), eq(REGION));
        assertEquals("topic-policy-abc12345", r.getPhysicalId());
        assertEquals("topic-policy-abc12345", r.getAttributes().get("Id"));
    }

    @Test
    void topicPolicyWithoutTopicsIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::TopicPolicy", """
                {"Topics": [], "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """));

        assertEquals("ValidationError", e.getErrorCode());
        verify(sns, never()).setTopicAttributes(any(), any(), any(), any());
    }

    @Test
    void topicPolicyWithoutADocumentIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("AWS::SNS::TopicPolicy", """
                {"Topics": ["arn:aws:sns:us-east-1:000000000000:a"]}
                """));

        assertEquals("ValidationError", e.getErrorCode());
        verify(sns, never()).setTopicAttributes(any(), any(), any(), any());
    }

    @Test
    void deleteRoutesEachTypeToItsOwnCall() {
        provisioner.delete("AWS::SNS::Topic", TOPIC_ARN, REGION);
        verify(sns).deleteTopic(TOPIC_ARN, REGION);

        provisioner.delete("AWS::SNS::Subscription", "arn:sub", REGION);
        verify(sns).discardSubscription("arn:sub", REGION);

        // A topic policy has no entity of its own, so its delete touches nothing.
        provisioner.delete("AWS::SNS::TopicPolicy", "topic-policy-abc12345", REGION);
        verifyNoMoreInteractions(sns);
    }

    /**
     * A replacing update that a later resource fails points the topic back to the old ARN with the old
     * inline-subscription marker, and deletes the new topic only when this update created it.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            unnamed topic turning FIFO | my-stack-Topic-abc123 | {"FifoTopic": false, "Subscription": [SUB]} | {"FifoTopic": true, "Subscription": [SUB]}
            another name | old | {"TopicName": "old", "Subscription": [SUB]} | {"TopicName": "new", "Subscription": [SUB]}
            """)
    void aRolledBackTopicReplacementRestoresTheOldTopicAndDeletesOnlyWhatItCreated(
            String label, String priorName, String priorJson, String newJson) {
        String oldArn = "arn:aws:sns:us-east-1:000000000000:" + priorName;
        String newArn = "arn:aws:sns:us-east-1:000000000000:replacement";
        String marker = "__FlociInlineSubscription:arn:old-sub";
        String sub = "{\"Protocol\": \"lambda\", \"Endpoint\": \"arn:lambda\"}";
        StackResource r = new StackResource();
        r.setLogicalId("Topic");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(oldArn);
        r.setAttributes(new HashMap<>(Map.of("TopicName", priorName, "TopicArn", oldArn, "Arn", oldArn,
                marker, "true")));
        doReturn(new SnsService.TopicCreation(topic(newArn), true))
                .when(sns).createTopicWithStatus(anyString(), anyMap(), anyMap(), eq(REGION));
        doReturn(subscription("arn:new-sub")).when(sns).subscribe(eq(newArn), anyString(), anyString(),
                eq(REGION), anyMap());
        ProvisionContext update = new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                oldArn, e -> { }, props(priorJson.replace("SUB", sub)));

        provisioner.provision(r, props(newJson.replace("SUB", sub)), update);
        assertEquals(newArn, r.getPhysicalId(), label);
        assertTrue(provisioner.rollbackUpdate(r), label);

        assertEquals(oldArn, r.getPhysicalId(), label);
        assertEquals(priorName, r.getAttributes().get("TopicName"), label);
        assertEquals("true", r.getAttributes().get(marker), label);
        verify(sns).deleteTopic(newArn, REGION);
        verify(sns).deleteTopic(anyString(), eq(REGION));
    }
}
