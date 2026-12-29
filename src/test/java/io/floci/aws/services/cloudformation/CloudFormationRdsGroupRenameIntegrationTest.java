package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterParameterGroup;
import software.amazon.awssdk.services.rds.model.DBParameterGroup;
import software.amazon.awssdk.services.rds.model.DBSubnetGroup;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A template that gives an RDS subnet group, parameter group and cluster parameter group other names: the
 * groups under the old names go once the update commits, stay when it fails, and stay under
 * {@code UpdateReplacePolicy: Retain}.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsGroupRenameIntegrationTest {

    private static final List<String> ALL = List.of("subnet", "parameter", "cluster");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-group-rename");

    @Test
    void renamedGroupsAreDeletedOnlyWhenTheUpdateCommitsAndComeBackWhenItFails() {
        String old = stack.name() + "-old";
        String renamed = stack.name() + "-new";
        stack.create(template(old, null, false));
        assertEquals(ALL, existing(old));

        // A later resource fails the update: the new groups go again and the old ones were never touched.
        stack.update(template(renamed, null, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(ALL, existing(old));
        assertEquals(List.of(), existing(renamed));

        stack.update(template(renamed, null, false), "UPDATE_COMPLETE");
        assertEquals(List.of(), existing(old));
        assertEquals(ALL, existing(renamed));
    }

    @Test
    void renamedGroupsUnderRetainOutliveTheUpdate() {
        String old = stack.name() + "-old";
        String renamed = stack.name() + "-new";
        stack.create(template(old, "Retain", false));

        stack.update(template(renamed, "Retain", false), "UPDATE_COMPLETE");

        assertEquals(ALL, existing(old));
        assertEquals(ALL, existing(renamed));
        rds().deleteDBSubnetGroup(request -> request.dbSubnetGroupName(old));
        rds().deleteDBParameterGroup(request -> request.dbParameterGroupName(old));
        rds().deleteDBClusterParameterGroup(request -> request.dbClusterParameterGroupName(old));
    }

    /** Which of the three kinds of group named {@code name} RDS lists. */
    private List<String> existing(String name) {
        List<String> kinds = new ArrayList<>();
        if (rds().describeDBSubnetGroups().dbSubnetGroups().stream()
                .map(DBSubnetGroup::dbSubnetGroupName).anyMatch(name::equals)) {
            kinds.add("subnet");
        }
        if (rds().describeDBParameterGroups().dbParameterGroups().stream()
                .map(DBParameterGroup::dbParameterGroupName).anyMatch(name::equals)) {
            kinds.add("parameter");
        }
        if (rds().describeDBClusterParameterGroups().dbClusterParameterGroups().stream()
                .map(DBClusterParameterGroup::dbClusterParameterGroupName).anyMatch(name::equals)) {
            kinds.add("cluster");
        }
        return kinds;
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    /**
     * The three groups under {@code name}, with {@code policy} as their {@code UpdateReplacePolicy} unless that is
     * null, and a resource that fails after all of them when {@code laterFails}.
     */
    private static String template(String name, String policy, boolean laterFails) {
        String replacePolicy = policy == null ? "" : ", \"UpdateReplacePolicy\": \"" + policy + "\"";
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.46.0.0/16"}},
                  "A": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.46.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "B": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.46.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Subnets": {"Type": "AWS::RDS::DBSubnetGroup"%1$s, "Properties": {
                    "DBSubnetGroupName": "%2$s", "DBSubnetGroupDescription": "s",
                    "SubnetIds": [{"Ref": "A"}, {"Ref": "B"}]}},
                  "InstanceGroup": {"Type": "AWS::RDS::DBParameterGroup"%1$s, "DependsOn": "Subnets",
                    "Properties": {"DBParameterGroupName": "%2$s", "Description": "g", "Family": "postgres16"}},
                  "ClusterGroup": {"Type": "AWS::RDS::DBClusterParameterGroup"%1$s, "DependsOn": "InstanceGroup",
                    "Properties": {"DBClusterParameterGroupName": "%2$s", "Description": "g",
                      "Family": "aurora-postgresql16", "Parameters": {}}}%3$s
                }}
                """.formatted(replacePolicy, name, laterFails ? CfnStackWaits.failingResourceAfter("ClusterGroup") : "");
    }
}
