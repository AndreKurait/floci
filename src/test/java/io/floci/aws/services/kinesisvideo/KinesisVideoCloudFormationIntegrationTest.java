package io.floci.aws.services.kinesisvideo;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kinesisvideo.model.KinesisVideoStream;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::KinesisVideo::Stream}. */
@QuarkusTest
class KinesisVideoCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Inject
    KinesisVideoService kinesisVideo;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-kinesisvideo");

    @Test
    void aStreamChangesInPlaceAndRollsBack() {
        String named = "\"Name\": \"" + stack.name() + "\", ";
        Stack created = stack.create(template(named, "one", 24, ""));
        assertEquals(stack.name(), output(created, "Stream"));
        String arn = output(created, "Arn");
        assertHas("one", 24, stack.name(), arn);

        stack.update(template(named, "two", 2, CfnStackWaits.failingResourceAfter("Stream")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one", 24, stack.name(), arn);

        stack.update(template(named, "two", 2, ""), "UPDATE_COMPLETE");
        assertHas("two", 2, stack.name(), arn);

        String renamed = stack.name() + "-renamed";
        Stack replaced = stack.update(template("\"Name\": \"" + renamed + "\", ", "two", 2, ""), "UPDATE_COMPLETE");
        assertHas("two", 2, renamed, output(replaced, "Arn"));
        assertThrows(AwsException.class, () -> stream(stack.name()));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(AwsException.class, () -> stream(renamed));
    }

    @Test
    void aStreamGetsANameAndATakenOneIsRefused() {
        Stack created = stack.create(template("", "one", 0, ""));
        String name = output(created, "Stream");
        assertTrue(name.startsWith(stack.name() + "-Stream-"), name);

        String other = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), other,
                template("\"Name\": \"" + name + "\", ", "two", 1, ""), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(other);
        assertHas("one", 0, name, output(created, "Arn"));
    }

    private KinesisVideoStream stream(String name) {
        return kinesisVideo.describeStream(REGION, ACCOUNT, name, null);
    }

    private void assertHas(String value, int retention, String name, String arn) {
        KinesisVideoStream stream = stream(name);
        assertEquals(arn, stream.streamArn());
        assertEquals("device-" + value, stream.deviceName());
        assertEquals("video/" + value, stream.mediaType());
        assertEquals(retention, stream.dataRetentionInHours());
        assertEquals(Map.of("Owner", value), StackTags.others(stream.tags()));
    }

    private static String template(String name, String value, int retention, String more) {
        return """
                {"Resources": {"Stream": {"Type": "AWS::KinesisVideo::Stream", "Properties": {%1$s
                  "DeviceName": "device-%2$s", "MediaType": "video/%2$s", "DataRetentionInHours": %3$d,
                  "Tags": [{"Key": "Owner", "Value": "%2$s"}]}}%4$s},
                 "Outputs": {"Stream": {"Value": {"Ref": "Stream"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Stream", "Arn"]}}}}""".formatted(name, value, retention, more);
    }
}
