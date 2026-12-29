package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.TestAccount;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.ExportTask;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A log group and the bucket it is exported to, whose policy lets CloudWatch Logs write, in an account of their own.
 */
final class LogExportFixture implements BeforeEachCallback, AfterEachCallback {

    static final String GROUP = "/app/exported";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    final TestAccount account = new TestAccount();
    final CloudWatchLogsClient logs = account.client(CloudWatchLogsClient.builder());
    final S3Client s3 = account.client(S3Client.builder().forcePathStyle(true));
    final String groupArn = "arn:aws:logs:us-east-1:" + account.id() + ":log-group:" + GROUP;
    final String bucket = "exported-" + account.id();
    final String bucketArn = "arn:aws:s3:::" + bucket;

    @Override
    public void beforeEach(ExtensionContext context) {
        logs.createLogGroup(request -> request.logGroupName(GROUP).tags(Map.of("team", "blue")));
        s3.createBucket(request -> request.bucket(bucket));
        setBucketPolicy(serviceStatements(Map.of()));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        account.afterEach(context);
    }

    void putEvents(String stream, InputLogEvent... events) {
        logs.createLogStream(request -> request.logGroupName(GROUP).logStreamName(stream));
        logs.putLogEvents(request -> request.logGroupName(GROUP).logStreamName(stream).logEvents(events));
    }

    static InputLogEvent event(long timestamp, String message) {
        return InputLogEvent.builder().timestamp(timestamp).message(message).build();
    }

    void setBucketPolicy(List<?> statements) {
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(policy(statements)));
    }

    /** What AWS's guide has the bucket allow CloudWatch Logs; {@code onRead} are more conditions of the read. */
    List<Object> serviceStatements(Map<String, ?> onRead) {
        Map<String, Object> read = new HashMap<>(onRead);
        read.put("StringEquals", Map.of("aws:SourceAccount", account.id()));
        read.put("ArnLike", Map.of("aws:SourceArn", groupArn));
        Map<String, Object> write = Map.of("ArnLike", Map.of("aws:SourceArn", groupArn), "StringEquals",
                Map.of("aws:SourceAccount", account.id(), "s3:x-amz-acl", "bucket-owner-full-control"));
        Map<String, String> service = Map.of("Service", "logs.us-east-1.amazonaws.com");
        return List.of(
                Map.of("Effect", "Allow", "Principal", service, "Action", "s3:GetBucketAcl",
                        "Resource", bucketArn, "Condition", read),
                Map.of("Effect", "Allow", "Principal", service, "Action", "s3:PutObject",
                        "Resource", bucketArn + "/*", "Condition", write));
    }

    static String policy(List<?> statements) {
        return JSON.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements));
    }

    ExportTask task(String id) {
        List<ExportTask> tasks = logs.describeExportTasks(request -> request.taskId(id)).exportTasks();
        assertEquals(1, tasks.size());
        return tasks.getFirst();
    }

    ExportTask awaitCompleted(String id) {
        ExportTask task = await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20)).until(
                () -> task(id), read -> Set.of("COMPLETED", "CANCELLED", "FAILED")
                        .contains(read.status().codeAsString()));
        assertEquals("COMPLETED", task.status().codeAsString(), task.status().message());
        return task;
    }

    List<S3Object> objects() {
        return s3.listObjectsV2(request -> request.bucket(bucket)).contents();
    }

    /** The lines of every object of the bucket, all of which must be archives under {@code prefix}. */
    List<String> exportedLines(String prefix) throws IOException {
        List<String> lines = new ArrayList<>();
        for (S3Object object : objects()) {
            assertTrue(object.key().startsWith(prefix) && object.key().endsWith(".gz"), object.key());
            ResponseBytes<GetObjectResponse> read = s3.getObjectAsBytes(
                    request -> request.bucket(bucket).key(object.key()));
            assertEquals(object.size(), read.response().contentLength());
            assertEquals(object.eTag(), read.response().eTag());
            try (GZIPInputStream archive = new GZIPInputStream(new ByteArrayInputStream(read.asByteArray()))) {
                new String(archive.readAllBytes(), StandardCharsets.UTF_8).lines().forEach(lines::add);
            }
        }
        return lines.stream().sorted().toList();
    }
}
