package io.floci.aws.services.s3;

import io.floci.aws.testing.S3TestClients;
import io.floci.aws.testing.UniqueNames;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PartitionedPrefix;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.SimplePrefix;
import software.amazon.awssdk.services.s3.model.TargetObjectKeyFormat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The source of server access logs and the target bucket they go to, both reached through one SDK client. */
record S3AccessLogFixture(S3Client s3, String account, String source, String target, S3AccessLogs accessLogs) {
    private static final Pattern ROW = Pattern.compile(
            "^(\\S+) (\\S+) \\[([^]]+)] (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) \"(.*)\" "
                    + "(\\d{3}) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) \"(.*)\" \"(.*)\" "
                    + "(\\S+) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+) (\\S+)$");

    record LogRow(String objectKey, String line, List<String> fields) {
        String field(int index) {
            return fields.get(index - 1);
        }
    }

    /** Two new buckets; the target's policy lets the logs of the source in. */
    static S3AccessLogFixture create(S3Client s3, String account, S3AccessLogs accessLogs) {
        String suffix = UniqueNames.Hex8.suffix();
        S3AccessLogFixture logs = new S3AccessLogFixture(s3, account, "access-log-source-" + suffix,
                "access-log-target-" + suffix, accessLogs);
        s3.createBucket(b -> b.bucket(logs.source));
        s3.createBucket(b -> b.bucket(logs.target));
        logs.allow(false);
        return logs;
    }

    S3AccessLogFixture through(S3Client client) {
        return new S3AccessLogFixture(client, account, source, target, accessLogs);
    }

    S3AccessLogFixture to(String otherTarget) {
        return new S3AccessLogFixture(s3, account, source, otherTarget, accessLogs);
    }

    void allow(boolean deny) {
        s3.putBucketPolicy(b -> b.bucket(target).policy(policy(deny)));
    }

    String policy(boolean deny) {
        String allow = """
                {"Effect":"Allow","Principal":{"Service":"logging.s3.amazonaws.com"},
                 "Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                 "Condition":{"ArnEquals":{"aws:SourceArn":"arn:aws:s3:::%s"},
                   "StringEquals":{"aws:SourceAccount":"%s"}}}
                """.formatted(target, source, account);
        String refusal = deny ? """
                ,{"Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}
                """.formatted(target) : "";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + refusal + "]}";
    }

    void enable() {
        enable("logs/", "SimplePrefix");
    }

    void enable(String prefix, String format) {
        TargetObjectKeyFormat keyFormat = "SimplePrefix".equals(format)
                ? TargetObjectKeyFormat.builder().simplePrefix(SimplePrefix.builder().build()).build()
                : TargetObjectKeyFormat.builder().partitionedPrefix(PartitionedPrefix.builder()
                        .partitionDateSource(format).build()).build();
        s3.putBucketLogging(b -> b.bucket(source).bucketLoggingStatus(status ->
                status.loggingEnabled(logging -> logging.targetBucket(target).targetPrefix(prefix)
                        .targetObjectKeyFormat(keyFormat))));
    }

    void disable() {
        s3.putBucketLogging(b -> b.bucket(source).bucketLoggingStatus(status -> { }));
    }

    /** Writes {@code key} to the source and returns the request's ID. */
    String put(String key) {
        return s3.putObject(b -> b.bucket(source).key(key), RequestBody.fromString("payload"))
                .responseMetadata().requestId();
    }

    /** The keys of the log objects in the target. */
    Set<String> keys(String prefix) {
        return s3.listObjectsV2Paginator(b -> b.bucket(target).prefix(prefix)).contents().stream()
                .map(S3Object::key).collect(Collectors.toSet());
    }

    /** The delivered records by the ID of their request. */
    Map<String, LogRow> rows(String prefix) {
        Map<String, LogRow> result = new LinkedHashMap<>();
        for (String key : keys(prefix)) {
            ResponseBytes<GetObjectResponse> response = s3.getObjectAsBytes(b -> b.bucket(target).key(key));
            assertEquals("AES256", response.response().serverSideEncryptionAsString());
            String body = response.asUtf8String();
            assertTrue(body.endsWith("\n"));
            for (String line : body.split("\n")) {
                Matcher matcher = ROW.matcher(line);
                assertTrue(matcher.matches(), "Delivered object must have the documented field layout: " + line);
                List<String> fields = new ArrayList<>();
                for (int field = 1; field <= matcher.groupCount(); field++) {
                    fields.add(matcher.group(field));
                }
                result.put(matcher.group(6), new LogRow(key, line, List.copyOf(fields)));
            }
        }
        return result;
    }

    Map<String, LogRow> awaitRows(String prefix, Set<String> requestIds) {
        return await("the records of " + requestIds).atMost(Duration.ofSeconds(8)).pollInSameThread()
                .pollDelay(Duration.ZERO).until(() -> {
                    accessLogs.deliver();
                    return rows(prefix);
                }, found -> found.keySet().containsAll(requestIds));
    }

    LogRow awaitRow(String requestId) {
        return awaitRows("logs/", Set.of(requestId)).get(requestId);
    }

    /** The target keeps the log objects {@code before} and gets no other. */
    void unchanged(Set<String> before) {
        await().atMost(Duration.ofSeconds(3)).during(Duration.ofMillis(600)).pollInSameThread()
                .pollDelay(Duration.ZERO).untilAsserted(() -> {
                    accessLogs.deliver();
                    assertEquals(before, keys("logs/"));
                });
    }

    /** For an account that other tests use too. */
    void deleteBuckets() {
        disable();
        accessLogs.deliver();
        S3TestClients.deleteBucket(s3, source);
        S3TestClients.deleteBucket(s3, target);
    }
}
