package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.datasync.model.DataSyncLocation;
import io.floci.aws.services.datasync.model.DataSyncTask;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The {@code AWS::DataSync} types. */
@QuarkusTest
class DataSyncCloudFormationIntegrationTest {

    @Inject
    DataSyncService dataSync;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-datasync");

    @Test
    void agentsLocationsAndTasksChangeInPlaceAndRollBack() {
        Stack created = stack.create(transfer("source", "one", ""));
        String agent = output(created, "Agent");
        String share = output(created, "Share");
        String task = output(created, "Task");
        assertEquals("PUBLIC", output(created, "Endpoint"));
        assertEquals("AVAILABLE", output(created, "Status"));
        assertEquals("smb://one.example.com/one", output(created, "ShareUri"));
        assertHas("one", agent, share, task);

        stack.update(transfer("source", "two", CfnStackWaits.failingResourceAfter("Task")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one", agent, share, task);

        Stack updated = stack.update(transfer("source", "two", ""), "UPDATE_COMPLETE");
        assertEquals("smb://two.example.com/two", output(updated, "ShareUri"));
        assertHas("two", agent, share, task);

        // Another bucket makes another location, and so another task.
        Stack replaced = stack.update(transfer("archive", "two", ""), "UPDATE_COMPLETE");
        assertNotEquals(task, output(replaced, "Task"));
        assertThrows(AwsException.class, () -> dataSync.getTask(task));
        assertHas("two", agent, share, output(replaced, "Task"));

        CfnStackWaits.deleteStack(stack.name());
        assertFalse(dataSync.exists(agent) || dataSync.exists(share) || dataSync.exists(output(replaced, "Task")));
    }

    @Test
    void anAzureLocationKeepsItsSettingsUnderTheNamesOfTheApi() {
        String template = """
                {"Resources": {"Blobs": {"Type": "AWS::DataSync::LocationAzureBlob", "Properties": {
                  "AzureBlobContainerUrl": "https://account.blob.core.windows.net/box", "AzureAccessTier": "%1$s",
                  "AzureBlobType": "BLOCK", "AzureBlobAuthenticationType": "SAS", "Subdirectory": "/%1$s",
                  "AzureBlobSasConfiguration": {"AzureBlobSasToken": "sp=r&sig=%1$s"}}}},
                 "Outputs": {"Blobs": {"Value": {"Ref": "Blobs"}}}}""";
        String blobs = output(stack.create(template.formatted("COOL")), "Blobs");
        assertBlobs("COOL", blobs);

        stack.update(template.formatted("ARCHIVE"), "UPDATE_COMPLETE");
        assertBlobs("ARCHIVE", blobs);
    }

    private void assertBlobs(String tier, String arn) {
        DataSyncLocation location = dataSync.getLocation(arn);
        assertEquals("azure-blob://account.blob.core.windows.net/box/" + tier, location.getLocationUri());
        assertEquals(tier, location.getConfiguration().path("AccessTier").asString());
        assertEquals("SAS", location.getConfiguration().path("AuthenticationType").asString());
        assertFalse(location.getConfiguration().toString().contains("sig="), "The token is not stored");
    }

    private void assertHas(String value, String agent, String share, String task) {
        assertEquals(value, dataSync.getAgent(agent).getName());
        DataSyncLocation location = dataSync.getLocation(share);
        assertEquals("smb://" + value + ".example.com/" + value, location.getLocationUri());
        assertEquals(value, location.getConfiguration().path("User").asString());
        DataSyncTask transfer = dataSync.getTask(task);
        assertEquals(value, transfer.getName());
        assertEquals("/" + value, transfer.getExcludes().at("/0/Value").asString());
        assertEquals("one".equals(value) ? 1048576 : 2097152, transfer.getOptions().path("BytesPerSecond").asInt());
        for (String arn : new String[] {agent, share, task}) {
            assertEquals(Map.of("Owner", value), StackTags.others(dataSync.listTagsForResource(arn)));
        }
    }

    private static String transfer(String bucket, String value, String more) {
        return """
                {"Resources": {
                  "Agent": {"Type": "AWS::DataSync::Agent", "Properties": {
                    "ActivationKey": "AAAAA-7AAAA-GG7MC-3I9R3-27COD", "AgentName": "%2$s",
                    "Tags": [{"Key": "Owner", "Value": "%2$s"}]}},
                  "Share": {"Type": "AWS::DataSync::LocationSMB", "Properties": {
                    "AgentArns": [{"Ref": "Agent"}], "ServerHostname": "%2$s.example.com", "Subdirectory": "/%2$s",
                    "User": "%2$s", "Password": "secret-%2$s", "Tags": [{"Key": "Owner", "Value": "%2$s"}]}},
                  "Bucket": {"Type": "AWS::DataSync::LocationS3", "Properties": {
                    "S3BucketArn": "arn:aws:s3:::%1$s",
                    "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/%2$s"}}},
                  "Task": {"Type": "AWS::DataSync::Task", "Properties": {
                    "Name": "%2$s", "SourceLocationArn": {"Ref": "Bucket"},
                    "DestinationLocationArn": {"Fn::GetAtt": ["Share", "LocationArn"]},
                    "Options": {"BytesPerSecond": %3$d},
                    "Excludes": [{"FilterType": "SIMPLE_PATTERN", "Value": "/%2$s"}],
                    "Tags": [{"Key": "Owner", "Value": "%2$s"}]}}%4$s},
                 "Outputs": {
                   "Agent": {"Value": {"Fn::GetAtt": ["Agent", "AgentArn"]}},
                   "Endpoint": {"Value": {"Fn::GetAtt": ["Agent", "EndpointType"]}},
                   "Share": {"Value": {"Ref": "Share"}},
                   "ShareUri": {"Value": {"Fn::GetAtt": ["Share", "LocationUri"]}},
                   "Task": {"Value": {"Ref": "Task"}},
                   "Status": {"Value": {"Fn::GetAtt": ["Task", "Status"]}}}}"""
                .formatted(bucket, value, "one".equals(value) ? 1048576 : 2097152, more);
    }
}
