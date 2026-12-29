package io.floci.aws.services.s3;

import io.floci.aws.services.s3.S3AccessLogFixture.LogRow;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.S3TestClients;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.http.apache.ProxyConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ObjectOwnership;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real SDK traffic, destination object reads and response-ID correlation; local timing is bounded. */
@QuarkusTest
@Timeout(90)
class S3ServerAccessLoggingSdkTest {

    private static final DateTimeFormatter LOG_TIME =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss");
    private static final byte[] LOOPBACK = {127, 0, 0, 1};

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Clock clock;

    @Inject
    S3AccessLogs accessLogs;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();
    private final S3Client s3 = account.client(pathStyle());
    private S3AccessLogFixture logs;
    private String source;

    @BeforeEach
    void createBuckets() {
        logs = S3AccessLogFixture.create(s3, account.id(), accessLogs);
        source = logs.source();
    }

    @Test
    void realCrudVersionAndRangeResponsesAppearInDeliveredLogObjects() {
        for (String bucket : Set.of(source, logs.target())) {
            s3.putBucketVersioning(b -> b.bucket(bucket).versioningConfiguration(v -> v.status("Enabled")));
        }
        logs.enable();
        byte[] body = "actual uploaded object bytes".getBytes(StandardCharsets.UTF_8);
        String length = Integer.toString(body.length);
        PutObjectResponse put = s3.putObject(b -> b.bucket(source).key("object"), RequestBody.fromBytes(body));
        String version = put.versionId();
        assertNotNull(version);
        ResponseBytes<GetObjectResponse> get = s3.getObjectAsBytes(b ->
                b.bucket(source).key("object").versionId(version));
        assertArrayEquals(body, get.asByteArray());
        String head = s3.headObject(b -> b.bucket(source).key("object").versionId(version))
                .responseMetadata().requestId();
        ResponseBytes<GetObjectResponse> range = s3.getObjectAsBytes(b ->
                b.bucket(source).key("object").versionId(version).range("bytes=1-3"));
        assertArrayEquals(new byte[]{body[1], body[2], body[3]}, range.asByteArray());
        String list = s3.listObjectsV2(b -> b.bucket(source)).responseMetadata().requestId();
        String delete = s3.deleteObject(b -> b.bucket(source).key("object").versionId(version))
                .responseMetadata().requestId();
        String missing = AwsSdkErrors.assertAwsError("NoSuchKey", 404, () ->
                s3.getObjectAsBytes(b -> b.bucket(source).key("missing"))).awsErrorDetails().sdkHttpResponse()
                .firstMatchingHeader("x-amz-request-id").orElseThrow();
        String putId = put.responseMetadata().requestId();
        String getId = get.response().responseMetadata().requestId();
        String rangeId = range.response().responseMetadata().requestId();
        Map<String, LogRow> rows = logs.awaitRows("logs/",
                Set.of(putId, getId, head, rangeId, list, delete, missing));
        check(rows.get(putId), "REST.PUT.OBJECT", 200, "-", "-", length);
        check(rows.get(getId), "REST.GET.OBJECT", 200, version, length, length);
        check(rows.get(head), "REST.HEAD.OBJECT", 200, version, "-", length);
        check(rows.get(rangeId), "REST.GET.OBJECT", 206, version, "3", length);
        check(rows.get(delete), "REST.DELETE.OBJECT", 204, version, "-", "-");
        assertEquals("REST.GET.BUCKET", rows.get(list).field(7));
        assertEquals("-", rows.get(list).field(8));
        assertEquals("NoSuchKey", rows.get(missing).field(11));
        assertEquals("404", rows.get(missing).field(10));
        for (LogRow row : rows.values()) {
            assertEquals(source, row.field(2));
            assertEquals("-", row.field(5), "Verification-disabled traffic has no verified requester");
            assertEquals("-", row.field(20));
            assertEquals("-", row.field(22));
            assertTrue(Long.parseLong(row.field(14)) >= 0, "Total request time is measured at socket completion");
            assertEquals("-", row.field(15));
            assertEquals("-", row.field(27));
            assertFalse(row.field(19).equals("-"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SimplePrefix", "EventTime", "DeliveryTime"})
    void deliversExactKeyLayoutsWithLiteralPrefixes(String format) {
        String prefix = "literal &/no-added-slash";
        logs.enable(prefix, format);
        Instant before = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        String id = logs.put("object");
        LogRow row = logs.awaitRows(prefix, Set.of(id)).get(id);
        Instant after = clock.instant().plusSeconds(1);
        String suffix = row.objectKey().substring(prefix.length());
        if (!"SimplePrefix".equals(format)) {
            String required = account.id() + "/us-east-1/" + source + "/";
            assertTrue(suffix.startsWith(required));
            suffix = suffix.substring(required.length());
            assertTrue(suffix.matches("\\d{4}/\\d{2}/\\d{2}/\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-.+"));
            String directoryDate = suffix.substring(0, 10);
            suffix = suffix.substring(11);
            assertEquals(suffix.substring(0, 10).replace('-', '/'), directoryDate);
        }
        assertTrue(suffix.matches("\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-[A-Za-z0-9]+"));
        Instant timestamp = LocalDateTime.parse(suffix.substring(0, 19), FILE_TIME).toInstant(ZoneOffset.UTC);
        if ("EventTime".equals(format)) {
            assertEquals(Instant.from(LOG_TIME.parse(row.field(3))).truncatedTo(ChronoUnit.DAYS), timestamp);
        } else {
            assertFalse(timestamp.isBefore(before), row.objectKey() + " predates the request at " + before);
            assertFalse(timestamp.isAfter(after), row.objectKey() + " exceeds the delivery at " + after);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void encodedObjectNamesSurvivePathAndVirtualHostRequests(boolean virtualHost) {
        logs.enable();
        String key = (virtualHost ? "/" : "") + "caf\u00e9 space/+plus//slash";
        String id;
        try (S3Client client = virtualHost ? virtualClient() : AwsTestClients.create(pathStyle(), account.id(),
                Region.US_EAST_1)) {
            id = client.putObject(b -> b.bucket(source).key(key), RequestBody.fromString("payload"))
                    .responseMetadata().requestId();
            assertEquals("payload", client.getObjectAsBytes(b -> b.bucket(source).key(key)).asUtf8String());
        }
        assertEquals(Set.of(key), logs.to(source).keys(""));
        LogRow row = logs.awaitRow(id);
        // The pinned Apache transport encodes empty path segments after SDK interception.
        String wireKey = virtualHost ? "%2Fcaf%C3%A9%20space/%2Bplus/%2Fslash"
                : "caf%C3%A9%20space/%2Bplus//slash";
        assertEquals(wireKey, row.field(8));
        String prefix = virtualHost ? "/" : "/" + source + "/";
        assertEquals("PUT " + prefix + wireKey + " HTTP/1.1", row.field(9));
        assertEquals("REST.PUT.OBJECT", row.field(7));
    }

    @ParameterizedTest
    @ValueSource(strings = {"policy-revoked", "explicit-deny", "requester-pays", "sse-kms"})
    void unsupportedOrDeniedDestinationsDoNotChangeSuccessfulSourceWrites(String change) {
        logs.enable();
        logs.awaitRow(logs.put("control"));
        Set<String> before = logs.keys("logs/");
        String target = logs.target();
        switch (change) {
            case "policy-revoked" -> s3.deleteBucketPolicy(b -> b.bucket(target));
            case "explicit-deny" -> logs.allow(true);
            case "requester-pays" -> s3.putBucketRequestPayment(b -> b.bucket(target)
                    .requestPaymentConfiguration(p -> p.payer("Requester")));
            case "sse-kms" -> s3.putBucketEncryption(b -> b.bucket(target)
                    .serverSideEncryptionConfiguration(c -> c.rules(r -> r
                            .applyServerSideEncryptionByDefault(e -> e.sseAlgorithm("aws:kms")))));
            default -> throw new AssertionError(change);
        }
        logs.put("still-successful");
        logs.unchanged(before);
        assertEquals("payload", s3.getObjectAsBytes(b -> b.bucket(source).key("still-successful")).asUtf8String());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-region", "object-lock", "missing"})
    void unavailableTargetsReceiveNoObjects(String kind) {
        S3AccessLogFixture unavailable = "missing".equals(kind) ? logs : logs.to(logs.target() + "-" + kind);
        if ("other-region".equals(kind)) {
            unavailable = unavailable.through(account.client(pathStyle(), Region.US_WEST_2));
            String west = unavailable.target();
            unavailable.s3().createBucket(b -> b.bucket(west)
                    .createBucketConfiguration(c -> c.locationConstraint("us-west-2")));
            unavailable.allow(false);
            // A destination in another Region is refused when it is configured, as S3 does.
            AwsSdkErrors.assertAwsError("CrossLocationLoggingProhibited", 403, () -> logs.to(west).enable());
        } else {
            if ("object-lock".equals(kind)) {
                String locked = unavailable.target();
                s3.createBucket(b -> b.bucket(locked).objectLockEnabledForBucket(true));
                unavailable.allow(false);
            }
            unavailable.enable();
        }
        if ("missing".equals(kind)) {
            S3TestClients.deleteBucket(s3, logs.target());
            logs.put("still-successful");
            await().atMost(Duration.ofSeconds(3)).during(Duration.ofMillis(600)).pollInSameThread().untilAsserted(() -> {
                accessLogs.deliver();
                AwsSdkErrors.assertAwsError("NoSuchBucket", 404, () -> logs.keys(""));
            });
        } else {
            logs.put("still-successful");
            unavailable.unchanged(Set.of());
        }
    }

    @Test
    void sameNamedOtherAccountTargetIsIsolatedAndAnOwnedTargetStillDelivers() {
        S3AccessLogFixture foreign = logs.to(logs.target() + "-both").through(otherAccount.client(pathStyle()));
        String target = foreign.target();
        foreign.s3().createBucket(b -> b.bucket(target));
        foreign.allow(false);
        S3AccessLogFixture local = logs.to(target);
        // A destination the source's owner does not have is refused when it is configured, as S3 does.
        AwsSdkErrors.assertAwsError("InvalidTargetBucketForLogging", 400, local::enable);
        s3.createBucket(b -> b.bucket(target));
        local.allow(false);
        local.enable();
        local.awaitRow(local.put("owned"));
        foreign.unchanged(Set.of());
        // One it had when it was configured, and has no longer, is never looked up in the other account.
        S3TestClients.deleteBucket(s3, target);
        local.put("isolated");
        foreign.unchanged(Set.of());
    }

    @Test
    void disablingAndRepointingLoggingChangesTheActualDestination() {
        S3AccessLogFixture second = logs.to(logs.target() + "-second");
        s3.createBucket(b -> b.bucket(second.target()));
        second.allow(false);
        logs.enable();
        logs.awaitRow(logs.put("first"));
        Set<String> before = logs.keys("logs/");
        logs.disable();
        logs.put("disabled");
        logs.unchanged(before);
        second.enable();
        second.awaitRow(second.put("second"));
        logs.unchanged(before);
    }

    @Test
    void aRecreatedDestinationReceivesNewRequestsWithoutResurrectingDeletedLogObjects() {
        logs.enable();
        String oldId = logs.put("old-request");
        logs.awaitRow(oldId);
        S3TestClients.deleteBucket(s3, logs.target());
        s3.createBucket(b -> b.bucket(logs.target()));
        logs.allow(false);
        String newId = logs.put("new-request");
        assertFalse(logs.awaitRows("logs/", Set.of(newId)).containsKey(oldId));
    }

    @Test
    void legacyLogDeliveryAclWorksAndExplicitDenyWins() {
        S3AccessLogFixture legacy = logs.to(logs.target() + "-acl");
        s3.createBucket(b -> b.bucket(legacy.target()).objectOwnership(ObjectOwnership.BUCKET_OWNER_PREFERRED));
        String owner = s3.getBucketAcl(b -> b.bucket(legacy.target())).owner().id();
        s3.putBucketAcl(b -> b.bucket(legacy.target())
                .grantFullControl("id=\"" + owner + "\"")
                .grantWrite("uri=\"http://acs.amazonaws.com/groups/s3/LogDelivery\"")
                .grantReadACP("uri=\"http://acs.amazonaws.com/groups/s3/LogDelivery\""));
        legacy.enable();
        legacy.awaitRow(legacy.put("allowed"));
        Set<String> before = legacy.keys("logs/");
        legacy.allow(true);
        legacy.put("denied-delivery");
        legacy.unchanged(before);
    }

    @Test
    void loggingToTheSourceBucketDoesNotRecursivelyLogInternalWrites() {
        S3AccessLogFixture self = logs.to(source);
        self.allow(false);
        self.enable();
        String id = self.put("object");
        AtomicInteger listRequests = new AtomicInteger();
        await("the ordinary PUT's log object").atMost(Duration.ofSeconds(8)).pollInSameThread()
                .pollDelay(Duration.ZERO).until(() -> {
                    accessLogs.deliver();
                    listRequests.incrementAndGet();
                    return !self.keys("logs/").isEmpty();
                });
        self.disable();
        // The last records arrive behind the answers they are about.
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        Set<String> finalKeys = self.keys("logs/");
        assertTrue(finalKeys.size() <= listRequests.get() + 1,
                "Only the PUT and actual listing requests can produce records");
        assertTrue(self.rows("logs/").containsKey(id));
        self.unchanged(finalKeys);
    }

    @Test
    void unsignedRequestsAreRecordedAndQuerySigningFieldsAreExcluded() {
        // An unsigned request is one of the default account.
        try (S3Client owner = AwsTestClients.create(pathStyle(), "000000000000", Region.US_EAST_1);
             S3Client unsigned = unsigned(new ExecutionInterceptor() { });
             S3Client query = unsigned(new ExecutionInterceptor() {
                 @Override
                 public SdkHttpRequest modifyHttpRequest(Context.ModifyHttpRequest context,
                                                         ExecutionAttributes attributes) {
                     return context.httpRequest().toBuilder()
                             .putRawQueryParameter("X-Amz-Signature", "local-query-signature").build();
                 }
             })) {
            S3AccessLogFixture shared = S3AccessLogFixture.create(owner, "000000000000", accessLogs);
            try {
                shared.put("object");
                shared.enable();
                LogRow row = shared.awaitRow(unsigned.getObjectAsBytes(b -> b.bucket(shared.source()).key("object"))
                        .response().responseMetadata().requestId());
                assertEquals("-", row.field(5));
                assertEquals("-", row.field(20));
                assertEquals("-", row.field(22));
                ResponseBytes<GetObjectResponse> answer = query.getObjectAsBytes(b ->
                        b.bucket(shared.source()).key("object"));
                assertEquals("payload", answer.asUtf8String());
                LogRow queryRow = shared.awaitRow(answer.response().responseMetadata().requestId());
                assertFalse(queryRow.field(9).contains("X-Amz-Signature"));
                assertEquals("-", queryRow.field(5), "An unverified query cannot claim a caller");
                assertTrue(shared.rows("logs/").values().stream()
                        .noneMatch(value -> value.line().contains("local-query-signature")));
            } finally {
                shared.deleteBuckets();
            }
        }
    }

    @Test
    void cloudFormationLoggingConfigurationProducesRealLogObjects() {
        S3AccessLogFixture stack = new S3AccessLogFixture(s3, account.id(), source + "-cfn", logs.target() + "-cfn",
                accessLogs);
        CfnStackWaits.createStack(account.client(CloudFormationClient.builder()), "s3-access-log", """
                {"Resources": {
                  "Destination": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%2$s"}},
                  "Policy": {"Type": "AWS::S3::BucketPolicy",
                    "Properties": {"Bucket": {"Ref": "Destination"}, "PolicyDocument": %3$s}},
                  "Source": {"Type": "AWS::S3::Bucket", "DependsOn": "Policy", "Properties": {"BucketName": "%1$s",
                    "LoggingConfiguration": {"DestinationBucketName": "%2$s", "LogFilePrefix": "logs/"}}}}}
                """.formatted(stack.source(), stack.target(), stack.policy(false)), "CREATE_COMPLETE");
        assertEquals(stack.target(),
                s3.getBucketLogging(b -> b.bucket(stack.source())).loggingEnabled().targetBucket());
        stack.awaitRow(stack.put("cfn-created"));
    }

    @Test
    void aCreateWhoseResponseIsLostHasMadeTheBucket() {
        S3Client failing = account.client(pathStyle().overrideConfiguration(config -> config.addExecutionInterceptor(
                new ExecutionInterceptor() {
                    @Override
                    public void afterExecution(Context.AfterExecution context, ExecutionAttributes attributes) {
                        if (context.request() instanceof CreateBucketRequest) {
                            throw new IllegalStateException("injected lost CreateBucket response");
                        }
                    }
                })));
        String attempted = source + "-attempted";
        assertThrows(RuntimeException.class, () -> failing.createBucket(b -> b.bucket(attempted)));
        assertTrue(s3.listBuckets().buckets().stream().anyMatch(bucket -> attempted.equals(bucket.name())));
    }

    private static S3ClientBuilder pathStyle() {
        return S3Client.builder().forcePathStyle(true);
    }

    private S3Client unsigned(ExecutionInterceptor interceptor) {
        return pathStyle().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(config -> config.addExecutionInterceptor(interceptor)).build();
    }

    private S3Client virtualClient() {
        return AwsTestClients.create(S3Client.builder(), account.id(), Region.US_EAST_1, ApacheHttpClient.builder()
                .proxyConfiguration(ProxyConfiguration.builder().useSystemPropertyValues(false)
                        .useEnvironmentVariableValues(false).build())
                .dnsResolver(host -> {
                    assertEquals(source + ".localhost", host);
                    return new InetAddress[]{InetAddress.getByAddress(LOOPBACK)};
                }));
    }

    private static void check(LogRow row, String operation, int status, String version, String bytes, String size) {
        assertNotNull(row);
        assertEquals(operation, row.field(7));
        assertEquals(Integer.toString(status), row.field(10));
        assertEquals(version, row.field(18));
        assertEquals(bytes, row.field(12));
        assertEquals(size, row.field(13));
    }
}
