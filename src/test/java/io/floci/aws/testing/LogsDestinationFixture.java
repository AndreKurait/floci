package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.Record;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A sender's log group {@link #GROUP} in {@code us-east-1}, and in a recipient's account the stream in
 * {@code us-west-2} that a logical destination writes to as the role {@link #roleArn}.
 */
public final class LogsDestinationFixture {
    public static final Region TARGET_REGION = Region.US_WEST_2;
    public static final String GROUP = "/example/source";
    public static final String STREAM = "delivery";
    private static final String ROLE = "delivery";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    public final CloudWatchLogsClient sender;
    public final CloudWatchLogsClient receiver;
    public final KinesisClient kinesis;
    public final String roleArn;
    public final String targetArn;
    private final IamClient iam;
    private final TestAccount source;
    private final TestAccount recipient;

    public LogsDestinationFixture(TestAccount source, TestAccount recipient) {
        this.source = source;
        this.recipient = recipient;
        sender = source.client(CloudWatchLogsClient.builder());
        receiver = recipient.client(CloudWatchLogsClient.builder());
        kinesis = recipient.client(KinesisClient.builder(), TARGET_REGION);
        iam = recipient.client(IamClient.builder());
        roleArn = iam.createRole(request -> request.roleName(ROLE)
                .assumeRolePolicyDocument(trust(source.id(), recipient.id()))).role().arn();
        targetArn = "arn:aws:kinesis:us-west-2:" + recipient.id() + ":stream/" + STREAM;
        roleMayWriteTo(targetArn);
        kinesis.createStream(request -> request.streamName(STREAM).shardCount(1));
        sender.createLogGroup(request -> request.logGroupName(GROUP));
        sender.createLogStream(request -> request.logGroupName(GROUP).logStreamName("source"));
    }

    /** Lets CloudWatch Logs assume the role for these accounts alone. */
    public void roleTrusts(String... accounts) {
        iam.updateAssumeRolePolicy(request -> request.roleName(ROLE).policyDocument(trust(accounts)));
    }

    private static String trust(String... accounts) {
        String ids = Arrays.stream(accounts).map(account -> "\"" + account + "\"").collect(Collectors.joining(","));
        String arns = Arrays.stream(accounts).map(account -> "\"arn:aws:logs:us-east-1:" + account + ":*\"")
                .collect(Collectors.joining(","));
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"logs.amazonaws.com"},
                "Action":"sts:AssumeRole","Condition":{"StringEquals":{"aws:SourceAccount":[%s]},
                "ArnLike":{"aws:SourceArn":[%s]}}}]}
                """.formatted(ids, arns);
    }

    /** The role may write to this stream alone. */
    public void roleMayWriteTo(String streamArn) {
        iam.putRolePolicy(request -> request.roleName(ROLE).policyName("delivery")
                .policyDocument(IamTestPolicies.allow("\"kinesis:PutRecord\"", streamArn)));
    }

    /** Puts the recipient's destination of this name, and returns its ARN. */
    public String putDestination(String name) {
        return receiver.putDestination(request -> request.destinationName(name).targetArn(targetArn)
                .roleArn(roleArn)).destination().arn();
    }

    /** Lets this account alone subscribe to the destination. */
    public void grant(String destinationArn, String account) {
        receiver.putDestinationPolicy(request -> request
                .destinationName(destinationArn.substring(destinationArn.lastIndexOf(':') + 1)).accessPolicy("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                        "Action":"logs:PutSubscriptionFilter","Resource":"%s"}]}
                        """.formatted(account, destinationArn)));
    }

    /** The subscription filters of the log group. */
    public List<SubscriptionFilter> filters() {
        return sender.describeSubscriptionFilters(request -> request.logGroupName(GROUP)).subscriptionFilters();
    }

    /** Writes the messages to the log group in one call. */
    public void emit(String... messages) {
        long now = System.currentTimeMillis();
        sender.putLogEvents(request -> request.logGroupName(GROUP).logStreamName("source")
                .logEvents(Arrays.stream(messages)
                        .map(message -> InputLogEvent.builder().timestamp(now).message(message).build()).toList()));
    }

    /** Everything the recipient's stream has received. */
    public List<JsonNode> records() {
        String shard = kinesis.describeStream(request -> request.streamName(STREAM))
                .streamDescription().shards().getFirst().shardId();
        String iterator = kinesis.getShardIterator(request -> request.streamName(STREAM).shardId(shard)
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
        List<JsonNode> decoded = new ArrayList<>();
        for (Record record : kinesis.getRecords(request -> request.shardIterator(iterator).limit(1000)).records()) {
            try {
                decoded.add(MAPPER.readTree(GzipFixtures.gunzip(record.data().asByteArray())));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
        return decoded;
    }

    /** What the stream has received is the message CloudWatch Logs tries a new destination with. */
    public void assertOnlyTheControlMessage() {
        List<JsonNode> records = records();
        assertEquals(1, records.size());
        assertEquals("CONTROL_MESSAGE", records.getFirst().path("messageType").asString());
        assertEquals(recipient.id(), records.getFirst().path("owner").asString());
    }

    /** The record is the sender's, by the filter {@code filter}, and has this message alone. */
    public void assertDelivered(String message, JsonNode record) {
        assertEquals("DATA_MESSAGE", record.path("messageType").asString());
        assertEquals(source.id(), record.path("owner").asString());
        assertEquals(GROUP, record.path("logGroup").asString());
        assertEquals("source", record.path("logStream").asString());
        assertEquals(List.of("filter"), MAPPER.convertValue(record.path("subscriptionFilters"), List.class));
        assertEquals(1, record.path("logEvents").size());
        JsonNode event = record.path("logEvents").get(0);
        assertEquals(message, event.path("message").asString());
        assertFalse(event.path("id").asString().isBlank());
        assertTrue(event.path("timestamp").asLong() > 0);
    }
}
