package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.RdsTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBClusterEndpoint;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::RDS::DBClusterEndpoint}: made on its cluster, updated in place, and replaced under another name. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsDbClusterEndpointIntegrationTest {

    private static final String CREATED = """
            "CustomEndpointType": "READER", "StaticMembers": [{"Ref": "B"}],
            "Tags": [{"Key": "env", "Value": "dev"}]""";
    private static final String CHANGED = """
            "CustomEndpointType": "ANY", "ExcludedMembers": [{"Ref": "B"}],
            "Tags": [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-custom");

    @Test
    void theEndpointFollowsTheTemplateAndLeavesWithIt() {
        Stack created = stack.create(template("one", CREATED, ""));
        String arn = output(created, "Ref");
        DBClusterEndpoint made = custom();
        assertEquals(made.dbClusterEndpointArn(), arn);
        assertEquals(arn, output(created, "Arn"));
        assertEquals(made.endpoint(), output(created, "Host"));
        assertEquals(made.dbClusterEndpointResourceIdentifier(), output(created, "Id"));
        assertEquals("CUSTOM", output(created, "Type"));
        assertEquals("available", output(created, "Status"));
        assertEquals("READER", made.customEndpointType());
        assertEquals(List.of(stack.name() + "-b"), made.staticMembers());
        rds().addTagsToResource(request -> request.resourceName(arn)
                .tags(Tag.builder().key("owner").value("ops").build()));

        stack.update(template("one", CHANGED, CfnStackWaits.failingResourceAfter("Custom")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, custom());
        assertEquals(Map.of("env", "dev", "owner", "ops"), tags(arn));

        String tagged = CREATED.replace("dev", "test");
        failOverTo("b");
        stack.update(template("one", tagged, CfnStackWaits.failingResourceAfter("Custom")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("env", "dev", "owner", "ops"), tags(arn));
        failOverTo("a");
        assertEquals(made, custom());

        assertEquals(arn, output(stack.update(template("one", CHANGED, ""), "UPDATE_COMPLETE"), "Ref"));
        assertEquals("ANY", custom().customEndpointType());
        assertEquals(List.of(), custom().staticMembers());
        assertEquals(List.of(stack.name() + "-b"), custom().excludedMembers());
        assertEquals(Map.of("env", "prod", "owner", "ops"), tags(arn));

        String replacement = output(stack.update(template("two", CHANGED, ""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(arn, replacement);
        assertEquals(replacement, custom().dbClusterEndpointArn());
        assertEquals(Map.of("env", "prod"), tags(replacement));

        stack.update(template("two", CHANGED, "").replaceFirst("(?s),\\s*\"Custom\": .*", "}}"), "UPDATE_COMPLETE");
        assertEquals(List.of(), customs());
    }

    /** A failover to the endpoint's member makes that instance the writer, which a READER endpoint does not name. */
    private void failOverTo(String instance) {
        rds().failoverDBCluster(request -> request.dbClusterIdentifier(stack.name())
                .targetDBInstanceIdentifier(stack.name() + "-" + instance));
    }

    private String template(String suffix, String properties, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%1$s",
                    "Engine": "aurora-postgresql", "EngineVersion": "16.3", "MasterUsername": "admin",
                    "MasterUserPassword": "password123"}},
                  "A": {"Type": "AWS::RDS::DBInstance", "Properties": {"DBInstanceIdentifier": "%1$s-a",
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "Engine": "aurora-postgresql",
                    "DBInstanceClass": "db.r6g.large"}},
                  "B": {"Type": "AWS::RDS::DBInstance", "DependsOn": "A", "Properties": {
                    "DBInstanceIdentifier": "%1$s-b", "DBClusterIdentifier": {"Ref": "Cluster"},
                    "Engine": "aurora-postgresql", "DBInstanceClass": "db.r6g.large"}},
                  "Custom": {"Type": "AWS::RDS::DBClusterEndpoint", "Properties": {
                    "DBClusterIdentifier": {"Ref": "Cluster"}, "DBClusterEndpointIdentifier": "%1$s-%2$s",
                    %3$s}}%4$s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Custom"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Custom", "DBClusterEndpointArn"]}},
                   "Host": {"Value": {"Fn::GetAtt": ["Custom", "Endpoint"]}},
                   "Id": {"Value": {"Fn::GetAtt": ["Custom", "DBClusterEndpointResourceIdentifier"]}},
                   "Status": {"Value": {"Fn::GetAtt": ["Custom", "Status"]}},
                   "Type": {"Value": {"Fn::GetAtt": ["Custom", "EndpointType"]}}}}"""
                .formatted(stack.name(), suffix, properties, more);
    }

    private DBClusterEndpoint custom() {
        return customs().getFirst();
    }

    private List<DBClusterEndpoint> customs() {
        return rds().describeDBClusterEndpoints(request -> request.dbClusterIdentifier(stack.name()))
                .dbClusterEndpoints().stream().filter(endpoint -> "CUSTOM".equals(endpoint.endpointType())).toList();
    }

    private Map<String, String> tags(String arn) {
        return RdsTags.declared(rds(), arn);
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
