package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.CreateLogAnomalyDetectorRequest;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetLogAnomalyDetectorResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroupClass;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Log anomaly detectors, of a stack and of the API, through the AWS SDK. */
@QuarkusTest
class CloudFormationLogsAnomalyDetectorIntegrationTest {

    private static final String BEFORE = """
            "DetectorName": "before", "LogGroupArnList": [{"Fn::GetAtt": ["One", "Arn"]}], "FilterPattern": "ERROR",
            "EvaluationFrequency": "FIVE_MIN", "AnomalyVisibilityTime": 14""";
    private static final String AFTER = """
            "DetectorName": "after", "LogGroupArnList": [{"Fn::GetAtt": ["Two", "Arn"]}],
            "EvaluationFrequency": "ONE_HOUR\"""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-log-anomaly-detector");

    @Test
    void aStackMakesChangesAndRemovesADetector() {
        Stack created = stack.create(template(BEFORE, ""));
        String arn = output(created, "Ref");
        assertEquals(arn, output(created, "Arn"));
        assertEquals("TRAINING", output(created, "Status"));
        assertBefore(arn);

        stack.update(template(AFTER, CfnStackWaits.failingResourceAfter("Detector")), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(arn);

        logs().updateLogAnomalyDetector(request -> request.anomalyDetectorArn(arn).enabled(false));
        Stack updated = stack.update(template(AFTER, ""), "UPDATE_COMPLETE");
        assertEquals(arn, output(updated, "Ref"));
        assertEquals("PAUSED", output(updated, "Status"), "a stack does not start what was paused");
        GetLogAnomalyDetectorResponse after = detector(arn);
        assertEquals("after", after.detectorName());
        assertEquals(List.of(logGroup("two")), after.logGroupArnList());
        assertEquals("ONE_HOUR", after.evaluationFrequencyAsString());
        assertEquals("ERROR", after.filterPattern(), "no update takes a pattern away");
        assertEquals(14L, after.anomalyVisibilityTime());

        stack.update(template(AFTER + ", \"KmsKeyId\": \"arn:aws:kms:us-east-1:000000000000:key/1\"", ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(null, detector(arn).kmsKeyId());

        stack.update("{\"Resources\": {" + groups() + "}}", "UPDATE_COMPLETE");
        assertRefused("ResourceNotFoundException", () -> detector(arn));
    }

    @Test
    void theApiPausesTagsAndListsADetector() {
        stack.create("{\"Resources\": {" + groups() + "}}");
        String one = create(request -> request.logGroupArnList(logGroup("one")).tags(Map.of("stage", "beta")));
        String two = create(request -> request.logGroupArnList(logGroup("two")).detectorName("two"));

        assertEquals(21L, detector(one).anomalyVisibilityTime());
        assertEquals(List.of(logGroup("two")), detector(two).logGroupArnList());
        assertEquals(List.of(two), logs().listLogAnomalyDetectors(request -> request.filterLogGroupArn(logGroup("two")))
                .anomalyDetectors().stream().map(found -> found.anomalyDetectorArn()).toList());
        List<String> listed = logs().listLogAnomalyDetectorsPaginator(request -> request.limit(1)).anomalyDetectors()
                .stream().map(found -> found.anomalyDetectorArn()).toList();
        assertTrue(listed.containsAll(List.of(one, two)));
        assertEquals(List.of(), logs().listAnomalies(request -> request.anomalyDetectorArn(one)).anomalies());

        logs().tagResource(request -> request.resourceArn(one).tags(Map.of("team", "a")));
        logs().untagResource(request -> request.resourceArn(one).tagKeys("stage"));
        assertEquals(Map.of("team", "a"), logs().listTagsForResource(request -> request.resourceArn(one)).tags());

        logs().updateLogAnomalyDetector(request -> request.anomalyDetectorArn(one).enabled(false)
                .filterPattern("WARN"));
        assertEquals("PAUSED", detector(one).anomalyDetectorStatusAsString());
        assertEquals("WARN", detector(one).filterPattern());

        for (String arn : List.of(one, two)) {
            logs().deleteLogAnomalyDetector(request -> request.anomalyDetectorArn(arn));
            assertRefused("ResourceNotFoundException", () -> logs().deleteLogAnomalyDetector(request ->
                    request.anomalyDetectorArn(arn)));
            assertRefused("ResourceNotFoundException", () -> logs().listTagsForResource(request ->
                    request.resourceArn(arn)));
            assertRefused("ResourceNotFoundException", () -> logs().listAnomalies(request ->
                    request.anomalyDetectorArn(arn)));
        }
    }

    @Test
    void aDetectorIsRefusedOnWhatItCannotWatch() {
        stack.create("{\"Resources\": {" + groups() + "}}");
        String rare = stack.name() + "-rare";
        logs().createLogGroup(request -> request.logGroupName(rare).logGroupClass(LogGroupClass.INFREQUENT_ACCESS));
        String one = logGroup("one");
        for (List<String> groups : List.of(List.<String>of(), List.of(one, logGroup("two")), List.of("one"),
                List.of(one + ":*"), List.of(logGroup("rare")))) {
            assertRefused("InvalidParameterException", () -> create(request -> request.logGroupArnList(groups)));
        }
        for (String missing : List.of(logGroup("three"), one.replace("us-east-1", "eu-west-1"))) {
            assertRefused("ResourceNotFoundException", () -> create(request -> request.logGroupArnList(missing)));
        }
        assertRefused("InvalidParameterException", () -> create(request -> request.logGroupArnList(one)
                .anomalyVisibilityTime(6L)));
        assertRefused("InvalidParameterException", () -> create(request -> request.logGroupArnList(one)
                .evaluationFrequency("TWO_MIN")));
        for (String key : List.of("alias/none", "arn:aws:kms:us-east-1:000000000000:key/none")) {
            assertRefused("InvalidParameterException", () -> create(request -> request.logGroupArnList(one)
                    .kmsKeyId(key)));
        }
        assertEquals(List.of(), logs().listLogAnomalyDetectors(request -> request.filterLogGroupArn(one))
                .anomalyDetectors());
        logs().deleteLogGroup(request -> request.logGroupName(rare));
    }

    private void assertBefore(String arn) {
        GetLogAnomalyDetectorResponse detector = detector(arn);
        assertEquals("before", detector.detectorName());
        assertEquals(List.of(logGroup("one")), detector.logGroupArnList());
        assertEquals("ERROR", detector.filterPattern());
        assertEquals("FIVE_MIN", detector.evaluationFrequencyAsString());
        assertEquals(14L, detector.anomalyVisibilityTime());
        assertEquals("TRAINING", detector.anomalyDetectorStatusAsString());
        assertTrue(detector.creationTimeStamp() > 0);
    }

    private static void assertRefused(String code, Runnable call) {
        assertEquals(code, assertThrows(CloudWatchLogsException.class, call::run).awsErrorDetails().errorCode());
    }

    private String create(Consumer<CreateLogAnomalyDetectorRequest.Builder> request) {
        return logs().createLogAnomalyDetector(request).anomalyDetectorArn();
    }

    private GetLogAnomalyDetectorResponse detector(String arn) {
        return logs().getLogAnomalyDetector(request -> request.anomalyDetectorArn(arn));
    }

    private String logGroup(String name) {
        return "arn:aws:logs:us-east-1:000000000000:log-group:" + stack.name() + "-" + name;
    }

    private CloudWatchLogsClient logs() {
        return stack.client(CloudWatchLogsClient.builder());
    }

    private String groups() {
        return """
                "One": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "%1$s-one"}},
                "Two": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "%1$s-two"}}"""
                .formatted(stack.name());
    }

    private String template(String properties, String resources) {
        return """
                {"Resources": {%s, "Detector": {"Type": "AWS::Logs::LogAnomalyDetector", "Properties": {%s}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Detector"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Detector", "AnomalyDetectorArn"]}},
                   "Status": {"Value": {"Fn::GetAtt": ["Detector", "AnomalyDetectorStatus"]}}}}"""
                .formatted(groups(), properties, resources);
    }
}
