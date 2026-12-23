package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricStreamResponse;
import software.amazon.awssdk.services.cloudwatch.model.MetricStreamOutputFormat;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::CloudWatch::MetricStream} through the AWS SDK. */
@QuarkusTest
class CloudFormationCloudWatchMetricStreamIntegrationTest {

    private static final String BEFORE = """
            "OutputFormat": "json", "IncludeLinkedAccountsMetrics": true,
            "IncludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]}],
            "StatisticsConfigurations": [{"AdditionalStatistics": ["p90"],
              "IncludeMetrics": [{"Namespace": "AWS/SQS", "MetricName": "NumberOfMessagesSent"}]}],
            "Tags": [{"Key": "stage", "Value": "old"}, {"Key": "dropped", "Value": "x"}]""";
    private static final String AFTER = """
            "OutputFormat": "opentelemetry1.0", "ExcludeFilters": [{"Namespace": "AWS/EC2"}],
            "Tags": [{"Key": "stage", "Value": "new"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-metric-stream");

    @Test
    void aStreamIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template(BEFORE, ""));
        String name = output(created, "Name");
        assertThat(name, startsWith(stack.name() + "-Stream-"));
        GetMetricStreamResponse made = stream(name);
        assertEquals(made.arn(), output(created, "Arn"));
        assertEquals(made.creationDate().toString(), output(created, "Created"));
        assertEquals("running", output(created, "State"));
        assertBefore(name);
        cloudWatch().tagResource(request -> request.resourceARN(made.arn())
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template(AFTER, CfnStackWaits.failingResourceAfter("Stream")), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(name);
        assertEquals(Map.of("stage", "old", "dropped", "x", "owner", "ops"), tags(name));

        stack.update(template(AFTER, ""), "UPDATE_COMPLETE");
        GetMetricStreamResponse updated = stream(name);
        assertEquals(MetricStreamOutputFormat.OPENTELEMETRY1_0, updated.outputFormat());
        assertEquals(List.of(), updated.includeFilters());
        assertEquals("AWS/EC2", updated.excludeFilters().getFirst().namespace());
        assertEquals(List.of(), updated.statisticsConfigurations());
        assertFalse(updated.includeLinkedAccountsMetrics());
        assertEquals(Map.of("stage", "new", "owner", "ops"), tags(name));

        String renamed = stack.name() + "-named";
        assertEquals(renamed, output(stack.update(template("\"Name\": \"" + renamed + "\"," + AFTER, ""),
                "UPDATE_COMPLETE"), "Name"));
        assertEquals(Map.of("stage", "new"), tags(renamed));
        assertThrows(ResourceNotFoundException.class, () -> stream(name));

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        assertThrows(ResourceNotFoundException.class, () -> stream(renamed));
    }

    private void assertBefore(String name) {
        GetMetricStreamResponse stream = stream(name);
        assertEquals("arn:aws:firehose:us-east-1:000000000000:deliverystream/metrics", stream.firehoseArn());
        assertEquals("arn:aws:iam::000000000000:role/metrics", stream.roleArn());
        assertEquals(MetricStreamOutputFormat.JSON, stream.outputFormat());
        assertEquals("AWS/SQS", stream.includeFilters().getFirst().namespace());
        assertEquals(List.of("NumberOfMessagesSent"), stream.includeFilters().getFirst().metricNames());
        assertEquals(List.of("p90"), stream.statisticsConfigurations().getFirst().additionalStatistics());
        assertTrue(stream.includeLinkedAccountsMetrics());
    }

    private static String template(String properties, String more) {
        return """
                {"Resources": {"Stream": {"Type": "AWS::CloudWatch::MetricStream", "Properties": {
                    "FirehoseArn": "arn:aws:firehose:us-east-1:000000000000:deliverystream/metrics",
                    "RoleArn": "arn:aws:iam::000000000000:role/metrics", %s}}%s},
                 "Outputs": {
                    "Name": {"Value": {"Ref": "Stream"}},
                    "Arn": {"Value": {"Fn::GetAtt": ["Stream", "Arn"]}},
                    "Created": {"Value": {"Fn::GetAtt": ["Stream", "CreationDate"]}},
                    "State": {"Value": {"Fn::GetAtt": ["Stream", "State"]}}}}
                """.formatted(properties, more);
    }

    private GetMetricStreamResponse stream(String name) {
        return cloudWatch().getMetricStream(request -> request.name(name));
    }

    private Map<String, String> tags(String name) {
        return cloudWatch().listTagsForResource(request -> request.resourceARN(stream(name).arn())).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private CloudWatchClient cloudWatch() {
        return stack.client(CloudWatchClient.builder());
    }
}
