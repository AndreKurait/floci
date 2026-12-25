package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.OlderBuildRecords;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroup;
import software.amazon.awssdk.services.elasticache.model.User;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBParameterGroup;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A template naming databases and caches with capitals: Ref gives the stored name, and no update replaces one. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationLowerCaseNamesIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lower-case");

    private final String prefix = "Cfn-" + UUID.randomUUID().toString().substring(0, 8);

    @InjectMock
    ElastiCacheContainerManager containers;

    @Inject
    CloudFormationService cloudFormation;

    @BeforeEach
    void startContainers() {
        containers = StubbedMocks.install(ElastiCacheContainerManager.class,
                mock -> when(mock.tryStart(anyString(), anyString(), any())).thenAnswer(invocation ->
                        new ElastiCacheContainerHandle("container-" + invocation.getArgument(0),
                                invocation.getArgument(0), "localhost", 6379)));
    }

    @Test
    void refGivesTheNameInLowerCaseAndAnUpdateKeepsTheResource() {
        Map<String, String> created = outputs(stack.create(template(1)));
        assertEquals(names(prefix.toLowerCase(Locale.ROOT)), created);
        List<String> ids = resourceIds();

        assertEquals(created, outputs(stack.update(template(2), "UPDATE_COMPLETE")));

        assertEquals(ids, resourceIds());
        assertEquals(List.of(2, 2), retention(prefix.toLowerCase(Locale.ROOT)));
        assertEquals(stored(prefix.toLowerCase(Locale.ROOT)), stored());
    }

    @Test
    void aStackOfAnOlderBuildGoesOnWithTheResourcesItMade() {
        stack.create(template(1));
        asOfAnOlderBuild();
        assertEquals(stored(prefix), stored());
        List<String> ids = resourceIds();

        assertEquals(names(prefix), outputs(stack.update(template(2), "UPDATE_COMPLETE")));

        assertEquals(ids, resourceIds());
        assertEquals(List.of(2, 2), retention(prefix));
        assertEquals(stored(prefix), stored());
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), stored());
    }

    /** Puts resources under the names as the template writes them in place of the ones the stack made. */
    private void asOfAnOlderBuild() {
        String lowerCase = prefix.toLowerCase(Locale.ROOT);
        rds().deleteDBInstance(request -> request.dbInstanceIdentifier(lowerCase + "-db").skipFinalSnapshot(true));
        rds().deleteDBCluster(request -> request.dbClusterIdentifier(lowerCase + "-cluster").skipFinalSnapshot(true));
        rds().deleteDBParameterGroup(request -> request.dbParameterGroupName(lowerCase + "-parameters"));
        elastiCache().deleteReplicationGroup(request -> request.replicationGroupId(lowerCase + "-cache"));
        elastiCache().deleteUser(request -> request.userId(lowerCase + "-user"));
        create("rds", "CreateDBParameterGroup", "DBParameterGroupName", prefix + "-Parameters",
                "DBParameterGroupFamily", "postgres16", "Description", "named");
        create("rds", "CreateDBInstance", "DBInstanceIdentifier", prefix + "-Db", "Engine", "postgres",
                "DBInstanceClass", "db.t3.micro", "AllocatedStorage", "20", "MasterUsername", "dbadmin",
                "MasterUserPassword", "Password12345", "DBParameterGroupName", prefix + "-Parameters",
                "BackupRetentionPeriod", "1");
        create("rds", "CreateDBCluster", "DBClusterIdentifier", prefix + "-Cluster", "Engine", "aurora-postgresql",
                "MasterUsername", "dbadmin", "MasterUserPassword", "Password12345", "BackupRetentionPeriod", "1");
        create("elasticache", "CreateReplicationGroup", "ReplicationGroupId", prefix + "-Cache",
                "ReplicationGroupDescription", "named 1", "Engine", "redis", "CacheNodeType", "cache.t3.micro");
        create("elasticache", "CreateUser", "UserId", prefix + "-User", "UserName", "named", "Engine", "redis",
                "AccessString", "on ~* +@all", "NoPasswordRequired", "true");
        for (StackResource resource : cloudFormation.describeStackResources(stack.name(), REGION)) {
            resource.setPhysicalId(names(prefix).get(resource.getLogicalId()));
        }
    }

    private static void create(String service, String action, String... parameters) {
        OlderBuildRecords.create(service, ACCOUNT, REGION, action, parameters);
    }

    private String template(int retention) {
        return """
                {"Resources":{
                  "Parameters":{"Type":"AWS::RDS::DBParameterGroup","Properties":{
                    "DBParameterGroupName":"%1$s-Parameters","Family":"postgres16","Description":"named",
                    "Parameters":{"log_min_duration_statement":"%2$d"}}},
                  "Db":{"Type":"AWS::RDS::DBInstance","DependsOn":"Parameters","Properties":{
                    "DBInstanceIdentifier":"%1$s-Db","Engine":"postgres","DBInstanceClass":"db.t3.micro",
                    "AllocatedStorage":"20","MasterUsername":"dbadmin","MasterUserPassword":"Password12345",
                    "DBParameterGroupName":"%1$s-Parameters","BackupRetentionPeriod":%2$d}},
                  "Cluster":{"Type":"AWS::RDS::DBCluster","Properties":{
                    "DBClusterIdentifier":"%1$s-Cluster","Engine":"aurora-postgresql","MasterUsername":"dbadmin",
                    "MasterUserPassword":"Password12345","BackupRetentionPeriod":%2$d}},
                  "Cache":{"Type":"AWS::ElastiCache::ReplicationGroup","Properties":{
                    "ReplicationGroupId":"%1$s-Cache","ReplicationGroupDescription":"named %2$d","Engine":"redis",
                    "CacheNodeType":"cache.t3.micro"}},
                  "User":{"Type":"AWS::ElastiCache::User","Properties":{
                    "UserId":"%1$s-User","UserName":"named","Engine":"redis","AccessString":"on ~* +@all",
                    "NoPasswordRequired":true}}},
                 "Outputs":{"Parameters":{"Value":{"Ref":"Parameters"}},"Db":{"Value":{"Ref":"Db"}},
                  "Cluster":{"Value":{"Ref":"Cluster"}},"Cache":{"Value":{"Ref":"Cache"}},
                  "User":{"Value":{"Ref":"User"}}}}
                """.formatted(prefix, retention);
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static Map<String, String> names(String prefix) {
        boolean lowerCase = prefix.equals(prefix.toLowerCase(Locale.ROOT));
        return Stream.of("Parameters", "Db", "Cluster", "Cache", "User").collect(Collectors.toMap(logicalId -> logicalId,
                logicalId -> prefix + "-" + (lowerCase ? logicalId.toLowerCase(Locale.ROOT) : logicalId)));
    }

    private static List<String> stored(String prefix) {
        return names(prefix).values().stream().sorted().toList();
    }

    /** The names, in whatever letters, of the resources held under the ones the template gives. */
    private List<String> stored() {
        return Stream.of(rds().describeDBInstances().dbInstances().stream().map(DBInstance::dbInstanceIdentifier),
                        rds().describeDBClusters().dbClusters().stream().map(DBCluster::dbClusterIdentifier),
                        rds().describeDBParameterGroups().dbParameterGroups().stream()
                                .map(DBParameterGroup::dbParameterGroupName),
                        elastiCache().describeReplicationGroups().replicationGroups().stream()
                                .map(ReplicationGroup::replicationGroupId),
                        elastiCache().describeUsers(request -> { }).users().stream().map(User::userId))
                .flatMap(names -> names)
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT)))
                .sorted().toList();
    }

    /** The IDs RDS gave the instance and the cluster, which a replacement would not keep. */
    private List<String> resourceIds() {
        return Stream.concat(rds().describeDBInstances().dbInstances().stream()
                        .filter(instance -> instance.dbInstanceIdentifier().equalsIgnoreCase(prefix + "-Db"))
                        .map(DBInstance::dbiResourceId),
                rds().describeDBClusters().dbClusters().stream()
                        .filter(cluster -> cluster.dbClusterIdentifier().equalsIgnoreCase(prefix + "-Cluster"))
                        .map(DBCluster::dbClusterResourceId)).toList();
    }

    private List<Integer> retention(String prefix) {
        Map<String, String> names = names(prefix);
        return List.of(rds().describeDBInstances(request -> request.dbInstanceIdentifier(names.get("Db")))
                        .dbInstances().getFirst().backupRetentionPeriod(),
                rds().describeDBClusters(request -> request.dbClusterIdentifier(names.get("Cluster")))
                        .dbClusters().getFirst().backupRetentionPeriod());
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }

    private ElastiCacheClient elastiCache() {
        return stack.client(ElastiCacheClient.builder());
    }
}
