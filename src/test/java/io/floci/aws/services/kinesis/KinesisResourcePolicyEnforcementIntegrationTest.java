package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.KinesisException;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;

import java.util.Arrays;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.*;

/**
 * What the policy of a stream or a registered consumer decides for a signed request, as the Kinesis developer
 * guide's page on resource-based policies puts it: in the same account "a resource-based policy grants access to a
 * principal ... no additional identity-based policy is required", across accounts "you must also use an
 * identity-based policy to grant the principal access to the resource", and "an explicit deny overrides any allows".
 * The callers are IAM users of the default account, so what each test sets is the one thing that decides.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KinesisResourcePolicyEnforcementIntegrationTest {
    private static final String HOME = "000000000000";
    private static final String OTHER = "731000000181";
    private static final SdkBytes DATA = SdkBytes.fromUtf8String("payload");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private record Caller(String name, String arn, KinesisClient client) {
    }

    @Test
    void sameAccountDenyInTheStreamsPolicyRefusesWhatTheCallersOwnPolicyAllows() {
        KinesisClient root = root(HOME);
        String stream = stream(root);
        Caller named = caller();
        Caller bystander = caller();
        allow(named, "kinesis:*", stream);
        allow(bystander, "kinesis:*", stream);
        put(named, stream);

        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Deny", named.arn(), stream, "PutRecord"))));

        forbidden(() -> put(named, stream));
        assertEquals(stream, summary(named, stream), "the Deny names one action only");
        put(bystander, stream);

        root.deleteResourcePolicy(r -> r.resourceARN(stream));
        put(named, stream);
    }

    @Test
    void sameAccountAllowNamingTheCallerIsEnoughWithoutAnIdentityPolicy() {
        KinesisClient root = root(HOME);
        String stream = stream(root);
        Caller named = caller();
        Caller bystander = caller();
        forbidden(() -> summary(named, stream));

        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Allow", named.arn(), null, "DescribeStreamSummary"))));

        assertEquals(stream, summary(named, stream), "a statement with no Resource is for the stream it is set on");
        forbidden(() -> put(named, stream));
        forbidden(() -> summary(bystander, stream));
    }

    @Test
    void sameAccountAllowNamingOnlyTheAccountStillNeedsTheCallersOwnPolicyAndADenyStillRefuses() {
        KinesisClient root = root(HOME);
        String stream = stream(root);
        Caller caller = caller();
        String account = statement("Allow", "arn:aws:iam::" + HOME + ":root", stream, "DescribeStreamSummary");
        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(account)));
        forbidden(() -> summary(caller, stream));

        allow(caller, "kinesis:DescribeStreamSummary", stream);

        assertEquals(stream, summary(caller, stream));
        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(account,
                statement("Deny", caller.arn(), stream, "DescribeStreamSummary"))));
        forbidden(() -> summary(caller, stream));
    }

    @Test
    void sameAccountDenyInAConsumersPolicyRefusesWhatTheCallersOwnPolicyAllows() {
        KinesisClient root = root(HOME);
        String consumer = consumer(root, stream(root));
        Caller named = caller();
        allow(named, "kinesis:DescribeStreamConsumer", consumer);
        describe(named, consumer);

        root.putResourcePolicy(r -> r.resourceARN(consumer).policy(document(
                statement("Deny", named.arn(), consumer, "DescribeStreamConsumer"))));

        forbidden(() -> describe(named, consumer));
        root.deleteResourcePolicy(r -> r.resourceARN(consumer));
        describe(named, consumer);
    }

    @Test
    void sameAccountAllowInAConsumersPolicyIsEnoughWithoutAnIdentityPolicy() {
        KinesisClient root = root(HOME);
        String consumer = consumer(root, stream(root));
        Caller named = caller();
        Caller bystander = caller();
        forbidden(() -> describe(named, consumer));

        root.putResourcePolicy(r -> r.resourceARN(consumer).policy(document(
                statement("Allow", named.arn(), consumer, "DescribeStreamConsumer"))));

        describe(named, consumer);
        forbidden(() -> describe(bystander, consumer));
    }

    @Test
    void anotherAccountsStreamNeedsItsPolicyAndTheCallersOwnPolicyToAllow() {
        KinesisClient owner = root(OTHER);
        String stream = stream(owner);
        Caller caller = caller();
        allow(caller, "kinesis:*", "*");
        forbidden(() -> summary(caller, stream));

        owner.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Allow", caller.arn(), stream, "DescribeStreamSummary"))));

        notServedHere(() -> summary(caller, stream));
        allow(caller, "kinesis:ListStreams", "*");
        forbidden(() -> summary(caller, stream));
    }

    @Test
    void anotherAccountsDenyInTheStreamsPolicyRefusesWhateverItAllows() {
        KinesisClient owner = root(OTHER);
        String stream = stream(owner);
        Caller caller = caller();
        allow(caller, "kinesis:*", "*");

        owner.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Allow", caller.arn(), stream, "DescribeStreamSummary", "ListShards"),
                statement("Deny", caller.arn(), stream, "ListShards"))));

        notServedHere(() -> summary(caller, stream));
        forbidden(() -> caller.client().listShards(r -> r.streamARN(stream)));
    }

    @Test
    void aRequestAnotherAccountsPolicyAllowsNeverActsOnTheCallersStreamOfTheSameName() {
        KinesisClient owner = root(OTHER);
        KinesisClient home = root(HOME);
        String name = EnforcementFixtures.uniqueName("kpe-same-");
        String theirs = stream(owner, name);
        String mine = stream(home, name);
        Caller caller = caller();
        allow(caller, "kinesis:*", "*");
        owner.putResourcePolicy(r -> r.resourceARN(theirs).policy(document(
                statement("Allow", caller.arn(), theirs, "PutRecord", "GetShardIterator"))));

        notServedHere(() -> put(caller, theirs));
        notServedHere(() -> caller.client().putRecord(r -> r.streamName(name).streamARN(theirs)
                .partitionKey("k").data(DATA)));
        notServedHere(() -> caller.client().getShardIterator(r -> r.streamARN(theirs).shardId("shardId-000000000000")
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)));

        String iterator = home.getShardIterator(r -> r.streamARN(mine).shardId("shardId-000000000000")
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
        assertTrue(home.getRecords(r -> r.shardIterator(iterator)).records().isEmpty(),
                "the caller's own stream of that name was not written to");
    }

    @Test
    void sameAccountDenyOnGetRecordsInTheStreamsPolicyRefusesARequestThatSendsOnlyTheIterator() {
        KinesisClient root = root(HOME);
        String stream = stream(root);
        Caller named = caller();
        Caller bystander = caller();
        allow(named, "kinesis:*", "*");
        allow(bystander, "kinesis:*", "*");
        put(named, stream);
        String iterator = iteratorOf(named.client(), stream);
        assertEquals(1, records(named, iterator));

        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Deny", named.arn(), stream, "GetRecords"))));

        forbidden(() -> records(named, iterator));
        assertEquals(1, records(bystander, iterator), "the Deny names one principal only");
        root.deleteResourcePolicy(r -> r.resourceARN(stream));
        assertEquals(1, records(named, iterator));
    }

    @Test
    void sameAccountAllowInTheStreamsPolicyIsEnoughForARequestThatSendsOnlyTheIterator() {
        KinesisClient root = root(HOME);
        String stream = stream(root);
        root.putRecord(r -> r.streamARN(stream).partitionKey("k").data(DATA));
        Caller named = caller();
        Caller bystander = caller();

        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Allow", named.arn(), stream, "GetShardIterator", "GetRecords"))));

        String iterator = iteratorOf(named.client(), stream);
        assertEquals(1, records(named, iterator));
        forbidden(() -> records(bystander, iterator));
    }

    @Test
    void sameAccountAGetRecordsNamingAnotherStreamThanItsIteratorReadsIsRefused() {
        KinesisClient root = root(HOME);
        String first = stream(root);
        String second = stream(root);
        root.putRecord(r -> r.streamARN(second).partitionKey("k").data(DATA));
        String iterator = iteratorOf(root, second);
        Caller caller = caller();
        allow(caller, "kinesis:GetRecords", first);

        forbidden(() -> caller.client().getRecords(r -> r.streamARN(first).shardIterator(iterator)));
        allow(caller, "kinesis:GetRecords", "*");
        invalidArgument(() -> caller.client().getRecords(r -> r.streamARN(first).shardIterator(iterator)));
        assertEquals(1, caller.client().getRecords(r -> r.streamARN(second).shardIterator(iterator)).records().size());
    }

    @Test
    void aGetRecordsNamingAnotherAccountsStreamNeverReadsTheCallersOwnStreamOfTheIterator() {
        KinesisClient owner = root(OTHER);
        KinesisClient home = root(HOME);
        String name = EnforcementFixtures.uniqueName("kpe-same-");
        String theirs = stream(owner, name);
        String mine = stream(home, name);
        home.putRecord(r -> r.streamARN(mine).partitionKey("k").data(DATA));
        String iterator = iteratorOf(home, mine);
        Caller caller = caller();
        allow(caller, "kinesis:*", "*");

        owner.putResourcePolicy(r -> r.resourceARN(theirs).policy(document(
                statement("Allow", caller.arn(), theirs, "GetShardIterator"))));
        forbidden(() -> caller.client().getRecords(r -> r.streamARN(theirs).shardIterator(iterator)));

        owner.putResourcePolicy(r -> r.resourceARN(theirs).policy(document(
                statement("Allow", caller.arn(), theirs, "GetShardIterator", "GetRecords"))));
        notServedHere(() -> caller.client().getRecords(r -> r.streamARN(theirs).shardIterator(iterator)));
    }

    @Test
    void sameAccountDenyOnListShardsInTheStreamsPolicyRefusesARequestThatSendsOnlyTheNextToken() {
        KinesisClient root = root(HOME);
        String stream = stream(root, EnforcementFixtures.uniqueName("kpe-stream-"), 2);
        Caller named = caller();
        allow(named, "kinesis:*", "*");
        String token = named.client().listShards(r -> r.streamARN(stream).maxResults(1)).nextToken();
        assertNotNull(token);
        assertEquals(1, named.client().listShards(r -> r.nextToken(token)).shards().size());

        root.putResourcePolicy(r -> r.resourceARN(stream).policy(document(
                statement("Deny", named.arn(), stream, "ListShards"))));

        forbidden(() -> named.client().listShards(r -> r.nextToken(token)));
        root.deleteResourcePolicy(r -> r.resourceARN(stream));
        assertEquals(1, named.client().listShards(r -> r.nextToken(token)).shards().size());
    }

    @Test
    void sameAccountAStreamArnTheCallerMayUseNeverCoversTheStreamNameOfAnotherItMayNot() {
        KinesisClient root = root(HOME);
        String allowedName = EnforcementFixtures.uniqueName("kpe-stream-");
        String barredName = EnforcementFixtures.uniqueName("kpe-stream-");
        String allowed = stream(root, allowedName);
        String barred = stream(root, barredName);
        Caller caller = caller();
        allow(caller, "kinesis:*", allowed);
        put(caller, allowed);

        forbidden(() -> caller.client().putRecord(r -> r.streamARN(allowed).streamName(barredName)
                .partitionKey("k").data(DATA)));
        forbidden(() -> caller.client().putRecord(r -> r.streamARN(barred).streamName(allowedName)
                .partitionKey("k").data(DATA)));
        forbidden(() -> caller.client().listShards(r -> r.streamARN(allowed).streamName(barredName)));
        forbidden(() -> caller.client().deleteStream(r -> r.streamARN(allowed).streamName(barredName)));

        allow(caller, "kinesis:*", "*");
        root.putResourcePolicy(r -> r.resourceARN(barred).policy(document(
                statement("Deny", caller.arn(), barred, "PutRecord"))));
        forbidden(() -> caller.client().putRecord(r -> r.streamARN(allowed).streamName(barredName)
                .partitionKey("k").data(DATA)));
        put(caller, allowed);

        String iterator = iteratorOf(root, barred);
        assertTrue(root.getRecords(r -> r.shardIterator(iterator)).records().isEmpty(),
                "nothing was written to the stream it may not use");
    }

    @Test
    void sameAccountAListShardsNamingAnotherStreamThanItsNextTokenBelongsToIsRefused() {
        KinesisClient root = root(HOME);
        String first = stream(root);
        String second = stream(root, EnforcementFixtures.uniqueName("kpe-stream-"), 2);
        String token = root.listShards(r -> r.streamARN(second).maxResults(1)).nextToken();
        Caller caller = caller();
        allow(caller, "kinesis:ListShards", first);

        forbidden(() -> caller.client().listShards(r -> r.streamARN(first).nextToken(token)));
        allow(caller, "kinesis:ListShards", "*");
        invalidArgument(() -> caller.client().listShards(r -> r.streamARN(first).nextToken(token)));
    }

    private Caller caller() {
        String name = EnforcementFixtures.uniqueName("kpe-user-");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(HOME, "iam"), name);
        KinesisClient client = AwsTestClients.create(KinesisClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        cleanup.register(client::close);
        return new Caller(name, "arn:aws:iam::" + HOME + ":user/" + name, client);
    }

    private KinesisClient root(String account) {
        KinesisClient client = AwsTestClients.create(KinesisClient.builder(), account, Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    private String stream(KinesisClient owner) {
        return stream(owner, EnforcementFixtures.uniqueName("kpe-stream-"));
    }

    private String stream(KinesisClient owner, String name) {
        return stream(owner, name, 1);
    }

    private String stream(KinesisClient owner, String name, int shards) {
        owner.createStream(r -> r.streamName(name).shardCount(shards));
        cleanup.register(() -> owner.deleteStream(r -> r.streamName(name)));
        return owner.describeStreamSummary(r -> r.streamName(name)).streamDescriptionSummary().streamARN();
    }

    private String consumer(KinesisClient owner, String stream) {
        String arn = owner.registerStreamConsumer(r -> r.streamARN(stream).consumerName("reader"))
                .consumer().consumerARN();
        cleanup.register(() -> owner.deregisterStreamConsumer(r -> r.consumerARN(arn)));
        return arn;
    }

    private static void allow(Caller caller, String action, String resource) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(HOME, "iam"), caller.name(), "kinesis",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", action, resource)));
    }

    private static String statement(String effect, String principal, String resource, String... actions) {
        String names = Arrays.stream(actions).map(action -> "\"kinesis:" + action + "\"")
                .collect(Collectors.joining(","));
        String named = resource == null ? "" : ",\"Resource\":\"" + resource + "\"";
        return "{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + principal + "\"},\"Action\":[" + names
                + "]" + named + "}";
    }

    private static String document(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static void put(Caller caller, String stream) {
        caller.client().putRecord(r -> r.streamARN(stream).partitionKey("k").data(DATA));
    }

    private static String summary(Caller caller, String stream) {
        return caller.client().describeStreamSummary(r -> r.streamARN(stream)).streamDescriptionSummary().streamARN();
    }

    private static String iteratorOf(KinesisClient client, String stream) {
        return client.getShardIterator(r -> r.streamARN(stream).shardId("shardId-000000000000")
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
    }

    /** The records a request that sends only the iterator reads, as the SDK is usually called. */
    private static int records(Caller caller, String iterator) {
        return caller.client().getRecords(r -> r.shardIterator(iterator)).records().size();
    }

    private static void describe(Caller caller, String consumer) {
        assertEquals(consumer, caller.client().describeStreamConsumer(r -> r.consumerARN(consumer))
                .consumerDescription().consumerARN());
    }

    private static void forbidden(Executable call) {
        KinesisException error = assertThrows(KinesisException.class, call);
        assertEquals(403, error.statusCode());
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
    }

    /** IAM let the request through and the service refuses it for naming a stream the cursor does not belong to. */
    private static void invalidArgument(Executable call) {
        KinesisException error = assertThrows(KinesisException.class, call);
        assertEquals(400, error.statusCode());
        assertEquals("InvalidArgumentException", error.awsErrorDetails().errorCode());
    }

    /**
     * IAM let the request through and the stream is another account's, which Kinesis here does not serve: the answer
     * is the one for a stream that is not there, and no refusal.
     */
    private static void notServedHere(Executable call) {
        KinesisException error = assertThrows(KinesisException.class, call);
        assertEquals(400, error.statusCode());
        assertEquals("ResourceNotFoundException", error.awsErrorDetails().errorCode());
    }
}
