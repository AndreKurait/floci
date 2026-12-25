package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StubbedMocks;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourcePosition;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, an event source mapping reads its queue or stream only as an execution role that Lambda may
 * assume and that may read it: when the mapping is created, and at each poll, as the role can lose the permission
 * later. A stream of another account needs that account's permission too, in the stream's own policy.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventSourceMappingRoleReadIntegrationTest {

    private static final String ACCOUNT = "585858585859";
    private static final String OTHER_ACCOUNT = "585858585860";
    private static final Region REGION = Region.US_EAST_1;
    private static final String EC2_TRUST = IamTestPolicies.LAMBDA_TRUST_POLICY
            .replace("lambda.amazonaws.com", "ec2.amazonaws.com");

    /** Each source a mapping polls, with the actions its function's role needs to read it. */
    enum Source {
        QUEUE("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueAttributes"),
        STREAM("kinesis:DescribeStream", "kinesis:GetRecords", "kinesis:GetShardIterator", "kinesis:ListShards"),
        STREAM_CONSUMER("kinesis:SubscribeToShard", "kinesis:DescribeStream", "kinesis:GetRecords",
                "kinesis:GetShardIterator", "kinesis:ListShards"),
        TABLE_STREAM("dynamodb:DescribeStream", "dynamodb:GetRecords", "dynamodb:GetShardIterator");

        private final List<String> actions;

        Source(String... actions) {
            this.actions = List.of(actions);
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    SqsEventSourcePoller queues;

    @Inject
    KinesisEventSourcePoller streams;

    @Inject
    DynamoDbStreamsEventSourcePoller tableStreams;

    @Inject
    EsmStore mappings;

    @InjectSpy
    LambdaExecutorService executor;

    @InjectSpy
    EventSourceReadAccess access;

    private final String name = uniqueName("esm-read");
    private String role;
    private IamClient iam;
    private LambdaClient lambda;

    @BeforeEach
    void createFunction() {
        executor = StubbedMocks.installSpy(LambdaExecutorService.class, executor, spy ->
                doReturn(new InvokeResult()).when(spy).invoke(any(), any(byte[].class), any(InvocationType.class)));
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name,
                IamTestPolicies.LAMBDA_TRUST_POLICY, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        iam = client(IamClient.builder(), ACCOUNT);
        lambda = client(LambdaClient.builder(), ACCOUNT);
        lambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';")))));
        cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(name)));
    }

    @ParameterizedTest
    @EnumSource(value = Source.class, names = "QUEUE", mode = EnumSource.Mode.EXCLUDE)
    void aStreamIsMappedOnlyToARoleThatMayReadIt(Source source) {
        String arn = sourceIn(ACCOUNT, source, "own");
        String named = source == Source.TABLE_STREAM ? "and ListStreams Actions on your stream in IAM."
                : "DescribeStreamSummary, ListShards, and ListStreams Actions on your stream.";

        for (String missing : source.actions) {
            allow(arn, source.actions.stream().filter(action -> !action.equals(missing)));

            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> map(arn), missing);
            assertEquals(400, refused.statusCode());
            assertEquals("Cannot access stream " + arn + ". Please ensure the role can perform the GetRecords, "
                    + "GetShardIterator, DescribeStream, " + named, refused.awsErrorDetails().errorMessage());
        }

        allow(arn, source.actions.stream());
        assertNotNull(map(arn));
    }

    @ParameterizedTest
    @EnumSource
    void aSourceIsMappedOnlyToARoleLambdaMayAssume(Source source) {
        String arn = sourceIn(ACCOUNT, source, "own");
        allow(arn, source.actions.stream());
        trust(EC2_TRUST);

        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class, () -> map(arn));

        assertEquals("The role defined for the function cannot be assumed by Lambda.",
                refused.awsErrorDetails().errorMessage());
    }

    @ParameterizedTest
    @EnumSource
    void aPollReadsOnlyWhileTheRoleMayReadTheSource(Source source) throws Exception {
        String arn = sourceIn(ACCOUNT, source, "own");
        allow(arn, source.actions.stream());
        EventSourceMapping mapping = map(arn);

        for (String missing : source.actions) {
            allow(arn, source.actions.stream().filter(action -> !action.equals(missing)));
            poll(source, mapping);
            assertEquals(List.of(), delivered(), missing);
        }
        allow(arn, source.actions.stream());
        trust(EC2_TRUST);
        poll(source, mapping);
        assertEquals(List.of(), delivered(), "without Lambda's trust");

        trust(IamTestPolicies.LAMBDA_TRUST_POLICY);
        poll(source, mapping);
        assertEquals(1, delivered().size());
        assertTrue(delivered().getFirst().contains(carried(source, "own")), delivered().getFirst());
    }

    @ParameterizedTest
    @EnumSource
    void whyASourceMayNotBeReadIsLoggedOnceUntilThatChanges(Source source) {
        String arn = sourceIn(ACCOUNT, source, "own");
        allow(arn, source.actions.stream());
        EventSourceMapping mapping = map(arn);

        allow(arn, Stream.of("logs:PutLogEvents"));
        String nothingAllowed = loggedOnceIn(3, source, mapping);
        String lacked = source.actions.stream().filter(nothingAllowed::contains).findFirst().orElseThrow();
        allow(arn, Stream.of(lacked));
        String nextLacked = loggedOnceIn(3, source, mapping);
        assertNotEquals(nothingAllowed, nextLacked);

        allow(arn, source.actions.stream());
        assertEquals(List.of(), logged(1, source, mapping));
        allow(arn, Stream.of(lacked));
        assertEquals(nextLacked, loggedOnceIn(2, source, mapping));
        stop(source, mapping);
        assertEquals(nextLacked, loggedOnceIn(2, source, mapping));
    }

    /** A check that cannot be made for a moment skips that poll alone. */
    @ParameterizedTest
    @EnumSource
    void aPollWhoseRoleCannotBeCheckedReadsNothingAndTheNextOneReads(Source source) throws Exception {
        String arn = sourceIn(ACCOUNT, source, "own");
        allow(arn, source.actions.stream());
        EventSourceMapping mapping = map(arn);
        access = StubbedMocks.installSpy(EventSourceReadAccess.class, access, spy ->
                doThrow(new IllegalStateException("the roles cannot be read")).doCallRealMethod()
                        .when(spy).readRefusal(any(), any()));

        poll(source, mapping);
        assertEquals(List.of(), delivered());
        assertTrue(mappings.getForAccount(ACCOUNT, mapping.getUuid()).orElseThrow().isEnabled());

        poll(source, mapping);
        assertEquals(1, delivered().size());
    }

    @ParameterizedTest
    @EnumSource
    void aSourceOfAnotherAccountIsReadThereAndOnlyWithItsPermission(Source source) throws Exception {
        sourceIn(ACCOUNT, source, "own");
        String arn = sourceIn(OTHER_ACCOUNT, source, "theirs");
        allow(arn, source.actions.stream());
        assertThrows(InvalidParameterValueException.class, () -> map(arn));
        share(source, arn);
        EventSourceMapping mapping = map(arn);

        allow(arn, Stream.of("logs:PutLogEvents"));
        poll(source, mapping);
        assertEquals(List.of(), delivered());

        allow(arn, source.actions.stream());
        poll(source, mapping);
        assertEquals(1, delivered().size());
        assertTrue(delivered().getFirst().contains(carried(source, "theirs")), delivered().getFirst());
    }

    /** Of a mapping that delivers, AWS's evaluation suite records the Deny for everyone and the one naming the role. */
    @Test
    void aDenyOfTheQueuesPolicyStopsAPollUnlessItOnlyNamesTheRole() throws Exception {
        String arn = sourceIn(ACCOUNT, Source.QUEUE, "own");
        allow(arn, Source.QUEUE.actions.stream());
        EventSourceMapping mapping = map(arn);

        for (String denied : List.of("*", "arn:aws:iam::" + ACCOUNT + ":root")) {
            putQueuePolicy(ACCOUNT, denyingReceive(denied, arn));
            poll(Source.QUEUE, mapping);
            assertEquals(List.of(), delivered(), denied);
        }

        putQueuePolicy(ACCOUNT, denyingReceive(role, arn));
        poll(Source.QUEUE, mapping);
        assertEquals(1, delivered().size());
    }

    private static String denyingReceive(String principal, String queueArn) {
        return policyOf("""
                {"Effect":"Deny","Principal":{"AWS":"%s"},"Action":"sqs:ReceiveMessage","Resource":"%s"}"""
                .formatted(principal, queueArn));
    }

    private void putQueuePolicy(String account, String policy) {
        SqsClient sqs = client(SqsClient.builder(), account);
        sqs.setQueueAttributes(r -> r.queueUrl(sqs.getQueueUrl(q -> q.queueName(name)).queueUrl())
                .attributes(Map.of(QueueAttributeName.POLICY, policy)));
    }

    @ParameterizedTest
    @EnumSource
    void aDenyOfTheSourceHoldsHoweverItsArnIsSpelled(Source source) {
        String arn = sourceIn(ACCOUNT, source, "own");
        putPolicy(statement("Allow", "*", "*") + "," + statement("Deny", "*", arn));

        for (String spelled : List.of(arn, arn.replace("arn:aws:", "arn:aws-cn:"),
                arn.replace(":" + ACCOUNT + ":", "::"))) {
            assertThrows(InvalidParameterValueException.class, () -> map(spelled), spelled);
        }
    }

    /** A disabled mapping of {@code arn} to the function, which only {@link #poll} polls, as if it were enabled. */
    private EventSourceMapping map(String arn) {
        String uuid = lambda.createEventSourceMapping(r -> {
            r.functionName(name).eventSourceArn(arn).enabled(false);
            if (!arn.contains(":sqs:")) {
                r.startingPosition(EventSourcePosition.TRIM_HORIZON);
            }
        }).uuid();
        cleanup.register(() -> lambda.deleteEventSourceMapping(r -> r.uuid(uuid)));
        EventSourceMapping mapping = mappings.getForAccount(ACCOUNT, uuid).orElseThrow();
        mapping.setEnabled(true);
        mappings.saveForAccount(ACCOUNT, mapping);
        return mapping;
    }

    /** Polls the mapping once and waits until the poll is done. */
    private void poll(Source source, EventSourceMapping mapping) throws Exception {
        switch (source) {
            case QUEUE -> queues.pollAndInvoke(mapping).get(30, TimeUnit.SECONDS);
            case STREAM, STREAM_CONSUMER -> {
                streams.pollAndInvoke(mapping);
                await().until(() -> !ClientProxy.unwrap(streams).activePolls.containsKey(mapping.getUuid()));
            }
            case TABLE_STREAM -> {
                tableStreams.pollAndInvoke(mapping);
                await().until(() -> !ClientProxy.unwrap(tableStreams).activePolls.containsKey(mapping.getUuid()));
            }
        }
    }

    private void stop(Source source, EventSourceMapping mapping) {
        switch (source) {
            case QUEUE -> queues.stopPolling(mapping.getUuid());
            case STREAM, STREAM_CONSUMER -> streams.stopPolling(mapping.getUuid());
            case TABLE_STREAM -> tableStreams.stopPolling(mapping.getUuid());
        }
    }

    private String loggedOnceIn(int polls, Source source, EventSourceMapping mapping) {
        List<String> warnings = logged(polls, source, mapping);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("may not read " + mapping.getEventSourceArn()), warnings.getFirst());
        return warnings.getFirst();
    }

    /** What {@code polls} polls of the mapping log about its role. */
    private List<String> logged(int polls, Source source, EventSourceMapping mapping) {
        return LogCapture.formatted(UnreadableSourceWarnings.class, () -> {
            for (int i = 0; i < polls; i++) {
                assertDoesNotThrow(() -> poll(source, mapping));
            }
        }).stream().filter(warning -> warning.contains(mapping.getUuid())).toList();
    }

    /** The events the function has been invoked with. */
    private List<String> delivered() {
        ArgumentCaptor<byte[]> events = ArgumentCaptor.forClass(byte[].class);
        verify(executor, atLeast(0)).invoke(any(), events.capture(), any(InvocationType.class));
        return events.getAllValues().stream().map(event -> new String(event, StandardCharsets.UTF_8)).toList();
    }

    /** What the event of a record carrying {@code text} holds of it. */
    private static String carried(Source source, String text) {
        return switch (source) {
            case QUEUE, TABLE_STREAM -> "\"" + text + "\"";
            case STREAM, STREAM_CONSUMER ->
                    Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        };
    }

    /** Allows the role {@code actions} on {@code arn} alone, those of a stream on the stream of a consumer. */
    private void allow(String arn, Stream<String> actions) {
        putPolicy(actions.map(action -> statement("Allow", action,
                        action.equals("kinesis:SubscribeToShard") ? arn : streamOf(arn)))
                .collect(Collectors.joining(",")));
    }

    private static String streamOf(String arn) {
        return arn.replaceFirst("/consumer/.*", "");
    }

    private void putPolicy(String statements) {
        iam.putRolePolicy(r -> r.roleName(name).policyName("p").policyDocument(policyOf(statements)));
    }

    private void trust(String policy) {
        iam.updateAssumeRolePolicy(r -> r.roleName(name).policyDocument(policy));
    }

    /** Lets the role read {@code arn}, a source of the other account, in the source's own policy. */
    private void share(Source source, String arn) {
        switch (source) {
            case QUEUE -> putQueuePolicy(OTHER_ACCOUNT, sharing(source.actions, arn));
            case STREAM, STREAM_CONSUMER -> {
                KinesisClient kinesis = client(KinesisClient.builder(), OTHER_ACCOUNT);
                String stream = streamOf(arn);
                kinesis.putResourcePolicy(r -> r.resourceARN(stream).policy(sharing(Source.STREAM.actions, stream)));
                if (source == Source.STREAM_CONSUMER) {
                    kinesis.putResourcePolicy(r -> r.resourceARN(arn)
                            .policy(sharing(List.of("kinesis:SubscribeToShard"), arn)));
                }
            }
            case TABLE_STREAM -> client(DynamoDbClient.builder(), OTHER_ACCOUNT).putResourcePolicy(
                    r -> r.resourceArn(arn).policy(sharing(source.actions, arn)));
        }
    }

    private String sharing(List<String> actions, String resource) {
        String allowed = actions.stream().map(action -> "\"" + action + "\"").collect(Collectors.joining(","));
        return policyOf("""
                {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":[%s],"Resource":"%s"}"""
                .formatted(role, allowed, resource));
    }

    /** A source in {@code account} that holds one record carrying {@code text}; its ARN. */
    private String sourceIn(String account, Source source, String text) {
        return switch (source) {
            case QUEUE -> {
                String url = EnforcementFixtures.createQueue(cleanup, endpoint.getPort(), auth(account, "sqs"), name);
                client(SqsClient.builder(), account).sendMessage(r -> r.queueUrl(url).messageBody(text));
                yield "arn:aws:sqs:" + REGION.id() + ":" + account + ":" + name;
            }
            case STREAM, STREAM_CONSUMER -> {
                KinesisClient kinesis = client(KinesisClient.builder(), account);
                kinesis.createStream(r -> r.streamName(name).shardCount(1));
                cleanup.register(() -> kinesis.deleteStream(r -> r.streamName(name).enforceConsumerDeletion(true)));
                kinesis.putRecord(r -> r.streamName(name).partitionKey("k").data(SdkBytes.fromUtf8String(text)));
                String stream = "arn:aws:kinesis:" + REGION.id() + ":" + account + ":stream/" + name;
                yield source == Source.STREAM ? stream : kinesis.registerStreamConsumer(
                        r -> r.streamARN(stream).consumerName("reader")).consumer().consumerARN();
            }
            case TABLE_STREAM -> {
                DynamoDbClient tables = client(DynamoDbClient.builder(), account);
                String stream = tables.createTable(r -> r.tableName(name)
                                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                                .billingMode(BillingMode.PAY_PER_REQUEST)
                                .streamSpecification(s -> s.streamEnabled(true)
                                        .streamViewType(StreamViewType.KEYS_ONLY)))
                        .tableDescription().latestStreamArn();
                cleanup.register(() -> tables.deleteTable(r -> r.tableName(name)));
                tables.putItem(r -> r.tableName(name).item(Map.of("pk", AttributeValue.fromS(text))));
                yield stream;
            }
        };
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String account) {
        C client = AwsTestClients.create(builder, account, REGION, endpoint);
        cleanup.register(client::close);
        return client;
    }
}
