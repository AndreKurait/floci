package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.Destination;
import software.amazon.awssdk.services.efs.model.FileSystemDescription;
import software.amazon.awssdk.services.efs.model.ReplicationNotFoundException;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The replication a file system's template declares: made on create, changed and ended on update, put back on failure. */
@QuarkusTest
class CloudFormationEfsReplicationIntegrationTest {

    private static final String TO_REGION = ",'ReplicationConfiguration':{'Destinations':[{'Region':'%s'}]}";
    private static final String TO_SYSTEM = ",'ReplicationConfiguration':{'Destinations':[{'FileSystemId':{'Ref':'%s'}}]}";
    private static final String TO_NOTHING = "";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-efs-replication");

    @Test
    void aNewDestinationIsMadeInItsRegionAndStaysWhenTheReplicationEnds() {
        String source = output(stack.create(template("one", TO_REGION.formatted("eu-west-1"), "")), "Source");
        Destination first = destination(source);
        assertEquals("eu-west-1", first.region());
        assertTrue(fileSystem(first).encrypted());
        assertEquals("REPLICATING", protection(first));

        stack.update(template("two", TO_REGION.formatted("eu-west-1"), ""), "UPDATE_COMPLETE");
        assertEquals(first.fileSystemId(), destination(source).fileSystemId());

        stack.update(template("two", TO_REGION.formatted("us-west-2"), ""), "UPDATE_COMPLETE");
        Destination second = destination(source);
        assertEquals("us-west-2", second.region());
        assertNotEquals(first.fileSystemId(), second.fileSystemId());
        assertEquals("ENABLED", protection(first));

        stack.update(template("two", TO_NOTHING, ""), "UPDATE_COMPLETE");
        assertThrows(ReplicationNotFoundException.class, () -> destination(source));
        assertEquals("ENABLED", protection(second));
    }

    @Test
    void aFileSystemOfTheStackStaysTheDestinationThroughUpdatesAndTheirRollbacks() {
        Stack created = stack.create(template("one", TO_SYSTEM.formatted("Copy"), ""));
        String source = output(created, "Source");
        String copy = output(created, "Copy");
        assertEquals(copy, destination(source).fileSystemId());

        // Both file systems are provisioned again, the destination while its protection is the replication's.
        stack.update(template("two", TO_SYSTEM.formatted("Copy"), ""), "UPDATE_COMPLETE");
        assertEquals(copy, destination(source).fileSystemId());

        String failure = CfnStackWaits.failingResourceAfter("Files").replace('"', '\'');
        stack.update(template("three", TO_NOTHING, failure), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(copy, destination(source).fileSystemId());
        assertEquals("REPLICATING", protection(destination(source)));

        stack.update(template("three", TO_SYSTEM.formatted("Other"), failure), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(copy, destination(source).fileSystemId());
        assertEquals("DISABLED", protection(Destination.builder().region("us-east-1")
                .fileSystemId(output(created, "Other")).build()));

        stack.update(template("three", TO_SYSTEM.formatted("Other"), ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Other"), destination(source).fileSystemId());
    }

    private Destination destination(String source) {
        return stack.client(EfsClient.builder()).describeReplicationConfigurations(request -> request
                .fileSystemId(source)).replications().getFirst().destinations().getFirst();
    }

    private static String protection(Destination destination) {
        return fileSystem(destination).fileSystemProtection().replicationOverwriteProtectionAsString();
    }

    private static FileSystemDescription fileSystem(Destination destination) {
        try (EfsClient efs = AwsTestClients.create(EfsClient.builder(), "test", Region.of(destination.region()))) {
            return efs.describeFileSystems(request -> request.fileSystemId(destination.fileSystemId())).fileSystems()
                    .getFirst();
        }
    }

    private static String template(String tag, String replication, String more) {
        String tags = "'FileSystemTags':[{'Key':'step','Value':'" + tag + "'}]";
        String destination = "{'Type':'AWS::EFS::FileSystem','Properties':{" + tags
                + ",'FileSystemProtection':{'ReplicationOverwriteProtection':'DISABLED'}}}";
        return """
                {'Resources':{'Copy':%s,'Other':%s,'Files':{'Type':'AWS::EFS::FileSystem','Properties':{%s%s}}%s},
                 'Outputs':{'Source':{'Value':{'Ref':'Files'}},'Copy':{'Value':{'Ref':'Copy'}},
                            'Other':{'Value':{'Ref':'Other'}}}}
                """.formatted(destination, destination, tags, replication, more).replace('\'', '"');
    }
}
