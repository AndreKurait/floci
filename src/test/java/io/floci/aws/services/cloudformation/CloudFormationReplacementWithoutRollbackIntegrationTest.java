package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update with {@code DisableRollback} replaces nothing and takes nothing away when it fails: "Immutable update types
 * aren't supported" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html). That
 * holds where the resource itself shows that it would have to be replaced. For the resources of nested stacks see
 * {@link CloudFormationNestedStackWithoutRollbackIntegrationTest}.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationReplacementWithoutRollbackIntegrationTest {

    private static final String REFUSED = "Replacement type updates not supported on stack with disable-rollback.";
    private static final String INSTANCE = """
            {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
              "DBInstanceClass": "db.t3.micro", "AllocatedStorage": "20", "MasterUsername": "admin1",
              "MasterUserPassword": "password1", "AvailabilityZone": "us-east-1%s"}}%s}}""";
    private static final String CLUSTER = """
            {"Resources": {"Database": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
              "MasterUsername": "admin1", "MasterUserPassword": "password1",
              "AvailabilityZones": ["us-east-1%s", "us-east-1c"]}}%s}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-kept-data");

    private RdsClient rds;

    @BeforeEach
    void makeTheClient() {
        rds = stack.client(RdsClient.builder());
    }

    @ParameterizedTest
    @ValueSource(strings = {INSTANCE, CLUSTER})
    void aDatabaseForAnotherZoneStays(String template) {
        stack.create(template.formatted("a", ""));
        String database = stack.resources(stack.name()).get("Database");
        List<String> before = databases();
        assertTrue(before.stream().anyMatch(each -> each.startsWith(database + " ")), before.toString());

        stack.updateWithoutRollback(template.formatted("b", CfnStackWaits.failingResourceAfter("Database")),
                "UPDATE_FAILED");

        assertEquals(REFUSED, stack.reasonOf(stack.name(), "Database"));
        assertEquals(before, databases());
        stack.rollBack();
        assertEquals(before, databases());
        assertEquals(database, stack.resources(stack.name()).get("Database"));

        // With a rollback the same update replaces it.
        stack.update(template.formatted("b", ""), "UPDATE_COMPLETE");
        assertNotEquals(before, databases());
    }

    @Test
    void aDatabaseThatIsGoneIsMadeAgain() {
        stack.create(INSTANCE.formatted("a", ""));
        String database = stack.resources(stack.name()).get("Database");
        rds.deleteDBInstance(request -> request.dbInstanceIdentifier(database).skipFinalSnapshot(true));
        assertEquals(List.of(), databases());

        stack.updateWithoutRollback(INSTANCE.formatted("a", "").replace("password1", "password2"), "UPDATE_COMPLETE");

        assertEquals(1, databases().size());
    }

    /** The databases of this test's stack by name, each with the ID that no other one ever gets. */
    private List<String> databases() {
        List<String> instances = rds.describeDBInstances().dbInstances().stream()
                .map(each -> each.dbInstanceIdentifier() + " " + each.dbiResourceId())
                .filter(each -> each.startsWith(stack.name())).toList();
        return instances.isEmpty() ? rds.describeDBClusters().dbClusters().stream()
                .map(each -> each.dbClusterIdentifier() + " " + each.dbClusterResourceId())
                .filter(each -> each.startsWith(stack.name())).toList() : instances;
    }
}
