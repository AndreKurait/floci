package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConfigException;
import software.amazon.awssdk.services.config.model.ConfigurationAggregator;
import software.amazon.awssdk.services.config.model.ConfigurationRecorder;
import software.amazon.awssdk.services.config.model.ConformancePackDetail;
import software.amazon.awssdk.services.config.model.DeliveryChannel;
import software.amazon.awssdk.services.config.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::Config::*} types other than the rule through the AWS SDK. */
@QuarkusTest
class CloudFormationConfigServiceIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-config");

    /**
     * The channel, listed first here, needs the recorder, and the recorder starts only with the channel. While it
     * runs, AWS Config does not let the channel go.
     */
    @Test
    void aRecorderStartsWithItsChannelAndBothGoWithTheStack() {
        String account = "471100000001";
        CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), account, Region.EU_WEST_3);
        ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.EU_WEST_3);
        String old = recording("arn:aws:iam::471100000001:role/old", """
                , "RecordingGroup": {"AllSupported": false, "ResourceTypes": ["AWS::EC2::Volume"]},
                "RecordingMode": {"RecordingFrequency": "DAILY"}""", """
                "S3BucketName": "old", "SnsTopicARN": "arn:aws:sns:eu-west-3:471100000001:old",
                "ConfigSnapshotDeliveryProperties": {"DeliveryFrequency": "Six_Hours"}""", "");
        Stack created = CfnStackWaits.createStack(stacks, stack.name(), old, "CREATE_COMPLETE");
        assertEquals("default", output(created, "Recorder"));
        assertEquals(recorder(config).arn(), output(created, "RecorderArn"));
        assertEquals("delivery", output(created, "Channel"));
        assertTrue(recording(config));
        assertRecording(config, "old");

        String changed = recording("arn:aws:iam::471100000001:role/new", "", "\"S3BucketName\": \"new\"", "");
        CfnStackWaits.updateStack(stacks, stack.name(), recording("arn:aws:iam::471100000001:role/new", "",
                "\"S3BucketName\": \"new\"", CfnStackWaits.failingResourceAfter("Channel")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertRecording(config, "old");
        CfnStackWaits.updateStack(stacks, stack.name(), changed, "UPDATE_COMPLETE");
        assertRecording(config, "new");

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stacks, second, """
                {"Resources": {"Another": {"Type": "AWS::Config::ConfigurationRecorder", "Properties": {
                  "Name": "another", "RoleARN": "arn:aws:iam::471100000001:role/other"}}}}""", "ROLLBACK_COMPLETE");
        assertTrue(stacks.describeStackEvents(request -> request.stackName(second)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).anyMatch(reason -> reason != null
                        && reason.contains("the number of configuration recorders you can create")));
        CfnStackWaits.deleteStack(stacks, second);
        assertRecording(config, "new");

        CfnStackWaits.deleteStack(stacks, stack.name());
        assertTrue(config.describeConfigurationRecorders().configurationRecorders().isEmpty());
        assertTrue(config.describeDeliveryChannels().deliveryChannels().isEmpty());
    }

    @Test
    void aRecorderThatIsNotToStartStaysStopped() {
        String account = "471100000002";
        CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), account, Region.EU_WEST_3);
        ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.EU_WEST_3);
        CfnStackWaits.createStack(stacks, stack.name(), recording("arn:aws:iam::471100000002:role/r",
                ", \"StartedOnCreate\": false", "\"S3BucketName\": \"b\"", ""), "CREATE_COMPLETE");
        assertFalse(recording(config));
        CfnStackWaits.deleteStack(stacks, stack.name());
    }

    @Test
    void anAggregatorItsAuthorizationAndAConformancePackFollowTheTemplate() {
        String first = collected("""
                "AccountAggregationSources": [{"AccountIds": ["111111111111"], "AwsRegions": ["us-east-1"]}]""",
                "\"DeliveryS3Bucket\": \"packs\", \"TemplateBody\": \"one\"", "old", "");
        Stack created = stack.create(first);
        assertEquals("arn:aws:config:us-east-1:000000000000:aggregation-authorization/471100000003/eu-west-3",
                output(created, "Authorization"));
        assertEquals(output(created, "Authorization"), output(created, "AuthorizationArn"));
        assertEquals(aggregator().configurationAggregatorArn(), output(created, "AggregatorArn"));
        assertEquals(pack().conformancePackArn(), output(created, "PackArn"));
        assertEquals("CUSTOM", output(created, "PackType"));
        assertCollected(created, "old");

        String organization = """
                "OrganizationAggregationSource": {"AllAwsRegions": true,
                  "RoleArn": "arn:aws:iam::000000000000:role/organization"}""";
        stack.update(collected(organization, "\"TemplateBody\": \"two\"", "new",
                CfnStackWaits.failingResourceAfter("Pack")), "UPDATE_ROLLBACK_COMPLETE");
        assertCollected(created, "old");

        stack.update(collected(organization, "\"TemplateBody\": \"two\"", "new", ""), "UPDATE_COMPLETE");
        assertCollected(created, "new");

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(ConfigException.class, this::aggregator);
        assertThrows(ConfigException.class, this::pack);
        assertTrue(config().describeAggregationAuthorizations().aggregationAuthorizations().stream()
                .noneMatch(authorization -> "471100000003".equals(authorization.authorizedAccountId())));
    }

    /** What an update drops stays: the recording group and mode, the topic and the frequency. */
    private static void assertRecording(ConfigClient config, String stage) {
        ConfigurationRecorder recorder = recorder(config);
        assertTrue(recorder.roleARN().endsWith("role/" + stage));
        assertEquals(List.of("AWS::EC2::Volume"), recorder.recordingGroup().resourceTypesAsStrings());
        assertEquals("DAILY", recorder.recordingMode().recordingFrequencyAsString());
        DeliveryChannel channel = config.describeDeliveryChannels(request -> request.deliveryChannelNames("delivery"))
                .deliveryChannels().getFirst();
        assertEquals(stage, channel.s3BucketName());
        assertEquals("arn:aws:sns:eu-west-3:471100000001:old", channel.snsTopicARN());
        assertEquals("Six_Hours", channel.configSnapshotDeliveryProperties().deliveryFrequencyAsString());
    }

    private void assertCollected(Stack created, String stage) {
        ConfigurationAggregator aggregator = aggregator();
        ConformancePackDetail pack = pack();
        if ("old".equals(stage)) {
            assertEquals(List.of("111111111111"), aggregator.accountAggregationSources().getFirst().accountIds());
            assertEquals("packs", pack.deliveryS3Bucket());
        } else {
            assertTrue(aggregator.accountAggregationSources().isEmpty());
            assertTrue(aggregator.organizationAggregationSource().allAwsRegions());
        }
        for (String arn : List.of("AuthorizationArn", "AggregatorArn", "PackArn")) {
            assertEquals(Map.of("stage", stage), config()
                    .listTagsForResource(request -> request.resourceArn(output(created, arn))).tags().stream()
                    .collect(Collectors.toMap(Tag::key, Tag::value)));
        }
    }

    private static String recording(String role, String recorder, String channel, String more) {
        return """
                {"Resources": {
                  "Channel": {"Type": "AWS::Config::DeliveryChannel", "Properties": {"Name": "delivery", %s}},
                  "Recorder": {"Type": "AWS::Config::ConfigurationRecorder", "Properties": {"RoleARN": "%s"%s}}%s},
                 "Outputs": {"Recorder": {"Value": {"Ref": "Recorder"}}, "Channel": {"Value": {"Ref": "Channel"}},
                   "RecorderArn": {"Value": {"Fn::GetAtt": ["Recorder", "ResourceARN"]}}}}
                """.formatted(channel, role, recorder, more);
    }

    private String collected(String sources, String pack, String stage, String more) {
        String tags = "\"Tags\": [{\"Key\": \"stage\", \"Value\": \"%s\"}]".formatted(stage);
        return """
                {"Resources": {
                  "Authorization": {"Type": "AWS::Config::AggregationAuthorization", "Properties": {
                    "AuthorizedAccountId": "471100000003", "AuthorizedAwsRegion": "eu-west-3", %2$s}},
                  "Aggregator": {"Type": "AWS::Config::ConfigurationAggregator", "Properties": {
                    "ConfigurationAggregatorName": "%1$s", %3$s, %2$s}},
                  "Pack": {"Type": "AWS::Config::ConformancePack", "Properties": {
                    "ConformancePackName": "%1$s", %4$s, %2$s}}%5$s},
                 "Outputs": {
                   "Authorization": {"Value": {"Ref": "Authorization"}},
                   "AuthorizationArn": {"Value": {"Fn::GetAtt": ["Authorization", "AggregationAuthorizationArn"]}},
                   "AggregatorArn": {"Value": {"Fn::GetAtt": ["Aggregator", "ConfigurationAggregatorArn"]}},
                   "PackArn": {"Value": {"Fn::GetAtt": ["Pack", "ConformancePackArn"]}},
                   "PackType": {"Value": {"Fn::GetAtt": ["Pack", "Type"]}}}}
                """.formatted(stack.name(), tags, sources, pack, more);
    }

    private static ConfigurationRecorder recorder(ConfigClient config) {
        return config.describeConfigurationRecorders(request -> request.configurationRecorderNames("default"))
                .configurationRecorders().getFirst();
    }

    private static boolean recording(ConfigClient config) {
        return config.describeConfigurationRecorderStatus().configurationRecordersStatus().getFirst().recording();
    }

    private ConfigurationAggregator aggregator() {
        return config().describeConfigurationAggregators(
                request -> request.configurationAggregatorNames(stack.name())).configurationAggregators().getFirst();
    }

    private ConformancePackDetail pack() {
        return config().describeConformancePacks(request -> request.conformancePackNames(stack.name()))
                .conformancePackDetails().getFirst();
    }

    private ConfigClient config() {
        return stack.client(ConfigClient.builder());
    }
}
