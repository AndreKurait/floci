package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsSdkErrors;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudwatchlogs.model.ExportTask;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudWatchLogsS3ExportIntegrationTest {

    @RegisterExtension
    final LogExportFixture exports = new LogExportFixture();
    private long start;

    @BeforeEach
    void twoStreamsWithThreeEvents() {
        start = exports.logs.describeLogGroups().logGroups().getFirst().creationTime();
        exports.putEvents("selected-one", LogExportFixture.event(start + 100, "100"),
                LogExportFixture.event(start + 200, "200"));
        exports.putEvents("sibling-two", LogExportFixture.event(start + 300, "300"));
    }

    /** The events are written as their message, how long after the start they were. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "every event           | -         | 0   | 1000 | owned | 100 200 300",
            "streams with a prefix | selected- | 0   | 1000 | owned | 100 200",
            "a window inside       | -         | 150 | 450  | owned | 200 300",
            "nothing in the window | -         | 500 | 900  | owned | -",
            "the default prefix    | -         | 0   | 1000 | -     | 100 200 300"})
    void anExportWritesTheSelectedEventsAndLeavesTheSource(String selection, String streams, long from, long to,
                                                           String prefix, String expected) throws IOException {
        List<FilteredLogEvent> source = source();
        assertEquals(List.of("100", "200", "300"), source.stream().map(FilteredLogEvent::message).sorted().toList());
        ExportTask task = export(streams, from, to, prefix);
        String written = prefix == null ? "exportedlogs" : prefix;
        assertEquals(LogExportFixture.GROUP, task.logGroupName());
        assertEquals(exports.bucket, task.destination());
        assertEquals(written, task.destinationPrefix());
        assertEquals("export", task.taskName());
        assertEquals(start + from, task.from());
        assertEquals(start + to, task.to());
        assertTrue(task.executionInfo().completionTime() >= task.executionInfo().creationTime());
        assertEquals(expected == null ? "" : expected, exports.exportedLines(written + "/").stream()
                .map(this::messageAtItsTime).collect(Collectors.joining(" ")));
        assertEquals(source, source());
        assertEquals(task, exports.task(task.taskId()));
    }

    @Test
    void completedTaskMetadataIsStableAndTerminalCancellationIsRefused() {
        ExportTask task = export(null, 500, 900, "owned");
        assertEquals(task, exports.task(task.taskId()));
        AwsSdkErrors.assertAwsError("InvalidOperationException", 400,
                () -> exports.logs.cancelExportTask(request -> request.taskId(task.taskId())));
        assertEquals(task, exports.task(task.taskId()));
    }

    @Test
    void unknownTaskIdReturnsAnEmptyDescribeResult() {
        assertTrue(exports.logs.describeExportTasks(request -> request.taskId(UUID.randomUUID().toString()))
                .exportTasks().isEmpty());
    }

    @Test
    void unknownTaskCancellationUsesTheModeledMissingResourceError() {
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 400,
                () -> exports.logs.cancelExportTask(request -> request.taskId(UUID.randomUUID().toString())));
    }

    private String messageAtItsTime(String line) {
        String[] timeAndMessage = line.split(" ", 2);
        assertEquals(timeAndMessage[1], String.valueOf(Instant.parse(timeAndMessage[0]).toEpochMilli() - start));
        return timeAndMessage[1];
    }

    private ExportTask export(String streams, long from, long to, String prefix) {
        return exports.awaitCompleted(exports.logs.createExportTask(request -> request
                .logGroupName(LogExportFixture.GROUP).taskName("export").destination(exports.bucket)
                .destinationPrefix(prefix).logStreamNamePrefix(streams).from(start + from).to(start + to)).taskId());
    }

    private List<FilteredLogEvent> source() {
        return exports.logs.filterLogEvents(request -> request.logGroupName(LogExportFixture.GROUP)).events();
    }
}
