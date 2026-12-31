package io.floci.aws.services.sns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.cloudformation.provisioners.SnsCfnProvisioner;
import io.floci.aws.services.sns.model.ArchivedMessage;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** A stack's update of a topic against the topic and its archived messages themselves. */
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class SnsCfnServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SEVEN_DAYS = "{\"MessageRetentionPeriod\":\"7\"}";
    private static final String TOPIC = """
            {"TopicName": "orders.fifo", "FifoTopic": true%s}""";
    private static final String TAG = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]";

    private final InMemoryStorage<String, ArchivedMessage> archived = new InMemoryStorage<>();
    private final SnsMessageArchive archive = new SnsMessageArchive(archived, (topic, key) -> Optional.empty());
    private Runnable beforeTags = () -> { };
    private SnsService sns;
    private Topic topic;
    private String topicArn;

    @BeforeEach
    void aTopicWithAnArchivedMessage() {
        EmulatorConfig config = new SmallRyeConfigBuilder().withMapping(EmulatorConfig.class).build()
                .getConfigMapping(EmulatorConfig.class);
        sns = new SnsService(new InMemoryStorageFactory(ACCOUNT), config, new RegionResolver(REGION, ACCOUNT), null,
                null, null, MAPPER, null, archive, allowServiceCalls(), AllowingAuthorizers::allowQueueKeys) {
            @Override
            public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
                beforeTags.run();
                super.tagResource(resourceArn, tags, region);
            }
        };
        topic = sns.createTopic("orders.fifo", Map.of("FifoTopic", "true", "ArchivePolicy", SEVEN_DAYS), Map.of(),
                REGION);
        topicArn = topic.getTopicArn();
        publish("kept");
    }

    /** No rollback returns the messages of an archive that has ended. */
    @ParameterizedTest
    @ValueSource(strings = {"", ", \"ArchivePolicy\": {}"})
    void anUpdateWithARefusedTagHasDeletedNoArchivedMessage(String archivePolicy) {
        giveAllTheTagsATopicTakes();

        assertRefusedUpdateKeepsTheMessages(archivePolicy + TAG, "TagLimitExceeded",
                "Can't add more than 50 tags to a topic.");
    }

    /** With each message published, those older than the period go. */
    @Test
    void anUpdateToFewerDaysWithARefusedTagHasDeletedNoArchivedMessage() {
        Instant threeDaysAgo = Instant.now().minus(Duration.ofDays(3));
        topic.setArchivedSince(threeDaysAgo.minusSeconds(1));
        archive.add(topic, new ArchivedMessage(topicArn, "id", threeDaysAgo, "older", null, null, Map.of(), "group",
                "older", null, null), threeDaysAgo);
        giveAllTheTagsATopicTakes();
        beforeTags = () -> publish("meanwhile");

        assertRefused("TagLimitExceeded", "Can't add more than 50 tags to a topic.",
                () -> update(", \"ArchivePolicy\": {\"MessageRetentionPeriod\": \"1\"}" + TAG));

        assertEquals(Set.of("older", "kept", "meanwhile"), Set.copyOf(messages()));
        assertEquals(SEVEN_DAYS, archivePolicy());
    }

    @Test
    void anUpdateWithARefusedSubscriptionHasDeletedNoArchivedMessage() {
        assertRefusedUpdateKeepsTheMessages("""
                        , "Subscription": [{"Protocol": "https", "Endpoint": "http://example.com"}]""",
                "InvalidParameter", "Invalid parameter: Endpoint scheme does not match protocol 'https'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", \"ArchivePolicy\": {}"})
    void anUpdateThatEndsTheArchiveDeletesItsMessages(String archivePolicy) {
        update(archivePolicy + TAG);

        assertEquals(List.of(), messages());
        assertNull(archivePolicy());
    }

    private void publish(String message) {
        sns.publish(topicArn, null, null, message, null, null, "group", message, REGION);
    }

    private void giveAllTheTagsATopicTakes() {
        sns.tagResource(topicArn, IntStream.range(0, 50).boxed()
                .collect(Collectors.toMap(number -> "own-" + number, number -> "")), REGION);
    }

    private void assertRefusedUpdateKeepsTheMessages(String properties, String code, String message) {
        assertRefused(code, message, () -> update(properties));

        assertEquals(List.of("kept"), messages());
        assertEquals(SEVEN_DAYS, archivePolicy());
    }

    private void update(String properties) {
        StackResource r = new StackResource();
        r.setLogicalId("Orders");
        r.setResourceType("AWS::SNS::Topic");
        r.setPhysicalId(topicArn);
        r.setAttributes(new HashMap<>(Map.of("TopicName", "orders.fifo")));
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolveJsonAttribute(any())).thenAnswer(call -> call.<JsonNode>getArgument(0).toString());
        ProvisionContext ctx = new ProvisionContext(engine, REGION, ACCOUNT, "my-stack", topicArn, event -> { },
                MAPPER.readTree(TOPIC.formatted(", \"ArchivePolicy\": " + SEVEN_DAYS)));

        new SnsCfnProvisioner(sns, CfnResourceAccesses.unchecked())
                .provision(r, MAPPER.readTree(TOPIC.formatted(properties)), ctx);
    }

    private List<String> messages() {
        return archived.scan(key -> true).stream().map(ArchivedMessage::message).toList();
    }

    private String archivePolicy() {
        return sns.getTopicAttributes(topicArn, REGION).get("ArchivePolicy");
    }
}
