package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.RdsTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.GlobalCluster;
import software.amazon.awssdk.services.rds.model.GlobalClusterMember;
import software.amazon.awssdk.services.rds.model.GlobalClusterNotFoundException;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RDS::GlobalCluster}: it follows the template, takes the stack's cluster in and rolls back. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsGlobalClusterIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-global");

    @Test
    void theGlobalClusterFollowsTheTemplateAndAnotherEngineReplacesIt() {
        String id = output(stack.create(empty("aurora-postgresql", "15.4", true, "dev", "")), "Global");
        GlobalCluster created = global(id);
        assertEquals("aurora-postgresql", created.engine());
        assertEquals("15.4", created.engineVersion());
        assertTrue(created.deletionProtection());
        assertEquals(List.of(), members(created));
        assertEquals(Map.of("env", "dev"), tags(created));

        String changed = empty("aurora-postgresql", "16.3", false, "prod", "");
        assertEquals(id, output(stack.update(changed, "UPDATE_COMPLETE"), "Global"));
        GlobalCluster updated = global(id);
        assertEquals("16.3", updated.engineVersion());
        assertFalse(updated.deletionProtection());
        assertEquals(Map.of("env", "prod"), tags(updated));

        String mysql = empty("aurora-mysql", "8.0.mysql_aurora.3.08.0", false, "prod", "");
        String replacement = output(stack.update(mysql, "UPDATE_COMPLETE"), "Global");
        assertEquals("aurora-mysql", global(replacement).engine());
        assertThrows(GlobalClusterNotFoundException.class, () -> global(id));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(GlobalClusterNotFoundException.class, () -> global(replacement));
    }

    @Test
    void aFailedUpdatePutsProtectionAndTagsBackAndLeavesTheUpgrade() {
        String id = output(stack.create(empty("aurora-postgresql", "15.4", true, "dev", "")), "Global");

        stack.update(empty("aurora-postgresql", "16.3", false, "prod", CfnStackWaits.failingResourceAfter("Global")),
                "UPDATE_ROLLBACK_COMPLETE");

        GlobalCluster restored = global(id);
        assertTrue(restored.deletionProtection());
        assertEquals("16.3", restored.engineVersion());
        assertEquals(Map.of("env", "dev"), tags(restored));
        // Without the protection, so that the stack can be deleted.
        stack.update(empty("aurora-postgresql", "16.3", false, "dev", ""), "UPDATE_COMPLETE");
    }

    @Test
    void aGlobalClusterMadeFromAClusterLeavesItBehindWhenTheTemplateDropsIt() {
        String id = output(stack.create(fromSource("""
                , "Global": {"Type": "AWS::RDS::GlobalCluster",
                    "Properties": {"SourceDBClusterIdentifier": {"Ref": "Cluster"}}}""",
                ", \"Global\": {\"Value\": {\"Ref\": \"Global\"}}")), "Global");
        assertEquals(List.of(cluster().dbClusterArn()), members(global(id)));
        assertEquals("16.3", global(id).engineVersion());

        stack.update(fromSource("", ""), "UPDATE_COMPLETE");

        assertThrows(GlobalClusterNotFoundException.class, () -> global(id));
        assertNull(cluster().globalClusterIdentifier());
    }

    private static String empty(String engine, String version, boolean protection, String env, String more) {
        return """
                {"Resources": {
                  "Global": {"Type": "AWS::RDS::GlobalCluster", "Properties": {"Engine": "%s",
                    "EngineVersion": "%s", "DeletionProtection": %s,
                    "Tags": [{"Key": "env", "Value": "%s"}]}}%s},
                 "Outputs": {"Global": {"Value": {"Ref": "Global"}}}}"""
                .formatted(engine, version, protection, env, more);
    }

    private String fromSource(String global, String output) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                    "Engine": "aurora-postgresql", "EngineVersion": "16.3",
                    "MasterUsername": "admin_user", "MasterUserPassword": "correct-horse-1"}}%s},
                 "Outputs": {"Cluster": {"Value": {"Ref": "Cluster"}}%s}}""".formatted(stack.name(), global, output);
    }

    private GlobalCluster global(String id) {
        return rds().describeGlobalClusters(request -> request.globalClusterIdentifier(id)).globalClusters().getFirst();
    }

    private DBCluster cluster() {
        return rds().describeDBClusters(request -> request.dbClusterIdentifier(stack.name())).dbClusters().getFirst();
    }

    private static List<String> members(GlobalCluster global) {
        return global.globalClusterMembers().stream().map(GlobalClusterMember::dbClusterArn).toList();
    }

    private Map<String, String> tags(GlobalCluster global) {
        return RdsTags.declared(rds(), global.globalClusterArn());
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
