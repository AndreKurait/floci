package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.GlobalCluster;
import software.amazon.awssdk.services.rds.model.GlobalClusterMember;
import software.amazon.awssdk.services.rds.model.GlobalClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RDS::GlobalCluster}: it follows the template, joins the stack's cluster and rolls back. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsGlobalClusterIntegrationTest {

    private static final String DISABLED = "open-source-rds-extended-support-disabled";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-global");

    @Test
    void theGlobalClusterFollowsTheTemplateAndSoDoesTheClusterThatJoinsIt() {
        String id = output(stack.create(joined("15.4", true, "dev", "")), "Global");
        GlobalCluster created = global(id);
        assertEquals("aurora-postgresql", created.engine());
        assertEquals("15.4", created.engineVersion());
        assertEquals(DISABLED, created.engineLifecycleSupport());
        assertTrue(created.deletionProtection());
        assertEquals(List.of(cluster().dbClusterArn()), members(created));
        assertEquals(Map.of("env", "dev"), tags(created));

        assertEquals(id, output(stack.update(joined("16.3", false, "prod", ""), "UPDATE_COMPLETE"), "Global"));
        GlobalCluster changed = global(id);
        assertEquals("16.3", changed.engineVersion());
        assertEquals("16.3", cluster().engineVersion());
        assertFalse(changed.deletionProtection());
        assertEquals(Map.of("env", "prod"), tags(changed));
    }

    @Test
    void aFailedUpdatePutsProtectionAndTagsBackAndLeavesTheUpgrade() {
        String id = output(stack.create(joined("15.4", true, "dev", "")), "Global");

        stack.update(joined("16.3", false, "prod", CfnStackWaits.failingResourceAfter("Global")),
                "UPDATE_ROLLBACK_COMPLETE");

        GlobalCluster restored = global(id);
        assertTrue(restored.deletionProtection());
        assertEquals("16.3", restored.engineVersion());
        assertEquals(Map.of("env", "dev"), tags(restored));
        stack.update(joined("16.3", false, "dev", ""), "UPDATE_COMPLETE");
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

    private String joined(String version, boolean protection, String env, String more) {
        return """
                {"Resources": {
                  "Global": {"Type": "AWS::RDS::GlobalCluster", "Properties": {"Engine": "aurora-postgresql",
                    "EngineVersion": "%s", "DeletionProtection": %s, "EngineLifecycleSupport": "%s",
                    "Tags": [{"Key": "env", "Value": "%s"}]}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"DBClusterIdentifier": "%s",
                    "Engine": "aurora-postgresql", "GlobalClusterIdentifier": {"Ref": "Global"},
                    "MasterUsername": "admin_user", "MasterUserPassword": "correct-horse-1"}}%s},
                 "Outputs": {"Global": {"Value": {"Ref": "Global"}}}}"""
                .formatted(version, protection, DISABLED, env, stack.name(), more);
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
        return rds().listTagsForResource(request -> request.resourceName(global.globalClusterArn())).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
