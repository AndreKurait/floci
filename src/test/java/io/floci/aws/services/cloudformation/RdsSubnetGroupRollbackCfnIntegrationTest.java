package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBSubnetGroup;
import software.amazon.awssdk.services.rds.model.Subnet;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::RDS::DBSubnetGroup} leaves behind, read back through the AWS
 * SDK: a later resource fails the update after the group took other subnets and another tag, and the
 * rollback gives back the subnets, and so the network the group places a database in, and the tag.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsSubnetGroupRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-subnet-group-rollback");

    // Catches: a subnet group whose update moved it to other subnets kept the new subnets after the
    // rollback, so a database placed in the group landed in a network the previous template never named.
    @Test
    void aLaterFailureGivesTheGroupItsPreviousSubnets() {
        Stack created = stack.create(template("SubnetA", "SubnetB", "blue", ""));

        stack.update(template("SubnetB", "SubnetC", "blue", CfnStackWaits.failingResourceAfter("Group")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of(output(created, "SubnetA"), output(created, "SubnetB")),
                subnetsOf(output(created, "GroupName")));
    }

    // Catches: a subnet group whose update changed a tag kept the new tag after the rollback.
    @Test
    void aLaterFailureGivesTheGroupItsPreviousTags() {
        Stack created = stack.create(template("SubnetA", "SubnetB", "blue", ""));
        String arn = group(output(created, "GroupName")).dbSubnetGroupArn();

        stack.update(template("SubnetA", "SubnetB", "green", CfnStackWaits.failingResourceAfter("Group")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of("env=blue"), rds().listTagsForResource(request -> request.resourceName(arn))
                .tagList().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(RdsSubnetGroupRollbackCfnIntegrationTest::pair)
                .collect(Collectors.toSet()));
    }

    private Set<String> subnetsOf(String name) {
        return group(name).subnets().stream().map(Subnet::subnetIdentifier).collect(Collectors.toSet());
    }

    private DBSubnetGroup group(String name) {
        return rds().describeDBSubnetGroups(request -> request.dbSubnetGroupName(name)).dbSubnetGroups().getFirst();
    }

    private static String pair(Tag tag) {
        return tag.key() + "=" + tag.value();
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private static String template(String first, String second, String tag, String failing) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.45.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "SubnetC": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.45.3.0/24", "AvailabilityZone": "us-east-1c"}},
                  "Group": {"Type": "AWS::RDS::DBSubnetGroup", "Properties": {
                    "DBSubnetGroupDescription": "rollback",
                    "SubnetIds": [{"Ref": "%s"}, {"Ref": "%s"}],
                    "Tags": [{"Key": "env", "Value": "%s"}]}}%s
                }, "Outputs": {
                  "GroupName": {"Value": {"Ref": "Group"}},
                  "SubnetA": {"Value": {"Ref": "SubnetA"}},
                  "SubnetB": {"Value": {"Ref": "SubnetB"}},
                  "SubnetC": {"Value": {"Ref": "SubnetC"}}
                }}
                """.formatted(first, second, tag, failing);
    }
}
