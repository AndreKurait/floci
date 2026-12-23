package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.ClusterSubnetGroup;
import software.amazon.awssdk.services.redshift.model.Subnet;
import software.amazon.awssdk.services.redshift.model.Tag;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::Redshift::ClusterSubnetGroup} leaves behind, read back through
 * the AWS SDK: a later resource fails the update after the group took another description, other subnets
 * and another tag, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
class RedshiftSubnetGroupRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rs-subnet-group-rollback");

    // Catches: a subnet group whose update changed its description, its subnets and a tag kept all three
    // after the rollback, so clusters created in the group landed in the failed update's subnets.
    @Test
    void aLaterFailureGivesTheGroupItsPreviousDescriptionSubnetsAndTags() {
        String name = "cfn-rb-sg-" + Long.toString(System.nanoTime(), 36);
        stack.create(template(name, "before", "subnet-12345678", "blue", ""));

        stack.update(template(name, "after", "subnet-87654321", "green",
                CfnStackWaits.failingResourceAfter("SubnetGroup")), "UPDATE_ROLLBACK_COMPLETE");

        ClusterSubnetGroup restored = stack.client(RedshiftClient.builder())
                .describeClusterSubnetGroups(request -> request.clusterSubnetGroupName(name))
                .clusterSubnetGroups().getFirst();
        assertEquals("before", restored.description());
        assertEquals(List.of("subnet-12345678"), restored.subnets().stream().map(Subnet::subnetIdentifier).toList());
        assertEquals(List.of("blue"), restored.tags().stream().map(Tag::value).toList());
    }

    private static String template(String name, String description, String subnetId, String env, String failing) {
        return """
                {
                  "Resources": {
                    "SubnetGroup": {
                      "Type": "AWS::Redshift::ClusterSubnetGroup",
                      "Properties": {
                        "ClusterSubnetGroupName": "%s",
                        "Description": "%s",
                        "SubnetIds": ["%s"],
                        "Tags": [{"Key": "env", "Value": "%s"}]
                      }
                    }%s
                  }
                }
                """.formatted(name, description, subnetId, env, failing);
    }
}
