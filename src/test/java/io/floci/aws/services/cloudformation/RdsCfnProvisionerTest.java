package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEngineSettings;
import io.floci.aws.services.rds.model.DbClusterMonitoringSettings;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceEngineState;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.mockito.stubbing.Answer;
import org.mockito.verification.VerificationMode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies CloudFormation provisions RDS resources by delegating to {@link RdsService} (mocked, so
 * no containers start) and maps CFN properties to the right create-method arguments, with
 * Ref/GetAtt set from the returned resource.
 */
class RdsCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private RdsService rdsService;
    private SecretsManagerService secretsManagerService;
    private SsmService ssmService;
    private CfnOperationCaller operationCaller;
    private CfnResourceDispatcher provisioner;
    private Function<String, String> importResolver;
    private Map<String, Boolean> conditions;
    private Map<String, String> parameters;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        when(rdsService.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        secretsManagerService = mock(SecretsManagerService.class);
        ssmService = mock(SsmService.class);
        operationCaller = mock(CfnOperationCaller.class);
        importResolver = name -> null;
        conditions = Map.of();
        parameters = Map.of();
        provisioner = CfnProvisionerFixture.builder()
                .ssm(ssmService)
                .secretsManager(secretsManagerService)
                .objectMapper(mapper)
                .rds(rdsService, operationCaller)
                .build();
    }

    private CloudFormationTemplateEngine engine() {
        return engine(parameters);
    }

    private CloudFormationTemplateEngine engine(Map<String, String> parameterValues) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                "stack/id", parameterValues, Map.of(), Map.of(), conditions, Map.of(), mapper,
                importResolver);
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private StackResource provision(String logicalId, String type, String json) {
        return provision(logicalId, type, json, "us-east-1");
    }

    private StackResource provision(String logicalId, String type, String json, String region) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                region, "000000000000", "my-stack");
    }

    private StackResource provisionExisting(String logicalId, String type, String json,
                                            String region, String physicalId,
                                            Map<String, String> attributes) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                region, "000000000000", "my-stack", physicalId, attributes);
    }

    /**
     * An update by {@code dispatcher} of the resource {@code physicalId} under {@code updateReplacePolicy}, whose
     * previous template is {@code json} with the old names: the update changes only the name.
     */
    private StackResource provisionReplacing(CfnResourceDispatcher dispatcher, String logicalId, String type,
                                             String json, String region, String physicalId,
                                             Map<String, String> attributes, String updateReplacePolicy) {
        JsonNode previous = props(json.replace("newdb", "olddb").replace("new-group", "old-group")
                .replace("newcluster", "oldcluster"));
        return dispatcher.provision(logicalId, type, props(json), engine(), region, "000000000000", "my-stack",
                physicalId, attributes, event -> { }, previous, null, null, null, null, null, updateReplacePolicy);
    }

    /** A dispatcher that checks access, for a caller whose policy allows {@code actions} alone. */
    private CfnResourceDispatcher dispatcherAllowing(String... actions) {
        return dispatcherAllowing(Set.of(actions));
    }

    /** As above, where {@code actions} may change between two checks. */
    private CfnResourceDispatcher dispatcherAllowing(Set<String> actions) {
        return dispatcherAllowing(actions, "*");
    }

    private CfnResourceDispatcher dispatcherAllowing(Set<String> actions, String resource) {
        return CfnProvisionerFixture.builder()
                .ssm(ssmService)
                .secretsManager(secretsManagerService)
                .objectMapper(mapper)
                .rds(rdsService, operationCaller)
                .access(CfnResourceAccesses.enforcing(() -> """
                        {"Statement": {"Effect": "Allow", "Resource": "%s", "Action": [%s]}}""".formatted(resource,
                        actions.stream().map(action -> "\"" + action + "\"").collect(Collectors.joining(",")))))
                .build();
    }

    private static void assertRefusedFor(StackResource resource, String action) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("AccessDenied", resource.getErrorCode());
        assertTrue(resource.getStatusReason().contains(action), resource.getStatusReason());
    }

    /**
     * Simulates an UpdateStack re-invocation: {@code provision()} is called again for the same
     * resource with the physical id it was already assigned, exactly as CloudFormationService does
     * on every update regardless of whether the resource's properties actually changed.
     */
    private StackResource provisionUpdate(String logicalId, String type, String json, String existingPhysicalId) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                "us-east-1", "000000000000", "my-stack", existingPhysicalId, Map.of());
    }

    /** Any {@code createDbInstance} call returns {@code instance}. */
    private void stubCreateDbInstance(DbInstance instance) {
        stubCreateDbInstance(invocation -> instance);
    }

    private void stubCreateDbInstance(Answer<DbInstance> answer) {
        when(rdsService.createDbInstance(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), nullable(String.class), anyBoolean(), any(DbInstanceSettings.class), any(), any(), any(),
                isNull())).thenAnswer(answer);
    }

    private void verifyCreateDbInstance(VerificationMode mode) {
        verify(rdsService, mode).createDbInstance(any(), any(), any(), any(), any(), any(), any(), anyInt(),
                anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(),
                nullable(String.class), nullable(String.class), anyBoolean(), any(DbInstanceSettings.class), any(),
                any(), any(), isNull());
    }

    /** Any {@code createDbInstance} call returns an instance named {@code id}, which this returns. */
    private DbInstance stubCreatedInstance(String id) {
        DbInstance created = dbInstance(id);
        stubCreateDbInstance(created);
        return created;
    }

    /** RdsService has an instance named {@code id} on file and hands it back from an in-place modify. */
    private DbInstance stubInstanceOnFile(String id) {
        DbInstance onFile = dbInstance(id);
        when(rdsService.getDbInstance(id, "us-east-1")).thenReturn(onFile);
        when(rdsService.modifyDbInstance(eq(id), any(), any(), any(), any(), any(), any(), any(), any(DbInstanceSettings.class), any(), any(), any(), any())).thenReturn(onFile);
        return onFile;
    }

    /** A DB instance named {@code id}; stubbed with doReturn so it can be built inside an Answer. */
    private static DbInstance dbInstance(String id) {
        DbInstance instance = mock(DbInstance.class);
        doReturn(id).when(instance).getDbInstanceIdentifier();
        doReturn(DbInstanceEngineState.NONE).when(instance).getEngineState();
        return instance;
    }

    @Test
    void provisionsDbInstanceWithMappedArgsAndEndpointAttributes() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(instance.getEndpoint()).thenReturn(new DbEndpoint("mydb.local", 5432));
        when(instance.getDbInstanceArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db:mydb");
        when(instance.getDbiResourceId()).thenReturn("db-ABCDEFGHIJKLMNOP");

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","EngineVersion":"16",
                 "MasterUsername":"admin","MasterUserPassword":"secret","DBName":"appdb",
                 "AllocatedStorage":50,"DBInstanceClass":"db.t3.small"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("mydb", r.getPhysicalId());
        assertEquals("mydb.local", r.getAttributes().get("Endpoint.Address"));
        assertEquals("5432", r.getAttributes().get("Endpoint.Port"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:db:mydb", r.getAttributes().get("DBInstanceArn"));
        // The schema declares DbiResourceId readOnly and RdsService already assigns one, so it is
        // a real GetAtt key rather than a recorded gap.
        assertEquals("db-ABCDEFGHIJKLMNOP", r.getAttributes().get("DbiResourceId"));
        // CFN properties mapped to the create-method arguments; absent optionals are null.
        verify(rdsService).createDbInstance("mydb", "postgres", "16", "admin", "secret", "appdb", "db.t3.small", 50, false, null, null, null, null, false, false, null, Map.of(), List.of(), null, "us-east-1", true, DbInstanceSettings.defaults(), null, null, null,
                null);
    }

    /** Recorded by AWS: Fn::GetAtt MasterUserSecret.SecretArn is the ARN DescribeDBInstances gives. */
    @Test
    void theSecretOfAManagedPasswordIsAnAttribute() {
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!db-1-AbCdEf";
        DbInstance instance = stubCreatedInstance("mydb");
        when(instance.getMasterUserSecretArn()).thenReturn(secret);
        String template = """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "ManageMasterUserPassword":true}
                """;
        assertEquals(secret, provision("Db", "AWS::RDS::DBInstance", template).getAttributes()
                .get("MasterUserSecret.SecretArn"));

        when(instance.getMasterUserSecretArn()).thenReturn(null);
        assertFalse(provision("Db", "AWS::RDS::DBInstance", template.replace("\"ManageMasterUserPassword\":true",
                "\"MasterUserPassword\":\"secret\"")).getAttributes().containsKey("MasterUserSecret.SecretArn"));
    }

    @Test
    void aDbInstanceTakesItsCaCertificateAndExposesItsDetails() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(rdsService.instanceCertificate(instance)).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-ecc384-g1", Instant.parse("2121-05-25T23:41:55Z")));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","CACertificateIdentifier":"rds-ca-ecc384-g1"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("rds-ca-ecc384-g1", r.getAttributes().get("CertificateDetails.CAIdentifier"));
        assertEquals("2121-05-25T23:41:55Z", r.getAttributes().get("CertificateDetails.ValidTill"));
        verify(rdsService).createDbInstance("mydb", "postgres", null, "admin", "secret", null, "db.t3.micro", 20, false, null, null, null, null, false, false, null, Map.of(), List.of(), null, "us-east-1", true, DbInstanceSettings.defaults().withCaCertificateIdentifier("rds-ca-ecc384-g1"), null, null, null,
                null);
    }

    @Test
    void deletesANewDbInstanceWhoseAssociatedRolesAreRefused() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:aws:iam::000000000000:role/a", "s3Import"))
                .thenReturn(instance);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:aws:iam::000000000000:role/b", "s3Import"))
                .thenThrow(new AwsException("InvalidParameterValue", "s3Import is not supported here", 400));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","AssociatedRoles":[
                   {"RoleArn":"arn:aws:iam::000000000000:role/a","FeatureName":"s3Import"},
                   {"RoleArn":"arn:aws:iam::000000000000:role/b","FeatureName":"s3Import"}]}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("s3Import is not supported here"), r.getStatusReason());
        verify(rdsService).deleteDbInstance("mydb", "us-east-1");
    }

    @Test
    void provisionsDbInstanceInStackRegion() {
        stubCreatedInstance("mydb");

        provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "us-west-2");

        verify(rdsService).createDbInstance("mydb", "postgres", null, "admin", "secret", null, "db.t3.micro", 20, false, null, null, null, null, false, false, null, Map.of(), List.of(), null, "us-west-2", true, DbInstanceSettings.defaults(), null, null, null,
                null);
    }

    @Test
    void provisionsDbClusterWithReaderEndpoint() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(cluster.getReaderEndpoint()).thenReturn(new DbEndpoint("mycluster-ro.local", 5432));
        when(cluster.getDbClusterArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:cluster:mycluster");
        when(cluster.getDbClusterResourceId()).thenReturn("cluster-ABCDEFGHIJKLMNOP");
        when(cluster.getMasterUserSecretArn()).thenReturn("arn:aws:secretsmanager:us-east-1:000000000000:secret:s-1");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"admin","MasterUserPassword":"secret","DatabaseName":"appdb"}
                """);
        assertEquals("arn:aws:secretsmanager:us-east-1:000000000000:secret:s-1",
                r.getAttributes().get("MasterUserSecret.SecretArn"));

        assertEquals("mycluster", r.getPhysicalId());
        assertEquals("mycluster.local", r.getAttributes().get("Endpoint.Address"));
        assertEquals("mycluster-ro.local", r.getAttributes().get("ReadEndpoint.Address"));
        assertEquals("5432", r.getAttributes().get("Endpoint.Port"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:cluster:mycluster",
                r.getAttributes().get("DBClusterArn"));
        // Same as DbiResourceId on the instance: declared readOnly and already assigned by the
        // service, so it belongs in the attributes rather than in the gaps file.
        assertEquals("cluster-ABCDEFGHIJKLMNOP", r.getAttributes().get("DBClusterResourceId"));
        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", "16.3",
                "admin", "secret", "appdb", false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false, Map.of(), null, null);
    }

    @Test
    void dbClusterPassesTemplateGroupsProtectionAndWindowsToTheRequestSettings() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "VpcSecurityGroupIds":["sg-a","sg-b"],"DeletionProtection":true,
                 "PreferredBackupWindow":"03:00-04:00","PreferredMaintenanceWindow":"Mon:05:00-Mon:06:00"}
                """);
        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", List.of("sg-a", "sg-b"),
                "03:00-04:00", "Mon:05:00-Mon:06:00");
    }

    @Test
    void dbClusterWithoutTemplateGroupsLeavesGroupsToTheServiceDefault() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """);
        verify(rdsService).setDbClusterRequestSettings(eq("mycluster"), eq("us-east-1"), isNull(),
                nullable(String.class), nullable(String.class));
    }

    @Test
    void dbClusterAppliesBackupRetentionLogExportsAndInsightsSettingsAtCreate() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","BackupRetentionPeriod":7,
                 "CopyTagsToSnapshot":true,"EnableCloudwatchLogsExports":["postgresql"],
                 "PerformanceInsightsEnabled":true,"PerformanceInsightsRetentionPeriod":31,
                 "DatabaseInsightsMode":"standard"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", true,
                List.of("postgresql"), null);
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster",
                new DbClusterMonitoringSettings(null, null, true, 31, "standard", null), true);
    }

    @Test
    void dbClusterThatDeclaresNoneOfTheBackupLogExportOrInsightsSettingsStoresNoneOfThem() {
        createDbClusterEchoesRequestedId();

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """);

        verify(rdsService, never()).setBackupRetentionPeriod(any(), any(), anyInt());
        verify(rdsService, never()).setClusterSnapshotAndLogSettings(any(), any(), any(), any(), any());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void dbClusterWithAnEmptyLogExportListClearsTheExportsAndLeavesTheTagCopyAlone() {
        createDbClusterEchoesRequestedId();

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EnableCloudwatchLogsExports":[]}
                """);

        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", null, List.of(), null);
    }

    @Test
    void dbClusterPassesThePortOfTheTemplateToTheCreate() {
        createDbClusterEchoesRequestedId();

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","Port":5433}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null, null, null, null, false,
                null, null, null, false, "us-east-1", null, null, null, false, null, null, false, 5433, false,
                Map.of(), null, null);
    }

    @Test
    void dbClusterWithAGlobalClusterIsCreatedAsAMemberOfIt() {
        createDbClusterInGlobalClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","GlobalClusterIdentifier":"global-1"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService).createDbClusterInGlobalCluster("global-1", "mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1", null, null, null, false, null, null,
                false, null, false, Map.of(), null, null);
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"BackupRetentionPeriod\":36",
            "\"BackupRetentionPeriod\":0",
            "\"PerformanceInsightsEnabled\":true,\"PerformanceInsightsRetentionPeriod\":8",
            "\"DatabaseInsightsMode\":\"turbo\"",
            "\"DatabaseInsightsMode\":\"advanced\"",
    })
    void dbClusterWithASettingTheApiRefusesIsRefusedBeforeItIsCreated(String setting) {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster",
                "{" + CLUSTER_BASE + "," + setting + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
        verify(rdsService, never()).setBackupRetentionPeriod(any(), any(), anyInt());
    }

    @Test
    void dbClusterEnableHttpEndpointIsAppliedOnCreateAndUpdate() {
        createDbClusterEchoesRequestedId();
        DbCluster enabled = mock(DbCluster.class);
        when(enabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(enabled.isHttpEndpointEnabled()).thenReturn(true);
        when(rdsService.setHttpEndpoint("us-east-1", "dataapi", true)).thenReturn(enabled);

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql","EnableHttpEndpoint":true}
                """);
        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService).setHttpEndpoint("us-east-1", "dataapi", true);

        // An update that leaves the property out turns the endpoint off again.
        when(rdsService.getDbCluster("dataapi", "us-east-1")).thenReturn(enabled);
        when(rdsService.modifyDbCluster(eq("dataapi"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(enabled);
        DbCluster disabled = mock(DbCluster.class);
        when(disabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(rdsService.setHttpEndpoint("us-east-1", "dataapi", false)).thenReturn(disabled);
        provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql"}
                """, "us-east-1", "dataapi", Map.of("DBClusterIdentifier", "dataapi"));
        verify(rdsService).setHttpEndpoint("us-east-1", "dataapi", false);
    }

    @Test
    void aMalformedEnableHttpEndpointFailsInsteadOfTurningTheEndpointOff() {
        DbCluster enabled = mock(DbCluster.class);
        when(enabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(enabled.isHttpEndpointEnabled()).thenReturn(true);
        when(rdsService.getDbCluster("dataapi", "us-east-1")).thenReturn(enabled);
        when(rdsService.modifyDbCluster(eq("dataapi"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(enabled);

        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql","EnableHttpEndpoint":"yes"}
                """, "us-east-1", "dataapi", Map.of("DBClusterIdentifier", "dataapi"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("EnableHttpEndpoint must be true or false"), r.getStatusReason());
        verify(rdsService, never()).setHttpEndpoint(any(), any(), anyBoolean());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void anUpdateWindowOverlappingTheStoredOneFailsBeforeTheClusterIsModified() {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getDbClusterIdentifier()).thenReturn("mycluster");
        when(existing.getPreferredMaintenanceWindow()).thenReturn("mon:05:00-mon:06:00");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(existing);

        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","MasterUserPassword":"changed",
                 "PreferredBackupWindow":"05:00-06:00"}
                """, "us-east-1", "mycluster", Map.of("DBClusterIdentifier", "mycluster"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("must not overlap"), r.getStatusReason());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setDbClusterRequestSettings(any(), any(), any(), any(), any());
    }

    @Test
    void dbClusterEnableHttpEndpointOnANonAuroraEngineFailsBeforeCreating() {
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"postgres","EnableHttpEndpoint":true}
                """);
        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("Aurora"), r.getStatusReason());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
    }

    @Test
    void provisionsDbClusterInStackRegion() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """, "us-west-2");

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-west-2",
                null, null, null, false, null, null, false, null, false, Map.of(), null, null);
    }

    @Test
    void provisionsDbClusterInTheSubnetGroupTheTemplateNames() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "DBSubnetGroupName":"app-subnets"}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, "app-subnets", null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false, Map.of(), null, null);
    }

    @Test
    void dbClusterAvailabilityZonesReachTheService() {
        List<String> zones = List.of("us-east-1b", "us-east-1a");
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.requireClusterAvailabilityZones("us-east-1", "app-subnets", null, zones)).thenReturn(zones);
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);
        when(rdsService.setClusterAvailabilityZones("us-east-1", "mycluster", zones)).thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "DBSubnetGroupName":"app-subnets","AvailabilityZones":["us-east-1b","us-east-1a"]}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, "app-subnets", "us-east-1b", false, "us-east-1",
                null, null, null, false, null, null, false, null, false, Map.of(), null, null);
        verify(rdsService).setClusterAvailabilityZones("us-east-1", "mycluster", zones);
    }

    @Test
    void dbClusterWithoutAvailabilityZonesKeepsTheServiceDefault() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """);

        verify(rdsService, never()).setClusterAvailabilityZones(any(), any(), any());
    }

    @Test
    void provisionsDbClusterWithServerlessV2Scaling() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{
                   "MinCapacity":0,"MaxCapacity":16,"SecondsUntilAutoPause":600}}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                0.0, 16.0, 600, false, null, null, false, null, false, Map.of(), null, null);
    }

    @Test
    void provisionsDbClusterWithEngineModeAndStorageEncrypted() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"serverless","StorageEncrypted":true}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, "serverless", true, null, false, Map.of(), null, null);
    }

    @Test
    void rejectsNonNumericServerlessV2Capacity() {
        // A non-numeric capacity is invalid input, not an absent value: the stack fails rather than
        // silently dropping the scaling configuration.
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{"MinCapacity":"abc","MaxCapacity":16}}
                """);
        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("MinCapacity"), r.getStatusReason());
    }

    @Test
    void rejectsNonIntegerServerlessV2AutoPauseInterval() {
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{
                   "MinCapacity":0,"MaxCapacity":16,"SecondsUntilAutoPause":"300.5"}}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("SecondsUntilAutoPause"), r.getStatusReason());
    }

    @Test
    void resolvesSecretsManagerDynamicReferencesInDbClusterCredentials() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(
                "{\"username\":\"resolved-user\",\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"{{resolve:secretsmanager:my-secret:SecretString:username}}",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}",
                 "DatabaseName":"appdb"}
                """, "us-west-2");

        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), eq("16.3"),
                eq("resolved-user"), eq("resolved-secret"), eq("appdb"), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(secretsManagerService, times(2))
                .getSecretValue("my-secret", null, null, "us-west-2");
    }

    @Test
    void resolvesSecretsManagerDynamicReferencesInDbInstanceCredentials() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(
                "{\"username\":\"resolved-user\",\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        stubCreatedInstance("mydb");

        provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres",
                 "MasterUsername":"{{resolve:secretsmanager:my-secret:SecretString:username}}",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}"}
                """, "us-west-2");

        verify(rdsService).createDbInstance(eq("mydb"), eq("postgres"), any(), eq("resolved-user"), eq("resolved-secret"), any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), eq("us-west-2"), anyBoolean(), any(DbInstanceSettings.class), any(), any(), any(),
                isNull());
        verify(secretsManagerService, times(2))
                .getSecretValue("my-secret", null, null, "us-west-2");
    }

    @Test
    void resolvesSecretsManagerWholeSecretShorthand() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret::::}}"}
                """);

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(secretsManagerService)
                .getSecretValue("my-secret", null, null, "us-east-1");
    }

    @Test
    void resolvesSecretsManagerArnWholeSecretShorthandInArnRegion() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:MySecret";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s::::}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void resolvesWholeSecretArnWhoseNameIsSecretString() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:SecretString";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void resolvesJsonKeyFromArnWhoseNameStartsWithSecretString() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:SecretStringName";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s:SecretString:password}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void binaryOnlySecretFailsBeforeRdsProvisioning() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(null);
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "secret my-secret has no SecretString value to resolve"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void missingSecretJsonKeyFailsBeforeRdsProvisioning() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"username\":\"admin\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "JSON key 'password' not found in secret my-secret"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void extraSecretsManagerSuffixFailsWithoutReadingSecretOrCreatingDatabase() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password:::extra}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void unsupportedSecretsManagerSecretStringTypeFailsBeforeSecretLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretBinary:password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void resolvesSsmDynamicReferenceInMasterPassword() {
        Parameter param = mock(Parameter.class);
        when(param.getValue()).thenReturn("resolved-ssm");
        when(param.getType()).thenReturn("String");
        when(ssmService.getParameter(eq("/db/password"), any())).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password}}",
                 "DatabaseName":"appdb"}
                """);

        // The {{resolve:ssm:<name>}} dynamic reference is substituted with the parameter value.
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), eq("16.3"),
                eq("admin"), eq("resolved-ssm"), eq("appdb"), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
    }

    @Test
    void resolvesPlaintextSsmDynamicReferenceInMasterUsername() {
        Parameter param = new Parameter("/db/username", "resolved-user", "String");
        when(ssmService.getParameter("/db/username", "us-east-1")).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"{{resolve:ssm:/db/username}}",
                 "MasterUserPassword":"secret"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("resolved-user"), eq("secret"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
    }

    @Test
    void resolvesStringListSsmDynamicReference() {
        Parameter param = new Parameter("/db/password-list", "first,second", "StringList");
        when(ssmService.getParameter("/db/password-list", "us-east-1")).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password-list}}"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first,second"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
    }

    @Test
    void resolvesSecureSsmDynamicReferenceInMasterPassword() {
        Parameter param = new Parameter("/db/password", "resolved-secure", "SecureString");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        stubCreatedInstance("mydb");

        StackResource resource = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password}}"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbInstance(eq("mydb"), eq("postgres"), any(), eq("admin"), eq("resolved-secure"), any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), eq("us-east-1"), anyBoolean(), any(DbInstanceSettings.class), any(), any(), any(),
                isNull());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::RDS::DBInstance", "AWS::RDS::DBCluster"})
    void rejectsSecureSsmDynamicReferenceInMasterUsername(String resourceType) {
        StackResource resource = provision("Database", resourceType, """
                {"Engine":"postgres",
                 "MasterUsername":"{{resolve:ssm-secure:/db/username}}",
                 "MasterUserPassword":"secret"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "ssm-secure dynamic references are supported only for MasterUserPassword"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void rejectsSecureStringParameterForPlaintextSsmDynamicReference() {
        Parameter param = new Parameter("/db/password", "resolved-secure", "SecureString");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type String or StringList for an ssm dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void rejectsPlaintextParameterForSecureSsmDynamicReference() {
        Parameter param = new Parameter("/db/password", "resolved-plain", "String");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type SecureString for an ssm-secure dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void resolvesPinnedSsmVersionInStackRegion() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("String");
        ParameterHistory versionTwo = new ParameterHistory();
        versionTwo.setVersion(2);
        versionTwo.setValue("latest-password");
        versionTwo.setType("String");
        when(ssmService.getParameterHistory("/db/password", "us-west-2"))
                .thenReturn(List.of(versionOne, versionTwo));

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:1}}"}
                """, "us-west-2");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first-password"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-west-2"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(ssmService, never()).getParameter(any(), any());
    }

    @Test
    void resolvesPinnedSecureSsmVersionInStackRegion() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("SecureString");
        when(ssmService.getParameterHistory("/db/password", "us-west-2"))
                .thenReturn(List.of(versionOne));

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password:1}}"}
                """, "us-west-2");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first-password"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-west-2"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(),
                isNull(), isNull());
        verify(ssmService, never()).getParameter(any(), any());
    }

    @Test
    void rejectsMismatchedPinnedSsmParameterType() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("SecureString");
        when(ssmService.getParameterHistory("/db/password", "us-east-1"))
                .thenReturn(List.of(versionOne));

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:1}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type String or StringList for an ssm dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void missingPinnedSsmVersionFailsResourceWithoutUsingLatestValue() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("String");
        when(ssmService.getParameterHistory("/db/password", "us-east-1"))
                .thenReturn(List.of(versionOne));

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:99}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("Parameter version 99 not found"));
        verify(ssmService, never()).getParameter(any(), any());
        verifyNoInteractions(rdsService);
    }

    @ParameterizedTest(name = "malformed SSM version suffix [{0}]")
    @ValueSource(strings = {
            "", "+1", " ", " 1", "1 ", "-1", "not-a-version", "1:2"
    })
    void malformedPinnedSsmVersionFailsWithValidationError(String version) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:%s}}"}
                """.formatted(version));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @ParameterizedTest(name = "invalid numeric SSM version suffix [{0}]")
    @ValueSource(strings = {"0", "9223372036854775808"})
    void invalidNumericPinnedSsmVersionFailsWithValidationError(String version) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:%s}}"}
                """.formatted(version));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "SSM parameter version must be a positive integer"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @ParameterizedTest(name = "invalid SSM parameter name [{0}]")
    @ValueSource(strings = {"", "invalid name", "/db/password+extra", "/db/password?extra", "/db/password:label"})
    void invalidSsmParameterNameFailsBeforeParameterLookup(String parameterName) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:%s}}"}
                """.formatted(parameterName));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void unclosedSsmDynamicReferenceFailsBeforeParameterLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void unclosedSecretsManagerDynamicReferenceFailsBeforeSecretLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void secretsManagerStageAndVersionIdTogetherFailResource() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password:AWSCURRENT:version-id}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("cannot both be specified"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void provisionsDbSubnetGroupWithResolvedSubnetIds() {
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(group.getDbSubnetGroupArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:subgrp:my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        StackResource r = provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """);

        assertEquals("my-subnet-group", r.getPhysicalId());
        assertEquals("my-subnet-group", r.getAttributes().get("DBSubnetGroupName"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:subgrp:my-subnet-group",
                r.getAttributes().get("DBSubnetGroupArn"));
        verify(rdsService).createDbSubnetGroup("my-subnet-group", "db subnets",
                List.of("subnet-a", "subnet-b"), "us-east-1", Map.of());
    }

    @Test
    void provisionsDbSubnetGroupInStackRegion() {
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":["subnet-a"]}
                """, "us-west-2");

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a"), "us-west-2", Map.of());
    }

    static Stream<String> renamedGroupTypes() {
        return Stream.of("AWS::RDS::DBSubnetGroup", "AWS::RDS::DBParameterGroup",
                "AWS::RDS::DBClusterParameterGroup");
    }

    /** An update in {@code region} that renames the group of {@code type} from old-group to new-group, uncommitted. */
    private StackResource renameGroup(String type, String region) {
        return renameGroup(provisioner, type, region, null);
    }

    /** As {@link #renameGroup(String, String)}, run by {@code dispatcher} under {@code updateReplacePolicy}. */
    private StackResource renameGroup(CfnResourceDispatcher dispatcher, String type, String region,
                                      String updateReplacePolicy) {
        String json = switch (type) {
            case "AWS::RDS::DBSubnetGroup" -> {
                DbSubnetGroup group = mock(DbSubnetGroup.class);
                when(group.getDbSubnetGroupName()).thenReturn("new-group");
                when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);
                yield """
                        {"DBSubnetGroupName":"new-group","SubnetIds":["subnet-a"]}""";
            }
            case "AWS::RDS::DBParameterGroup" -> {
                DbParameterGroup group = mock(DbParameterGroup.class);
                when(group.getDbParameterGroupName()).thenReturn("new-group");
                when(rdsService.createDbParameterGroup(any(), any(), any(), anyMap(), any())).thenReturn(group);
                yield """
                        {"DBParameterGroupName":"new-group","Family":"postgres16"}""";
            }
            case "AWS::RDS::DBClusterParameterGroup" -> {
                DbClusterParameterGroup group = mock(DbClusterParameterGroup.class);
                when(group.getDbClusterParameterGroupName()).thenReturn("new-group");
                when(rdsService.createDbClusterParameterGroup(any(), any(), any(), anyMap(), any()))
                        .thenReturn(group);
                yield """
                        {"DBClusterParameterGroupName":"new-group","Family":"aurora-postgresql16",
                         "Parameters":{}}""";
            }
            default -> throw new IllegalArgumentException(type);
        };
        return provisionReplacing(dispatcher, "Group", type, json, region, "old-group", Map.of(),
                updateReplacePolicy);
    }

    private void verifyGroupDeleted(String type, String id, String region, VerificationMode mode) {
        switch (type) {
            case "AWS::RDS::DBSubnetGroup" -> verify(rdsService, mode).deleteDbSubnetGroup(id, region);
            case "AWS::RDS::DBParameterGroup" -> verify(rdsService, mode).deleteDbParameterGroup(id, region);
            default -> verify(rdsService, mode).deleteDbClusterParameterGroup(id, region);
        }
    }

    /** The group of {@code type} named {@code id} is gone from RDS when something tries to delete it. */
    private void stubGroupGone(String type, String id) {
        switch (type) {
            case "AWS::RDS::DBSubnetGroup" -> doThrow(new AwsException("DBSubnetGroupNotFoundFault", "gone", 404))
                    .when(rdsService).deleteDbSubnetGroup(id, "us-east-1");
            case "AWS::RDS::DBParameterGroup" -> doThrow(new AwsException("DBParameterGroupNotFound", "gone", 404))
                    .when(rdsService).deleteDbParameterGroup(id, "us-east-1");
            default -> doThrow(new AwsException("DBClusterParameterGroupNotFound", "gone", 404))
                    .when(rdsService).deleteDbClusterParameterGroup(id, "us-east-1");
        }
    }

    @ParameterizedTest
    @MethodSource("renamedGroupTypes")
    void renamedGroupKeepsItsPredecessorUntilTheUpdateCommitsAndDeletesItInTheStackRegion(String type) {
        StackResource r = renameGroup(type, "eu-west-1");

        assertEquals("new-group", r.getPhysicalId());
        verifyGroupDeleted(type, "old-group", "eu-west-1", never());
        verifyGroupDeleted(type, "old-group", "us-east-1", never());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old-group", provisioner.updateCleanupPhysicalId(r));

        assertTrue(provisioner.completeUpdate(r, "eu-west-1").complete());

        verifyGroupDeleted(type, "old-group", "eu-west-1", times(1));
        verifyGroupDeleted(type, "old-group", "us-east-1", never());
    }

    @ParameterizedTest
    @MethodSource("renamedGroupTypes")
    void renamedGroupIsRolledBackToItsPredecessor(String type) {
        StackResource r = renameGroup(type, "us-east-1");

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("old-group", r.getPhysicalId());
        verifyGroupDeleted(type, "new-group", "us-east-1", times(1));
        verifyGroupDeleted(type, "old-group", "us-east-1", never());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @ParameterizedTest
    @MethodSource("renamedGroupTypes")
    void renamedGroupUnderRetainIsKeptWhenTheUpdateCommits(String type) {
        StackResource r = renameGroup(type, "us-east-1");
        r.setUpdateReplacePolicy("Retain");

        provisioner.completeUpdate(r, "us-east-1");

        verifyGroupDeleted(type, "old-group", "us-east-1", never());
        assertEquals("new-group", r.getPhysicalId());
    }

    @ParameterizedTest
    @MethodSource("renamedGroupTypes")
    void renamedGroupAlreadyGoneFromRdsCountsAsDeleted(String type) {
        StackResource r = renameGroup(type, "us-east-1");
        stubGroupGone(type, "old-group");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        assertNull(provisioner.updateCleanupPhysicalId(r));
    }

    /** The caller loses its rights, but for the delete where it {@code may}, once RDS has refused the parameters. */
    @ParameterizedTest
    @CsvSource({
            "DBParameterGroup, false, false", "DBParameterGroup, false, true",
            "DBParameterGroup, true, false", "DBParameterGroup, true, true",
            "DBClusterParameterGroup, false, false", "DBClusterParameterGroup, false, true",
            "DBClusterParameterGroup, true, false", "DBClusterParameterGroup, true, true"})
    void aNewGroupWhoseParametersAreRefusedIsDeletedOnlyByWhoMay(String kind, boolean update, boolean may) {
        String type = "AWS::RDS::" + kind;
        Set<String> allowed = new HashSet<>(Set.of("rds:*"));
        Answer<Object> refuse = call -> {
            allowed.clear();
            allowed.add(may ? "rds:Delete" + kind : "rds:Describe" + kind + "s");
            throw new AwsException("InvalidDBParameterGroupState", "busy", 400);
        };
        when(rdsService.modifyDbParameterGroup(any(), anyMap(), any(), any())).thenAnswer(refuse);
        when(rdsService.modifyDbClusterParameterGroup(any(), anyMap(), any(), any())).thenAnswer(refuse);
        CfnResourceDispatcher dispatcher = dispatcherAllowing(allowed);
        String json = """
                {"%sName": "new-group", "Description": "new", "Family": "postgres16",
                 "Parameters": {"work_mem": "1"}}""".formatted(kind);

        StackResource r = update
                ? provisionReplacing(dispatcher, "Group", type, json, "us-east-1", "old-group", Map.of(), null)
                : dispatcher.provision("Group", type, props(json), engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("busy", r.getStatusReason());
        verifyGroupDeleted(type, "new-group", "us-east-1", times(may ? 1 : 0));
        verifyGroupDeleted(type, "old-group", "us-east-1", never());
        assertEquals(update && !may ? "new-group" : null, provisioner.updateCleanupPhysicalId(r));
        assertEquals(update ? "old-group" : may ? null : "new-group", r.getPhysicalId());
        assertEquals(!update && !may, r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /**
     * Repro for issue #2937: a CDK cross-stack VPC exposes its subnet ids as one comma-joined
     * export, so the consuming stack passes {@code SubnetIds} as a list-valued intrinsic
     * ({@code Fn::Split} over {@code Fn::ImportValue}) rather than a literal JSON array. The
     * provisioner must still forward the two real subnet ids.
     */
    @Test
    void provisionsDbSubnetGroupFromCrossStackSplitImport() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group",
                 "SubnetIds":{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1", Map.of());
    }

    /**
     * Repro for issue #2937: when {@code SubnetIds} is a literal array whose {@code Fn::Select}
     * index runs past the imported list, the element resolves to "" and must be dropped rather
     * than forwarded as a phantom id that {@code describeSubnets} then reports as non-existent.
     */
    @Test
    void provisionsDbSubnetGroupDropsBlankResolvedSubnetIds() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::Select":[0,{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]},
                   {"Fn::Select":[5,{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a"), "us-east-1", Map.of());
    }

    /**
     * Repro for issue #2937: an array element that is itself a list-valued intrinsic
     * ({@code Fn::Split}) collapses to one comma-joined string under scalar resolution, which
     * {@code describeSubnets} then cannot match — surfacing as "subnets do not exist".
     */
    @Test
    void provisionsDbSubnetGroupExpandsSplitElementInsideArray() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1", Map.of());
    }

    @Test
    void provisionsDbSubnetGroupExpandsFnIfInsideArray() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        conditions = Map.of("UseVpcSubnets", true);
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any(), anyMap())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::If":["UseVpcSubnets",{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]},"subnet-default"]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1", Map.of());
    }

    @Test
    void provisionsDbParameterGroup() {
        DbParameterGroup group = mock(DbParameterGroup.class);
        when(group.getDbParameterGroupName()).thenReturn("my-pg");
        when(group.getDbParameterGroupArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:pg:my-pg");
        when(rdsService.createDbParameterGroup(any(), any(), any(), anyMap(), any())).thenReturn(group);

        StackResource r = provision("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params"}
                """);

        assertEquals("my-pg", r.getPhysicalId());
        assertEquals("my-pg", r.getAttributes().get("DBParameterGroupName"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:pg:my-pg", r.getAttributes().get("DBParameterGroupArn"));
        verify(rdsService).createDbParameterGroup(
                "my-pg", "postgres16", "params", Map.of(), "us-east-1");
    }

    /**
     * AWS::RDS::DBParameterGroup and AWS::RDS::DBClusterParameterGroup give the template's Tags to the create, which
     * stores them with the group's first write, as CreateDBParameterGroup and CreateDBClusterParameterGroup do.
     */
    @Test
    void parameterGroupsAreCreatedWithTheTemplatesTags() {
        DbParameterGroup group = mock(DbParameterGroup.class);
        when(group.getDbParameterGroupName()).thenReturn("tagged-pg");
        when(rdsService.createDbParameterGroup(any(), any(), any(), anyMap(), any())).thenReturn(group);
        DbClusterParameterGroup clusterGroup = mock(DbClusterParameterGroup.class);
        when(clusterGroup.getDbClusterParameterGroupName()).thenReturn("tagged-cpg");
        when(rdsService.createDbClusterParameterGroup(any(), any(), any(), anyMap(), any())).thenReturn(clusterGroup);

        provision("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"tagged-pg","Family":"postgres16","Description":"params",
                 "Tags":[{"Key":"team","Value":"data"},{"Key":"env","Value":"dev"}]}
                """);
        provision("Cpg", "AWS::RDS::DBClusterParameterGroup", """
                {"DBClusterParameterGroupName":"tagged-cpg","Family":"aurora-postgresql16","Description":"params",
                 "Parameters":{},"Tags":[{"Key":"team","Value":"data"}]}
                """);

        verify(rdsService).createDbParameterGroup("tagged-pg", "postgres16", "params",
                Map.of("team", "data", "env", "dev"), "us-east-1");
        verify(rdsService).createDbClusterParameterGroup("tagged-cpg", "aurora-postgresql16", "params",
                Map.of("team", "data"), "us-east-1");
    }

    @Test
    void provisionsDbProxyWithDefaultAuthSchemeEndpointAndArnAttributes() {
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("app-proxy");
        // RDS Proxy endpoint is a bare hostname (clients connect on the engine's default port).
        when(proxy.getEndpoint()).thenReturn("host.docker.internal");
        when(proxy.getDbProxyArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc");
        when(proxy.getVpcId()).thenReturn("vpc-default");
        when(rdsService.createDbProxy(any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        StackResource r = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","RequireTLS":true,
                 "DebugLogging":true,"IdleClientTimeout":120,"DefaultAuthScheme":"IAM_AUTH",
                 "EndpointNetworkType":"DUAL","TargetConnectionNetworkType":"IPV6",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Tags":[{"Key":"owner","Value":"platform"}]}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("app-proxy", r.getPhysicalId());
        // GetAtt "Endpoint" is the (bare-host) proxy endpoint, passed through from the model.
        assertEquals("host.docker.internal", r.getAttributes().get("Endpoint"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc", r.getAttributes().get("DBProxyArn"));
        assertEquals("vpc-default", r.getAttributes().get("VpcId"));
        verify(rdsService).createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(true), eq(true),
                eq("IAM_AUTH"), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("subnet-a", "subnet-b")), eq(List.of()), eq(List.of()),
                eq(120), eq(true), eq(Map.of("owner", "platform")), eq("us-east-1"),
                eq("DUAL"), eq("IPV6"));
    }

    @Test
    void rejectsExplicitlyBlankDbProxyDefaultAuthSchemeBeforeMutation() {
        StackResource resource = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL",
                 "DefaultAuthScheme":"   ",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Auth":[{"AuthScheme":"SECRETS",
                           "SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf",
                           "IAMAuth":"DISABLED"}]}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "DefaultAuthScheme must be NONE or IAM_AUTH"));
        verify(rdsService, never()).createDbProxy(
                any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any());
    }

    @Test
    void preservesDbProxyAuthUserNameAndDerivesSqlServerEnabledIamAuth() {
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("sqlserver-proxy");
        when(rdsService.createDbProxy(
                any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        StackResource resource = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"sqlserver-proxy","EngineFamily":"SQLSERVER",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Auth":[{"AuthScheme":"SECRETS",
                           "SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf",
                           "IAMAuth":"ENABLED","UserName":"database-user",
                           "ClientPasswordAuthType":"SQL_SERVER_AUTHENTICATION"}]}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DbProxyAuth>> authCaptor = ArgumentCaptor.forClass(List.class);
        verify(rdsService).createDbProxy(
                eq("sqlserver-proxy"), eq("SQLSERVER"), eq(false), eq(true), eq("NONE"),
                eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("subnet-a", "subnet-b")), eq(List.of()), authCaptor.capture(),
                eq(1800), eq(false), eq(Map.of()), eq("us-east-1"), isNull(), isNull());
        assertEquals("database-user", authCaptor.getValue().getFirst().getUserName());
        assertEquals("ENABLED", authCaptor.getValue().getFirst().getIamAuth());
    }

    @Test
    void rejectsInvalidDbProxyNetworkTypeValueBeforeMutation() {
        StackResource invalidTarget = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL",
                 "DefaultAuthScheme":"IAM_AUTH","TargetConnectionNetworkType":"DUAL",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"]}
                """);

        assertEquals("CREATE_FAILED", invalidTarget.getStatus());
        assertTrue(invalidTarget.getStatusReason().contains("TargetConnectionNetworkType must be"));
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void mutableDbProxyUpdatePreservesPhysicalIdentity() {
        String proxyArn = "arn:aws:rds:us-west-2:000000000000:db-proxy:prx-abc";
        DbProxy existing = mock(DbProxy.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getDbProxyArn()).thenReturn(proxyArn);
        when(rdsService.getDbProxy("app-proxy", "us-west-2")).thenReturn(existing);

        DbProxy updated = mock(DbProxy.class);
        when(updated.getDbProxyName()).thenReturn("app-proxy");
        when(updated.getEndpoint()).thenReturn("updated.proxy.local");
        when(updated.getDbProxyArn()).thenReturn(proxyArn);
        when(rdsService.modifyDbProxy(eq("app-proxy"), eq("NONE"), anyList(), eq(true),
                eq(90), eq(true), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("sg-updated")), isNull(), eq("us-west-2")))
                .thenReturn(updated);

        StackResource resource = provisionExisting("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","RequireTLS":true,
                 "DebugLogging":true,"IdleClientTimeout":90,"DefaultAuthScheme":"NONE",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "VpcSecurityGroupIds":["sg-updated"],
                 "Tags":[{"Key":"owner","Value":"platform"}],
                 "Auth":[{"AuthScheme":"SECRETS","SecretArn":"arn:aws:secretsmanager:us-west-2:000000000000:secret:db-AbCdEf","IAMAuth":"DISABLED"}]}
                """, "us-west-2", "app-proxy",
                Map.of("Endpoint", "old.proxy.local", "DBProxyArn", proxyArn));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("app-proxy", resource.getPhysicalId());
        assertEquals("updated.proxy.local", resource.getAttributes().get("Endpoint"));
        assertEquals(proxyArn, resource.getAttributes().get("DBProxyArn"));
        verify(rdsService, atLeastOnce()).getDbProxy("app-proxy", "us-west-2");
        verify(rdsService).modifyDbProxy(eq("app-proxy"), eq("NONE"), anyList(), eq(true),
                eq(90), eq(true), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("sg-updated")), isNull(), eq("us-west-2"));
        verify(rdsService).replaceTags(proxyArn, Map.of("owner", "platform"), List.of());
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void aDbProxyChangeThatNeedsAReplacementUnderTheSameNameFailsBeforeMutation() {
        String before = """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","DefaultAuthScheme":"IAM_AUTH",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],"EndpointNetworkType":"IPV4"}
                """;

        for (String changed : List.of(before.replace("POSTGRESQL", "MYSQL"), before.replace("IPV4", "DUAL"),
                before.replace("subnet-b", "subnet-c"))) {
            StackResource resource = provisioner.provision("Proxy", "AWS::RDS::DBProxy", props(changed), engine(),
                    "us-east-1", "000000000000", "my-stack", "app-proxy", Map.of(), event -> { }, props(before));

            assertEquals("CREATE_FAILED", resource.getStatus());
            assertTrue(resource.getStatusReason().contains("custom-named resource requires replacing"),
                    resource.getStatusReason());
        }
        verify(rdsService, never()).modifyDbProxy(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void reconcilesCompleteTargetGroupPoolConfigurationInStackRegion() {
        String targetGroupArn =
                "arn:aws:rds:us-west-2:000000000000:target-group:prx-tg-abc";
        DbProxyTargetGroup existing = mock(DbProxyTargetGroup.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getTargetGroupName()).thenReturn("default");
        when(rdsService.getDbProxyTargetGroupByArn(targetGroupArn, "us-west-2"))
                .thenReturn(existing);
        when(rdsService.describeDbProxyTargetGroups("app-proxy", "default", "us-west-2"))
                .thenReturn(List.of(existing));

        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getEngineFamily()).thenReturn("MYSQL");
        when(rdsService.getDbProxy("app-proxy", "us-west-2")).thenReturn(proxy);

        DbProxyTargetGroup reconciled = mock(DbProxyTargetGroup.class);
        when(reconciled.getDbProxyName()).thenReturn("app-proxy");
        when(reconciled.getTargetGroupArn()).thenReturn(targetGroupArn);
        when(rdsService.reconcileDbProxyTargetGroup("app-proxy", "default",
                List.of("mycluster"), List.of(), 90, 40, 17,
                "SET sql_mode='STRICT_ALL_TABLES'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2")).thenReturn(reconciled);

        StackResource resource = provisionExisting("Tg", "AWS::RDS::DBProxyTargetGroup", """
                {"DBProxyName":"app-proxy","TargetGroupName":"default",
                 "DBClusterIdentifiers":["mycluster"],
                 "ConnectionPoolConfigurationInfo":{
                   "MaxConnectionsPercent":90,
                   "MaxIdleConnectionsPercent":40,
                   "ConnectionBorrowTimeout":17,
                   "InitQuery":"SET sql_mode='STRICT_ALL_TABLES'",
                   "SessionPinningFilters":["EXCLUDE_VARIABLE_SETS"]}}
                """, "us-west-2", targetGroupArn,
                Map.of("TargetGroupArn", targetGroupArn, "DBProxyName", "app-proxy"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(targetGroupArn, resource.getPhysicalId());
        assertEquals(targetGroupArn, resource.getAttributes().get("TargetGroupArn"));
        assertEquals("app-proxy", resource.getAttributes().get("DBProxyName"));
        verify(rdsService).getDbProxyTargetGroupByArn(targetGroupArn, "us-west-2");
        verify(rdsService).reconcileDbProxyTargetGroup("app-proxy", "default",
                List.of("mycluster"), List.of(), 90, 40, 17,
                "SET sql_mode='STRICT_ALL_TABLES'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2");
    }

    @Test
    void updateStackReconcilesExistingDbSubnetGroupInsteadOfRecreating() {
        // Regression for lex00/floci#16: CloudFormationService re-invokes provision() for every
        // resource on every UpdateStack regardless of whether its properties changed, so a fixed-name
        // DBSubnetGroup already on file used to hit createDbSubnetGroup again and throw
        // DBSubnetGroupAlreadyExists, rolling back an otherwise no-op update.
        DbSubnetGroup existing = mock(DbSubnetGroup.class);
        when(rdsService.getDbSubnetGroup("my-subnet-group", "us-east-1")).thenReturn(existing);
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.modifyDbSubnetGroup(eq("my-subnet-group"), any(), anyList(), eq("us-east-1")))
                .thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """, "my-subnet-group");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("my-subnet-group", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any(), anyMap());
        verify(rdsService).modifyDbSubnetGroup("my-subnet-group", "db subnets", List.of("subnet-a", "subnet-b"),
                "us-east-1");
    }

    @Test
    void updateStackReconcilesAMixedCaseDbSubnetGroupNameAgainstItsLowerCasePhysicalId() {
        // RDS stores the name in lower case, so the prior physical id is "my-subnet-group" while the
        // template keeps naming the group "My-Subnet-Group".
        when(rdsService.getDbSubnetGroup("my-subnet-group", "us-east-1")).thenReturn(mock(DbSubnetGroup.class));
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.modifyDbSubnetGroup(eq("my-subnet-group"), any(), anyList(), eq("us-east-1")))
                .thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"My-Subnet-Group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """, "my-subnet-group");

        assertEquals("my-subnet-group", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any(), anyMap());
        verify(rdsService).modifyDbSubnetGroup("my-subnet-group", "db subnets", List.of("subnet-a", "subnet-b"),
                "us-east-1");
    }

    @Test
    void updateStackReconcilesADbSubnetGroupWhoseStoredPhysicalIdKeepsTheCaseAnOlderBuildWrote() {
        when(rdsService.getDbSubnetGroup("cfnmixed", "us-east-1")).thenReturn(mock(DbSubnetGroup.class));
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("cfnmixed");
        when(rdsService.modifyDbSubnetGroup(eq("cfnmixed"), any(), anyList(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupDescription":"db subnets","SubnetIds":["subnet-a","subnet-b"]}
                """, "CfnMixed");

        assertEquals("cfnmixed", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any(), anyMap());
        verify(rdsService, never()).deleteDbSubnetGroup(any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aDbClusterParameterGroupWithoutParametersIsRefused() {
        StackResource r = provision("Cpg", "AWS::RDS::DBClusterParameterGroup", """
                {"DBClusterParameterGroupName":"my-cpg","Family":"aurora-postgresql16","Description":"params"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals("Model validation failed (#: required key [Parameters] not found)", r.getStatusReason());
        verify(rdsService, never()).createDbClusterParameterGroup(any(), any(), any(), anyMap(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DBParameterGroup | Description | {\"Family\":\"postgres16\"}",
            "DBParameterGroup | Family | {\"Description\":\"params\"}",
            "DBClusterParameterGroup | Description | {\"Family\":\"aurora-postgresql16\",\"Parameters\":{}}",
            "DBClusterParameterGroup | Family | {\"Description\":\"params\",\"Parameters\":{}}"})
    void aParameterGroupWithoutARequiredPropertyIsRefused(String type, String property, String properties) {
        StackResource r = provision("Pg", "AWS::RDS::" + type, properties);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals("Model validation failed (#: required key [" + property + "] not found)", r.getStatusReason());
        verifyNoInteractions(rdsService);
    }

    /** A group that an earlier version made without a description goes on without one and can go back to that. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{`Family`:`postgres16`} | {`Family`:`postgres16`,`Parameters`:{`work_mem`:`2`}} | false |",
            "{`Family`:`postgres16`} | {} | false | Family",
            "{`Family`:`postgres16`,`Description`:`params`} | {`Family`:`postgres16`} | false | Description",
            "{`Family`:`postgres16`,`Description`:`params`} | {`Parameters`:{`work_mem`:`2`}} | true |"})
    void anUpdateMayOnlyLackWhatItsStackLackedBefore(String before, String after, boolean goesBack, String missing) {
        DbParameterGroup existing = mock(DbParameterGroup.class);
        when(existing.getDbParameterGroupName()).thenReturn("my-pg");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(existing);

        String type = "AWS::RDS::DBParameterGroup";
        JsonNode prior = props(before.replace('`', '"'));
        JsonNode now = props(after.replace('`', '"'));
        PropertyChanges changes = PropertyChanges.between(type, true, prior, now);

        StackResource r = dispatcherAllowing("rds:*").provision("Pg", type, now, engine(), "us-east-1",
                "000000000000", "my-stack", "my-pg", Map.of(), event -> { }, prior,
                goesBack ? changes.goingBack() : changes, null, engine());

        assertEquals(missing == null ? null : "Model validation failed (#: required key [" + missing + "] not found)",
                r.getStatusReason());
        verify(rdsService, times(missing == null ? 1 : 0)).modifyDbParameterGroup(eq("my-pg"),
                eq(Map.of("work_mem", "2")), any(), eq("us-east-1"));
    }

    /** A stack makes no new database with the master user RDS keeps for itself, and its way back takes the name it had. */
    @ParameterizedTest
    @CsvSource({"DBInstance, false", "DBInstance, true", "DBCluster, false", "DBCluster, true"})
    void aNewDatabaseCannotHaveTheMasterUserRdsKeepsForItself(String type, boolean goesBack) {
        stubCreatedInstance("mydb");
        createDbClusterEchoesRequestedId();
        JsonNode reserved = props("""
                {"%sIdentifier":"mydb","Engine":"%s","MasterUsername":"rdsadmin","MasterUserPassword":"secret-1"}
                """.formatted(type, "DBCluster".equals(type) ? "aurora-postgresql" : "postgres"));
        String resourceType = "AWS::RDS::" + type;
        PropertyChanges changes = PropertyChanges.between(resourceType, false, null, reserved);

        StackResource r = provisioner.provision("Db", resourceType, reserved, engine(), "us-east-1", "000000000000",
                "my-stack", null, Map.of(), event -> { }, null, goesBack ? changes.goingBack() : changes, null, null);

        assertEquals(goesBack ? "CREATE_COMPLETE" : "CREATE_FAILED", r.getStatus(), r.getStatusReason());
        if (!goesBack) {
            assertEquals("InvalidParameterValue", r.getErrorCode());
            assertEquals("MasterUsername rdsadmin cannot be used as it is a reserved word used by the engine",
                    r.getStatusReason());
        }
    }

    @Test
    void parametersThatAreNoMapAreRefusedBeforeTheGroupIsCreated() {
        StackResource r = provision("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params",
                 "Parameters":["max_connections"]}
                """);

        assertEquals("Parameters must be a map of parameter names to values", r.getStatusReason());
        verify(rdsService, never()).createDbParameterGroup(any(), any(), any(), anyMap(), any());
    }

    @Test
    void aNewParameterGroupWhoseParametersAreRefusedIsDeletedAndTheRenamedOneKept() {
        when(rdsService.createDbParameterGroup(any(), any(), any(), anyMap(), any())).thenReturn(
                new DbParameterGroup("new-pg", "postgres16", "params"));
        when(rdsService.modifyDbParameterGroup(any(), any(), any(), any()))
                .thenThrow(new AwsException("InvalidParameterValue", "refused", 400));

        StackResource r = provisionExisting("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"new-pg","Family":"postgres16","Description":"params",
                 "Parameters":{"max_connections":"300"}}
                """, "us-east-1", "old-pg", Map.of());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).deleteDbParameterGroup("new-pg", "us-east-1");
        verify(rdsService, never()).deleteDbParameterGroup("old-pg", "us-east-1");
    }

    @Test
    void aFailedParameterUpdatePutsBackTheParametersItReset() {
        when(rdsService.modifyDbParameterGroup("my-pg", Map.of("max_connections", "300"), null, "us-east-1"))
                .thenThrow(new AwsException("InvalidParameterValue", "refused", 400));

        StackResource r = replaceWorkMemWithMaxConnections();

        InOrder calls = inOrder(rdsService);
        calls.verify(rdsService).resetDbParameterGroup("my-pg", false, List.of("work_mem"), "us-east-1");
        calls.verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"),
                Map.of("work_mem", "immediate"), "us-east-1");
        assertFalse(r.getAttributes().containsKey("__FlociRdsParametersUndo"));
    }

    @Test
    void aParameterRestoreThatFailedIsRetriedWhenTheRollbackIsContinued() {
        when(rdsService.modifyDbParameterGroup(any(), any(), any(), any()))
                .thenThrow(new AwsException("InternalFailure", "write failed", 500));
        StackResource r = replaceWorkMemWithMaxConnections();
        clearInvocations(rdsService);
        doReturn(null).when(rdsService).modifyDbParameterGroup(any(), any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"),
                Map.of("work_mem", "immediate"), "us-east-1");
        verify(rdsService).resetDbParameterGroup("my-pg", false, List.of("max_connections"), "us-east-1");
        assertFalse(r.getAttributes().containsKey("__FlociRdsParametersUndo"));
    }

    /** Upstream Floci keeps the parameters that its update changed in a record of its own. */
    @ParameterizedTest
    @ValueSource(strings = {"DBParameterGroup", "DBClusterParameterGroup"})
    void theRollbackOfAnUpdateThatUpstreamFlociBeganPutsTheParametersBack(String kind) {
        StackResource r = new StackResource();
        r.setLogicalId("Pg");
        r.setResourceType("AWS::RDS::" + kind);
        r.setPhysicalId("my-pg");
        r.getAttributes().put("__FlociDbParameterGroupParameters", "{\"work_mem\":\"4096\"}");
        r.getAttributes().put("__FlociDbParameterGroupSnapshot", """
                {"region":"eu-west-1","touched":["work_mem","max_connections"],"tags":{"work_mem":"4096"},
                 "tagKeys":"{\\"work_mem\\":\\"4096\\"}"}""");

        assertTrue(provisioner.rollbackUpdate(r));

        if (kind.equals("DBParameterGroup")) {
            verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"), Map.of(), "eu-west-1");
            verify(rdsService).resetDbParameterGroup("my-pg", false, List.of("max_connections"), "eu-west-1");
        } else {
            verify(rdsService).modifyDbClusterParameterGroup("my-pg", Map.of("work_mem", "4096"), Map.of(),
                    "eu-west-1");
            verify(rdsService).resetDbClusterParameterGroup("my-pg", false, List.of("max_connections"), "eu-west-1");
        }
        assertFalse(r.getAttributes().containsKey("__FlociDbParameterGroupSnapshot"));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    /**
     * The templates do not tell of {@code work_mem} changed outside the stack, which the update sets back. The previous
     * template has {@code work_mem=1} and {@code log_statement=all}, the next one the {@code same}, {@code less}
     * without the second, or {@code none}. The caller may do {@code actions} on the group.
     */
    @ParameterizedTest(name = "{0} holding work_mem={1}, next template {2}, may {3}")
    @CsvSource({
            "DBParameterGroup, 1, same, AddTagsToResource, ",
            "DBParameterGroup, 9, same, AddTagsToResource, Modify",
            "DBParameterGroup, , same, AddTagsToResource, Modify",
            "DBParameterGroup, 9, same, AddTagsToResource ModifyDBParameterGroup, ",
            "DBParameterGroup, 1, less, AddTagsToResource ResetDBParameterGroup, ",
            "DBParameterGroup, 9, less, AddTagsToResource ResetDBParameterGroup, Modify",
            "DBParameterGroup, 9, less, AddTagsToResource ModifyDBParameterGroup, Reset",
            "DBParameterGroup, 9, less, AddTagsToResource ModifyDBParameterGroup ResetDBParameterGroup, ",
            "DBParameterGroup, 9, none, AddTagsToResource, ",
            "DBClusterParameterGroup, 9, same, AddTagsToResource, ",
            "DBClusterParameterGroup, 9, less, AddTagsToResource ResetDBClusterParameterGroup, Modify",
            "DBClusterParameterGroup, 9, less, "
                    + "AddTagsToResource ModifyDBClusterParameterGroup ResetDBClusterParameterGroup, ",
            "DBClusterParameterGroup, 9, none, AddTagsToResource, Reset",
            "DBClusterParameterGroup, 9, none, AddTagsToResource ResetDBClusterParameterGroup, "})
    void anUpdateNeedsTheRightToSendWhatItSends(String kind, String held, String next, String actions, String refused) {
        StackResource r = updateOfTags(kind, held, next, actions);

        if (refused == null) {
            assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        } else {
            assertRefusedFor(r, "rds:" + refused + kind);
        }
        verify(rdsService, times(refused == null ? 1 : 0)).replaceTags(any(), eq(Map.of("env", "prod")), any());
        boolean cluster = kind.equals("DBClusterParameterGroup");
        boolean sets = refused == null && !"1".equals(held)
                && !next.equals("none") && !(cluster && next.equals("same"));
        boolean resets = refused == null && (next.equals("less") || cluster && next.equals("none"));
        Map<String, String> set = Map.of("work_mem", "1");
        List<String> reset = List.of("log_statement");
        verify(rdsService, times(sets && !cluster ? 1 : 0))
                .modifyDbParameterGroup(any(), sets ? eq(set) : anyMap(), any(), any());
        verify(rdsService, times(resets && !cluster ? 1 : 0))
                .resetDbParameterGroup(any(), eq(false), resets ? eq(reset) : anyList(), any());
        verify(rdsService, times(sets && cluster ? 1 : 0))
                .modifyDbClusterParameterGroup(any(), sets ? eq(set) : anyMap(), any(), any());
        verify(rdsService, times(resets && cluster ? 1 : 0))
                .resetDbClusterParameterGroup(any(), eq(false), resets ? eq(reset) : anyList(), any());
    }

    /** The rollback sets {@code work_mem} to the value from outside the stack again, or resets it where it had none. */
    @ParameterizedTest
    @CsvSource({"9, ModifyDBParameterGroup, ResetDBParameterGroup", ", ResetDBParameterGroup, ModifyDBParameterGroup"})
    void theRollbackNeedsTheRightToPutBackWhatTheUpdateSet(String held, String action, String other) {
        StackResource r = updateOfTags("DBParameterGroup", held, "same", "AddTagsToResource ModifyDBParameterGroup");
        clearInvocations(rdsService);

        CfnResourceDispatcher refusing = dispatcherAllowing("rds:AddTagsToResource", "rds:" + other);
        AwsException refusal = assertThrows(AwsException.class,
                () -> refusing.rollbackUpdate(r, "us-east-1", event -> { }));

        assertEquals("AccessDenied", refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains("rds:" + action), refusal.getMessage());
        verify(rdsService, never()).replaceTags(any(), anyMap(), anyList());
        assertTrue(dispatcherAllowing("rds:AddTagsToResource", "rds:" + action)
                .rollbackUpdate(r, "us-east-1", event -> { }));
        verify(rdsService, times(held == null ? 0 : 1)).modifyDbParameterGroup("my-pg", Map.of("work_mem", "9"),
                Map.of("work_mem", "immediate"), "us-east-1");
        verify(rdsService, times(held == null ? 1 : 0)).resetDbParameterGroup("my-pg", false, List.of("work_mem"),
                "us-east-1");
    }

    /** The group kept its parameters when the template dropped them all, so the rollback has none to put back. */
    @Test
    void theRollbackNeedsNoRightToParametersThatTheUpdateKept() {
        StackResource r = updateOfTags("DBParameterGroup", "9", "none", "AddTagsToResource");

        assertTrue(dispatcherAllowing("rds:AddTagsToResource").rollbackUpdate(r, "us-east-1", event -> { }));

        verify(rdsService, times(2)).replaceTags(any(), anyMap(), anyList());
        verify(rdsService, never()).modifyDbParameterGroup(any(), anyMap(), any(), any());
        verify(rdsService, never()).resetDbParameterGroup(any(), anyBoolean(), anyList(), any());
    }

    /** An update of the tags to the template {@code next} of {@link #anUpdateNeedsTheRightToSendWhatItSends}. */
    private StackResource updateOfTags(String kind, String held, String next, String actions) {
        String arn = "arn:aws:rds:us-east-1:000000000000:"
                + (kind.equals("DBClusterParameterGroup") ? "cluster-pg" : "pg") + ":my-pg";
        Map<String, String> values = new HashMap<>(Map.of("log_statement", "all"));
        if (held != null) {
            values.put("work_mem", held);
        }
        DbParameterGroup group = mock(DbParameterGroup.class);
        when(group.getDbParameterGroupName()).thenReturn("my-pg");
        when(group.getDbParameterGroupArn()).thenReturn(arn);
        when(group.getParameters()).thenReturn(values);
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(group);
        DbClusterParameterGroup clusterGroup = mock(DbClusterParameterGroup.class);
        when(clusterGroup.getDbClusterParameterGroupName()).thenReturn("my-pg");
        when(clusterGroup.getDbClusterParameterGroupArn()).thenReturn(arn);
        when(clusterGroup.getParameters()).thenReturn(values);
        when(rdsService.getDbClusterParameterGroup("my-pg", "us-east-1")).thenReturn(clusterGroup);
        when(rdsService.replaceTags(any(), anyMap(), anyList())).thenReturn(Map.of("env", "dev"));
        String template = """
                {"%sName": "my-pg", "Family": "postgres16", "Description": "params"%s,
                 "Tags": [{"Key": "env", "Value": "%s"}]}""";
        Map<String, String> parameters = Map.of(
                "same", ", \"Parameters\": {\"work_mem\": \"1\", \"log_statement\": \"all\"}",
                "less", ", \"Parameters\": {\"work_mem\": \"1\"}",
                // A DB cluster parameter group has to have the property.
                "none", kind.equals("DBClusterParameterGroup") ? ", \"Parameters\": {}" : "");
        Set<String> allowed = Stream.of(actions.split(" ")).map(action -> "rds:" + action).collect(Collectors.toSet());

        return dispatcherAllowing(allowed, arn).provision("Pg", "AWS::RDS::" + kind,
                props(template.formatted(kind, parameters.get(next), "prod")), engine(), "us-east-1",
                "000000000000", "my-stack", "my-pg", Map.of(kind + "Arn", arn), event -> { },
                props(template.formatted(kind, parameters.get("same"), "dev")), null, null, engine());
    }

    /** An update, expected to fail, from {@code work_mem=4096} to {@code max_connections=300}. */
    private StackResource replaceWorkMemWithMaxConnections() {
        DbParameterGroup group = new DbParameterGroup("my-pg", "postgres16", "params");
        group.getParameters().put("work_mem", "4096");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(group);
        String template = """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params",
                 "Parameters":{"%s":"%s"}}""";
        StackResource r = dispatcherAllowing("rds:*").provision("Pg", "AWS::RDS::DBParameterGroup",
                props(template.formatted("max_connections", "300")), engine(), "us-east-1", "000000000000", "my-stack",
                "my-pg", Map.of(), event -> { }, props(template.formatted("work_mem", "4096")), null, null, engine());
        assertEquals("CREATE_FAILED", r.getStatus());
        return r;
    }

    @Test
    void updateStackNoOpsExistingDbParameterGroupInsteadOfRecreating() {
        // DBParameterGroupName/Family/Description are all immutable on real AWS, so an unchanged
        // re-apply must no-op rather than hit createDbParameterGroup's DBParameterGroupAlreadyExists.
        DbParameterGroup existing = mock(DbParameterGroup.class);
        when(existing.getDbParameterGroupName()).thenReturn("my-pg");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params"}
                """, "my-pg");

        assertEquals("my-pg", r.getPhysicalId());
        assertEquals("my-pg", r.getAttributes().get("DBParameterGroupName"));
        verify(rdsService, never()).createDbParameterGroup(any(), any(), any(), anyMap(), any());
    }

    @Test
    void aParameterGroupItsCallerMayNotPutBackIsLeftToTheStack() {
        String arn = "arn:aws:rds:us-east-1:000000000000:pg:my-pg";
        DbParameterGroup existing = mock(DbParameterGroup.class);
        when(existing.getDbParameterGroupName()).thenReturn("my-pg");
        when(existing.getDbParameterGroupArn()).thenReturn(arn);
        when(existing.getParameters()).thenReturn(Map.of("work_mem", "1"));
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(existing);
        when(rdsService.replaceTags(arn, Map.of("env", "prod"), List.of())).thenReturn(Map.of("env", "dev"));
        Set<String> allowed = new HashSet<>(Set.of("rds:*"));
        when(rdsService.modifyDbParameterGroup("my-pg", Map.of("work_mem", "2"), null, "us-east-1"))
                .thenAnswer(call -> {
                    allowed.clear();
                    allowed.add("rds:ModifyDBParameterGroup");
                    throw new AwsException("InvalidDBParameterGroupState", "busy", 400);
                });
        String template = """
                {"DBParameterGroupName": "my-pg", "Family": "postgres16", "Description": "params",
                 "Parameters": {"work_mem": "%s"}, "Tags": [{"Key": "env", "Value": "%s"}]}""";

        StackResource r = dispatcherAllowing(allowed).provision("Pg", "AWS::RDS::DBParameterGroup",
                props(template.formatted("2", "prod")), engine(), "us-east-1", "000000000000", "my-stack", "my-pg",
                Map.of("DBParameterGroupArn", arn), event -> { }, props(template.formatted("1", "dev")), null, null,
                engine());

        assertEquals("busy", r.getStatusReason());
        verify(rdsService, never()).replaceTags(arn, Map.of("env", "dev"), List.of());
        verify(rdsService, never()).modifyDbParameterGroup("my-pg", Map.of("work_mem", "1"),
                Map.of("work_mem", "immediate"), "us-east-1");
        assertTrue(provisioner.rollbackUpdate(r));
        verify(rdsService).replaceTags(arn, Map.of("env", "dev"), List.of());
        verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "1"),
                Map.of("work_mem", "immediate"), "us-east-1");
    }

    @Test
    void updateStackNoOpsExistingDbClusterParameterGroupInsteadOfRecreating() {
        DbClusterParameterGroup existing = mock(DbClusterParameterGroup.class);
        when(existing.getDbClusterParameterGroupName()).thenReturn("my-cpg");
        when(rdsService.getDbClusterParameterGroup("my-cpg", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Cpg", "AWS::RDS::DBClusterParameterGroup", """
                {"DBClusterParameterGroupName":"my-cpg","Family":"aurora-postgresql16","Description":"params",
                 "Parameters":{}}
                """, "my-cpg");

        assertEquals("my-cpg", r.getPhysicalId());
        assertEquals("my-cpg", r.getAttributes().get("DBClusterParameterGroupName"));
        verify(rdsService, never()).createDbClusterParameterGroup(any(), any(), any(), anyMap(), any());
    }

    @Test
    void updateStackReconcilesExistingDbInstanceInsteadOfRecreating() {
        stubInstanceOnFile("mydb");

        StackResource r = provisionUpdate("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "mydb");

        assertEquals("mydb", r.getPhysicalId());
        verify(rdsService, never()).createDbInstance(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), nullable(String.class), anyBoolean(), any(DbInstanceSettings.class), any(), any(), any(),
                isNull());
        verify(rdsService).modifyDbInstance("mydb", "secret", null, null, null, null, "us-east-1", null, DbInstanceSettings.unchanged(), null, DbInstanceScalingChanges.unchanged(), null, null);
    }

    /** An update in a stack outside the default Region finds and changes its own resources, never us-east-1's. */
    @Test
    void anUpdateInAnotherRegionModifiesTheInstanceAndClusterOfThatRegion() {
        DbInstance instance = dbInstance("mydb");
        when(rdsService.getDbInstance("mydb", "eu-west-1")).thenReturn(instance);
        when(rdsService.modifyDbInstance(eq("mydb"), any(), any(), any(), any(), any(), eq("eu-west-1"), any(), any(DbInstanceSettings.class), any(), any(), any(), any())).thenReturn(instance);
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "eu-west-1")).thenReturn(cluster);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(cluster);

        provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "eu-west-1", "mydb", Map.of());
        provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","MasterUserPassword":"changed"}
                """, "eu-west-1", "mycluster", Map.of("DBClusterIdentifier", "mycluster"));

        verify(rdsService).modifyDbInstance("mydb", "secret", null, null, null, null, "eu-west-1", null, DbInstanceSettings.unchanged(), null, DbInstanceScalingChanges.unchanged(), null, null);
        verify(rdsService).modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("eu-west-1"), any());
        verify(rdsService, never()).getDbInstance(any());
        verify(rdsService, never()).getDbCluster(any());
        verify(rdsService, never()).createDbInstance(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), nullable(String.class), anyBoolean(), any(DbInstanceSettings.class), any(), any(), any(),
                isNull());
    }

    @Test
    void updateStackChangesAnExistingDbInstancesCaCertificate() {
        stubInstanceOnFile("mydb");

        provisionUpdate("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","CACertificateIdentifier":"rds-ca-rsa4096-g1"}
                """, "mydb");

        verify(rdsService).modifyDbInstance("mydb", "secret", null, null, null, null, "us-east-1", null, DbInstanceSettings.unchanged().withCaCertificateIdentifier("rds-ca-rsa4096-g1"), null, DbInstanceScalingChanges.unchanged(), null, null);
    }

    @Test
    void updateStackReconcilesExistingDbClusterInsteadOfRecreating() {
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin","MasterUserPassword":"secret"}
                """, "mycluster");

        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
        verify(rdsService).modifyDbCluster("mycluster", "secret", null, null, null, null, null, null, null, false, false, "us-east-1", null);
    }

    private static final String PRIOR_CLUSTER = "my-stack-cluster-0123456789ab";

    /** RdsService hands back a cluster named after whatever id the provisioner asked to create. */
    private void createDbClusterEchoesRequestedId() {
        Answer<DbCluster> echo = invocation -> {
            DbCluster created = mock(DbCluster.class);
            doReturn(invocation.getArgument(0)).when(created).getDbClusterIdentifier();
            return created;
        };
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), any())).thenAnswer(echo);
        when(rdsService.newClusterKeyArn(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(rdsService.setNewDbClusterKmsKeyId(any(), any(), any())).thenAnswer(invocation -> {
            DbCluster keyed = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(keyed).getDbClusterIdentifier();
            return keyed;
        });
    }

    private void createDbClusterInGlobalClusterEchoesRequestedId() {
        Answer<DbCluster> echo = invocation -> {
            DbCluster created = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(created).getDbClusterIdentifier();
            return created;
        };
        when(rdsService.createDbClusterInGlobalCluster(any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull())).thenAnswer(echo);
    }

    /** The unnamed cluster a previous CreateStack left on file under a generated physical id. */
    private DbCluster priorUnnamedCluster(String engineMode, boolean storageEncrypted) {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn(engineMode);
        when(existing.isStorageEncrypted()).thenReturn(storageEncrypted);
        when(rdsService.getDbCluster(PRIOR_CLUSTER, "us-east-1")).thenReturn(existing);
        return existing;
    }

    private StackResource updateUnnamedCluster(String json) {
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1", PRIOR_CLUSTER,
                Map.of("DBClusterIdentifier", PRIOR_CLUSTER, "Endpoint.Address", "prior.rds.local"));
    }

    @Test
    void updateStackReplacesDbClusterWhenEngineModeChangesAndDeletesThePriorOneOnlyAfterCommit() {
        // EngineMode is a createOnlyProperty of AWS::RDS::DBCluster. CloudFormation replacement
        // creates the new cluster under a distinct physical id while the prior cluster stays
        // untouched, and removes the prior one only in the post-commit cleanup.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","MasterUsername":"admin","MasterUserPassword":"secret",
                 "EngineMode":"serverless"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        assertTrue(replacement.startsWith("my-stack-cluster-"), replacement);
        assertEquals(replacement, r.getAttributes().get("DBClusterIdentifier"));
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null,
                "admin", "secret", null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, "serverless", false, null, false, Map.of(), null, null);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());

        // The engine announces and runs the cleanup after the stack update has committed.
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r, "us-east-1");
        assertTrue(cleanup.applicable());
        assertTrue(cleanup.complete());
        InOrder inOrder = inOrder(rdsService);
        inOrder.verify(rdsService).createDbCluster(eq(replacement), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
        inOrder.verify(rdsService).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(replacement, "us-east-1");
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void updateStackReplacesDbClusterWhenStorageEncryptedChanges() {
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","StorageEncrypted":true}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, true, null, false, Map.of(), null, null);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
        verify(rdsService, never()).deleteDbCluster(any(), any());
    }

    /** A CreateStack of a cluster naming {@code zones}, whose createOnly record then carries them. */
    private StackResource createUnnamedClusterInZones(String zones) {
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));
        when(rdsService.setClusterAvailabilityZones(any(), any(), any())).thenAnswer(invocation -> {
            DbCluster updated = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(updated).getDbClusterIdentifier();
            return updated;
        });
        StackResource created = createUnnamedCluster(
                "{\"Engine\":\"aurora-postgresql\",\"AvailabilityZones\":" + zones + "}");
        assertTrue(created.getAttributes().get(CREATE_ONLY_ATTR).contains("\"AvailabilityZones\""));
        return created;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[\"us-east-1c\"]",
            "[\"us-east-1b\",\"us-east-1a\"]",
            "[]"
    })
    void updateStackReplacesDbClusterWhenAvailabilityZonesChange(String zones) {
        // AvailabilityZones is conditionally createOnly and its schema keeps the list's order, so a
        // change set reports a new zone, a reordered list and an emptied list alike as a replacement.
        StackResource created = createUnnamedClusterInZones("[\"us-east-1a\",\"us-east-1b\"]");
        String prior = created.getPhysicalId();

        StackResource r = updateCluster(created,
                "{\"Engine\":\"aurora-postgresql\",\"AvailabilityZones\":" + zones + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void updateStackKeepsDbClusterWhenAvailabilityZonesAreUnchanged() {
        StackResource created = createUnnamedClusterInZones("[\"us-east-1b\",\"us-east-1a\"]");

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","AvailabilityZones":["us-east-1b","us-east-1a"],
                 "MasterUserPassword":"rotated"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(created.getPhysicalId(), r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void updateStackReplacesDbClusterWhenAvailabilityZonesAreLeftOut() {
        StackResource created = createUnnamedClusterInZones("[\"us-east-1a\"]");

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql"}
                """);

        assertNotEquals(created.getPhysicalId(), r.getPhysicalId());
    }

    @Test
    void updateStackReplacesDbClusterWhenAnEmptyListReplacesNone() {
        // A change set tells an empty list from none, so the record does too.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql"}
                """);
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","AvailabilityZones":[]}
                """);

        assertNotEquals(created.getPhysicalId(), r.getPhysicalId());
    }

    /**
     * An update of {@code committed} to {@code json} whose createOnly record is {@code record}, or
     * none when it is null, and whose previous template declared {@code priorJson}.
     */
    private StackResource updateClusterFromPriorTemplate(StackResource committed, String record,
                                                         String priorJson, String json) {
        Map<String, String> attributes = new HashMap<>(committed.getAttributes());
        if (record == null) {
            attributes.remove(CREATE_ONLY_ATTR);
        } else {
            attributes.put(CREATE_ONLY_ATTR, record);
        }
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));
        when(rdsService.setClusterAvailabilityZones(any(), any(), any())).thenAnswer(invocation -> {
            DbCluster updated = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(updated).getDbClusterIdentifier();
            return updated;
        });
        return provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(json), engine(), "us-east-1",
                "000000000000", "my-stack", committed.getPhysicalId(), attributes, event -> { },
                props(priorJson), null, null, engine());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void updateStackReadsTheZonesOfARecordThatPredatesThemFromThePriorTemplate(boolean hasRecord) {
        // A record written before the zones were kept, or no record at all, says nothing about
        // them, so the previous template's list is what the update is compared with.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        String record = created.getAttributes().get(CREATE_ONLY_ATTR);
        String withoutZones = record.replace(",\"AvailabilityZones\":\"\"", "");
        assertNotEquals(record, withoutZones);
        String legacy = hasRecord ? withoutZones : null;
        String prior = """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "AvailabilityZones":["us-east-1a"]}
                """;

        StackResource kept = updateClusterFromPriorTemplate(created, legacy, prior, prior);
        assertEquals(created.getPhysicalId(), kept.getPhysicalId(), kept.getStatusReason());

        StackResource replaced = updateClusterFromPriorTemplate(created, legacy, prior, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "AvailabilityZones":["us-east-1b"]}
                """);
        assertNotEquals(created.getPhysicalId(), replaced.getPhysicalId(), replaced.getStatusReason());
    }

    @Test
    void failedDbClusterReplacementLeavesThePriorClusterIntact() {
        // The replacement is created before anything is removed, so a create that fails leaves
        // the prior cluster standing and the resource still naming it; the engine then restores
        // the committed resource and nothing is owed to the cleanup.
        priorUnnamedCluster("provisioned", false);
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenThrow(new AwsException("InvalidParameterCombination",
                        "The engine mode serverless is not supported for aurora-postgresql 16.3.", 400));

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineVersion":"16.3","EngineMode":"serverless"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("engine mode serverless is not supported"));
        assertEquals(PRIOR_CLUSTER, r.getPhysicalId(), "the resource still names the prior cluster");
        assertEquals(PRIOR_CLUSTER, r.getAttributes().get("DBClusterIdentifier"));
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r), "nothing is owed to the cleanup");
        assertFalse(provisioner.rollbackUpdate(r), "there is no replacement to undo");
    }

    @Test
    void rolledBackDbClusterReplacementPutsTheRolesRecordBack() {
        // The replacement records its template's roles; rolling it back to the prior cluster must
        // bring back the prior record too, or the next update removes roles by the wrong list.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        when(rdsService.addRolesToNewDbCluster(any(), any(), anyList())).thenAnswer(invocation -> {
            DbCluster withRoles = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(withRoles).getDbClusterIdentifier();
            return withRoles;
        });
        String priorRecord = "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/prior\"}]";
        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"Engine":"aurora-postgresql","EngineMode":"serverless",
                 "AssociatedRoles":[{"RoleArn":"arn:aws:iam::000000000000:role/replacement"}]}
                """, "us-east-1", PRIOR_CLUSTER,
                Map.of("DBClusterIdentifier", PRIOR_CLUSTER, "__FlociAssociatedRoles", priorRecord));
        assertNotEquals(PRIOR_CLUSTER, r.getPhysicalId());
        assertTrue(r.getAttributes().get("__FlociAssociatedRoles").contains("role/replacement"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(priorRecord, r.getAttributes().get("__FlociAssociatedRoles"));
    }

    @Test
    void theRolesOfAFailedDbInstanceUpdateAreLeftToTheStacksRollback() {
        // The update removes the declared s3Import role, adds a Lambda role, then the next add is
        // refused: the Lambda role comes off again and the s3Import role goes back on.
        String old = "arn:aws:iam::000000000000:role/old";
        String lambda = "arn:aws:iam::000000000000:role/lambda";
        DbInstance onFile = instanceOnFile();
        onFile.setAssociatedRoles(List.of(new DbRoleAssociation(old, "s3Import")));
        when(rdsService.removeRoleFromDbInstance(eq("us-east-1"), eq("mydb"), any(), any())).thenAnswer(call -> {
            onFile.setAssociatedRoles(onFile.getAssociatedRoles().stream()
                    .filter(role -> !role.getRoleArn().equals(call.getArgument(2))).toList());
            return onFile;
        });
        when(rdsService.addRoleToDbInstance(eq("us-east-1"), eq("mydb"), any(), any())).thenAnswer(call -> {
            if ("s3Export".equals(call.getArgument(3))) {
                throw new AwsException("InvalidDBInstanceState", "not available", 400);
            }
            onFile.setAssociatedRoles(Stream.concat(onFile.getAssociatedRoles().stream(),
                    Stream.of(new DbRoleAssociation(call.getArgument(2), call.getArgument(3)))).toList());
            return onFile;
        });

        StackResource r = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","VPCSecurityGroups":["sg-new"],"AssociatedRoles":[
                   {"RoleArn":"arn:aws:iam::000000000000:role/lambda","FeatureName":"Lambda"},
                   {"RoleArn":"arn:aws:iam::000000000000:role/refused","FeatureName":"s3Export"}]}
                """, "us-east-1", "mydb", Map.of("DBInstanceIdentifier", "mydb",
                "__FlociAssociatedRoles", "[{\"RoleArn\":\"" + old + "\",\"FeatureName\":\"s3Import\"}]"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals(List.of(lambda), onFile.getAssociatedRoles().stream().map(DbRoleAssociation::getRoleArn).toList());
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(List.of(old), onFile.getAssociatedRoles().stream().map(DbRoleAssociation::getRoleArn).toList());
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    @Test
    void theSettingsOfAFailedDbInstanceUpdateAreLeftToTheStacksRollback() {
        DbInstance onFile = instanceOnFile();
        StackResource r = failAfterTheModify(onFile, """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUserPassword":"current-Pw-2",
                 "EnableIAMDatabaseAuthentication":true,"VPCSecurityGroups":["sg-new"],"PromotionTier":3}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals("current-Pw-2", onFile.getMasterPassword());
        assertTrue(onFile.isIamDatabaseAuthenticationEnabled());
        assertSavedWithoutPasswords(r);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("previous-Pw-1", onFile.getMasterPassword());
        assertFalse(onFile.isIamDatabaseAuthenticationEnabled());
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aFailedDbInstanceUpdateThatChangedNothingLeavesNothingToUndo() {
        DbInstance onFile = instanceOnFile();
        onFile.setIamDatabaseAuthenticationEnabled(true);
        StackResource r = failAfterTheModify(onFile, """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUserPassword":"previous-Pw-1",
                 "EnableIAMDatabaseAuthentication":true,"PromotionTier":3}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /** Neither goes to what it was before the update, but to what the previous template declares, or it stays. */
    @ParameterizedTest
    @CsvSource({"true, previous-Pw-1, false", "false, current-Pw-2, true"})
    void aRollbackPutsBackTheSignInToAnInstanceThatThePreviousTemplateDeclares(boolean declared, String password,
                                                                               boolean iamAuthentication) {
        DbInstance onFile = instanceOnFile();
        onFile.setMasterPassword("operator-changed");
        StackResource r = changeTheSignIn(declared
                ? "\"MasterUserPassword\":\"previous-Pw-1\",\"EnableIAMDatabaseAuthentication\":false" : "");
        assertEquals("current-Pw-2", onFile.getMasterPassword());
        assertTrue(onFile.isIamDatabaseAuthenticationEnabled());
        assertSavedWithoutPasswords(r);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(password, onFile.getMasterPassword());
        assertEquals(iamAuthentication, onFile.isIamDatabaseAuthenticationEnabled());
    }

    /** The rollback of the update before was skipped, and what undoes that one takes the password it replaced. */
    @Test
    void anUpdateThatIsRefusedBeforeItWritesLeavesWhatUndoesTheOneBefore() {
        DbInstance onFile = instanceOnFile();
        StackResource changed = changeTheSignIn(
                "\"MasterUserPassword\":\"previous-Pw-1\",\"EnableIAMDatabaseAuthentication\":false");

        StackResource refused = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUserPassword":"current-Pw-2",
                 "EnableIAMDatabaseAuthentication":true,"StorageEncrypted":true}
                """, "us-east-1", "mydb", changed.getAttributes());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(changed.getAttributes().get(IN_PLACE_ATTR), refused.getAttributes().get(IN_PLACE_ATTR));
        assertTrue(provisioner.rollbackUpdate(refused));
        assertEquals("previous-Pw-1", onFile.getMasterPassword());
        assertFalse(onFile.isIamDatabaseAuthenticationEnabled());
    }

    /** As for a cluster, a literal password is held in memory alone, so it is not known after a restart. */
    @Test
    void aRollbackOfAnInstanceAfterARestartIsIncompleteWithoutTheFormerPassword() {
        DbInstance onFile = instanceOnFile();
        StackResource r = changeTheSignIn(
                "\"MasterUserPassword\":\"previous-Pw-1\",\"EnableIAMDatabaseAuthentication\":false");
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        saved.put("passwordHeld", UUID.randomUUID().toString());
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(refused.getMessage().contains("mydb still has the master password of the failed update"),
                refused.getMessage());
        assertEquals("current-Pw-2", onFile.getMasterPassword());
        assertFalse(onFile.isIamDatabaseAuthenticationEnabled(), "the rest is back");
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }

    /** The stack gives the reason thrown here, and the first refused role does not keep the rest from going back. */
    @Test
    void aRefusedRoleFailsTheRollbackOfAnInstanceWithItsReasonAfterTheRest() {
        DbInstance onFile = instanceOnFile();
        onFile.setIamDatabaseAuthenticationEnabled(true);
        onFile.setAssociatedRoles(List.of(new DbRoleAssociation("arn:role/added", "s3Import")));
        StackResource r = new StackResource();
        r.setLogicalId("Db");
        r.setResourceType("AWS::RDS::DBInstance");
        r.setPhysicalId("mydb");
        r.getAttributes().put(IN_PLACE_ATTR, """
                {"region":"us-east-1","otherChanges":false,"iamAuthentication":false,
                 "rolesAdded":[{"RoleArn":"arn:role/added","FeatureName":"s3Import"}],
                 "rolesRemoved":[{"RoleArn":"arn:role/a","FeatureName":"Lambda"},
                                 {"RoleArn":"arn:role/b","FeatureName":"s3Export"}]}
                """);
        AwsException refusal = new AwsException("AccessDenied", "not authorized to perform: iam:PassRole", 403);
        AwsException busy = new AwsException("InvalidDBInstanceState", "not available", 400);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:role/a", "Lambda")).thenThrow(refusal);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:role/b", "s3Export")).thenThrow(busy);

        AwsException reason = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertSame(refusal, reason);
        assertEquals(List.of(busy), List.of(reason.getSuppressed()));
        assertFalse(onFile.isIamDatabaseAuthenticationEnabled());
        verify(rdsService).removeRoleFromDbInstance("us-east-1", "mydb", "arn:role/added", "s3Import");
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");

        doReturn(onFile).when(rdsService).addRoleToDbInstance(any(), any(), any(), any());
        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    /** An update of {@code mydb}, whose template had {@code previous}, to another password and IAM authentication. */
    private StackResource changeTheSignIn(String previous) {
        String template = "{\"DBInstanceIdentifier\":\"mydb\",\"Engine\":\"postgres\"%s}";
        StackResource r = provisioner.provision("Db", "AWS::RDS::DBInstance", props(template.formatted(
                        ",\"MasterUserPassword\":\"current-Pw-2\",\"EnableIAMDatabaseAuthentication\":true")), engine(),
                "us-east-1", "000000000000", "my-stack", "mydb", Map.of("DBInstanceIdentifier", "mydb"), event -> { },
                props(template.formatted(previous.isEmpty() ? "" : "," + previous)), null, null, engine());
        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        return r;
    }

    /** A DB instance {@code mydb} on file that a modify gives another master password and IAM authentication. */
    private DbInstance instanceOnFile() {
        DbInstance onFile = new DbInstance();
        onFile.setDbInstanceIdentifier("mydb");
        onFile.setMasterPassword("previous-Pw-1");
        when(rdsService.getDbInstance("mydb", "us-east-1")).thenReturn(onFile);
        when(rdsService.modifyDbInstance(eq("mydb"), any(), any(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class), any(), any(), any(), any())).thenAnswer(call -> {
                    if (call.getArgument(1) != null) {
                        onFile.setMasterPassword(call.getArgument(1));
                    }
                    if (call.getArgument(2) != null) {
                        onFile.setIamDatabaseAuthenticationEnabled(call.getArgument(2));
                    }
                    return onFile;
                });
        return onFile;
    }

    /** An update to {@code json} whose second write, that of the promotion tier, is refused. */
    private StackResource failAfterTheModify(DbInstance onFile, String json) {
        when(rdsService.setInstancePromotionTier("us-east-1", "mydb", 3))
                .thenThrow(new AwsException("InvalidDBInstanceState", "not available", 400));
        return provisionExisting("Db", "AWS::RDS::DBInstance", json, "us-east-1", onFile.getDbInstanceIdentifier(),
                Map.of("DBInstanceIdentifier", "mydb"));
    }

    @Test
    void renamedDbInstanceKeepsItsPredecessorWhenTheNewRolesAreRefused() {
        // The roles go on before the renamed instance's predecessor is deleted, so a refused list
        // costs only the new instance.
        stubCreatedInstance("newdb");
        when(rdsService.addRoleToDbInstance(any(), eq("newdb"), any(), any()))
                .thenThrow(new AwsException("InvalidParameterValue", "feature not supported", 400));

        StackResource r = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"newdb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret",
                 "AssociatedRoles":[{"RoleArn":"arn:aws:iam::000000000000:role/a","FeatureName":"s3Import"}]}
                """, "us-east-1", "olddb", Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).deleteDbInstance("newdb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb");
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
    }

    /** An update in {@code region} that renames the instance {@code olddb} to {@code newdb}; it has not committed. */
    private StackResource renameInstance(String region) {
        return renameInstance(provisioner, region, null, Map.of("DBInstanceIdentifier", "olddb"));
    }

    /** As {@link #renameInstance(String)}, run by {@code dispatcher} under {@code updateReplacePolicy}. */
    private StackResource renameInstance(CfnResourceDispatcher dispatcher, String region, String updateReplacePolicy,
                                         Map<String, String> priorAttributes) {
        stubCreatedInstance("newdb");
        return provisionReplacing(dispatcher, "Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"newdb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, region, "olddb", priorAttributes, updateReplacePolicy);
    }

    /** RdsService has the renamed instance's predecessor on file, with the resource id its snapshot is named for. */
    private DbInstance stubPredecessorOnFile() {
        DbInstance predecessor = dbInstance("olddb");
        when(predecessor.getDbiResourceId()).thenReturn("db-ABCDEF0123456789ABCDEF01");
        when(rdsService.getDbInstance("olddb", "us-east-1")).thenReturn(predecessor);
        return predecessor;
    }

    @Test
    void renamedDbInstanceKeepsItsPredecessorUntilTheUpdateCommitsAndDeletesItInTheStackRegion() {
        StackResource r = renameInstance("eu-west-1");

        assertEquals("newdb", r.getPhysicalId());
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbInstance(any());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("olddb", provisioner.updateCleanupPhysicalId(r));

        assertTrue(provisioner.completeUpdate(r, "eu-west-1").complete());

        verify(rdsService).deleteDbInstance("olddb", "eu-west-1");
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb");
    }

    @Test
    void renamedDbInstanceIsRolledBackToItsPredecessorWithoutASnapshotOfTheNewOne() {
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("olddb", r.getPhysicalId());
        assertEquals("olddb", r.getAttributes().get("DBInstanceIdentifier"));
        verify(rdsService).deleteDbInstance("newdb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance(eq("olddb"), any());
        verify(rdsService, never()).deleteDbInstance("olddb");
        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void renamedDbInstanceUnderRetainIsKeptWhenTheUpdateCommits() {
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Retain");

        provisioner.completeUpdate(r, "us-east-1");

        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbInstance(any());
        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void renamedDbInstanceUnderSnapshotIsSnapshotBeforeItsPredecessorIsDeleted() {
        stubPredecessorOnFile();
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot("olddb-abcdef0123456789abcdef01", "olddb", Map.of(), "us-east-1");
        order.verify(rdsService).deleteDbInstance("olddb", "us-east-1");
    }

    @Test
    void aSnapshotThatCannotBeTakenKeepsTheRenamedInstanceOwedItsDelete() {
        stubPredecessorOnFile();
        doThrow(new AwsException("InvalidDBInstanceState", "Failed to create snapshot", 400))
                .when(rdsService).createDbSnapshot(any(), eq("olddb"), anyMap(), any());
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Snapshot");

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r, "us-east-1");

        assertFalse(cleanup.complete());
        assertEquals("olddb", cleanup.previousPhysicalId());
        assertEquals(1, cleanup.attempts());
        assertTrue(cleanup.failureReason().contains("Failed to create snapshot"));
        verify(rdsService, never()).deleteDbInstance(any(), any());
        assertEquals("olddb", provisioner.updateCleanupPhysicalId(r), "still owed");
    }

    @Test
    void aSnapshotAnEarlierAttemptTookIsReplacedByAFreshOne() {
        stubPredecessorOnFile();
        DbSnapshot earlier = new DbSnapshot();
        earlier.setDbSnapshotIdentifier("olddb-abcdef0123456789abcdef01");
        when(rdsService.describeDbSnapshots(null, "olddb", "us-east-1")).thenReturn(List.of(earlier));
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot("olddb-abcdef0123456789abcdef01-2", "olddb", Map.of(), "us-east-1");
        order.verify(rdsService).deleteDbSnapshot("olddb-abcdef0123456789abcdef01", "us-east-1");
        order.verify(rdsService).deleteDbInstance("olddb", "us-east-1");
    }

    @Test
    void aRenamedClusterMemberUnderSnapshotHasNoSnapshotOfItsOwn() {
        when(stubPredecessorOnFile().getDbClusterIdentifier()).thenReturn("cluster");
        StackResource r = renameInstance("us-east-1");
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService).deleteDbInstance("olddb", "us-east-1");
    }

    @Test
    void aRenamedDbInstanceIsRefusedBeforeItIsMadeWhenItsPredecessorMayNotBeDeleted() {
        StackResource refused = renameInstance(dispatcherAllowing("rds:CreateDBInstance"), "us-east-1", null,
                Map.of("DBInstanceIdentifier", "olddb"));

        assertRefusedFor(refused, "rds:DeleteDBInstance");
        verifyCreateDbInstance(never());
        verify(rdsService, never()).deleteDbInstance(any(), any());

        StackResource allowed = renameInstance(dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance"),
                "us-east-1", null, Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verifyCreateDbInstance(times(1));
    }

    @Test
    void aRenamedDbInstanceUnderRetainIsAskedNothingForItsPredecessor() {
        StackResource kept = renameInstance(dispatcherAllowing("rds:CreateDBInstance"), "us-east-1", "Retain",
                Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_COMPLETE", kept.getStatus(), kept.getStatusReason());
        verifyCreateDbInstance(times(1));
    }

    @Test
    void aRenamedDbInstanceUnderSnapshotIsRefusedBeforeItIsMadeWhenNobodyMaySnapshotIt() {
        stubPredecessorOnFile();

        StackResource refused = renameInstance(dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance"),
                "us-east-1", "Snapshot", Map.of("DBInstanceIdentifier", "olddb"));

        assertRefusedFor(refused, "rds:CreateDBSnapshot");
        verifyCreateDbInstance(never());
        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());

        StackResource allowed = renameInstance(
                dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance", "rds:CreateDBSnapshot"),
                "us-east-1", "Snapshot", Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verifyCreateDbInstance(times(1));
    }

    @Test
    void aRenamedClusterMemberUnderSnapshotIsNotAskedForASnapshot() {
        when(stubPredecessorOnFile().getDbClusterIdentifier()).thenReturn("cluster");

        StackResource member = renameInstance(dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance"),
                "us-east-1", "Snapshot", Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_COMPLETE", member.getStatus(), member.getStatusReason());
    }

    /** Undoing the update deletes the replacement and never snapshots it, so the snapshot is asked once, up front. */
    @Test
    void undoingARenamedInstanceDoesNotAskForTheSnapshotItNeverTakes() {
        stubPredecessorOnFile();
        StackResource renamed = renameInstance(
                dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance", "rds:CreateDBSnapshot"),
                "us-east-1", "Snapshot", Map.of("DBInstanceIdentifier", "olddb"));
        assertEquals("CREATE_COMPLETE", renamed.getStatus(), renamed.getStatusReason());

        assertTrue(dispatcherAllowing("rds:CreateDBInstance", "rds:DeleteDBInstance")
                .rollbackUpdate(renamed, "us-east-1", event -> { }));

        assertEquals("olddb", renamed.getPhysicalId());
        verify(rdsService).deleteDbInstance("newdb", "us-east-1");
        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::RDS::DBSubnetGroup, rds:CreateDBSubnetGroup, rds:DeleteDBSubnetGroup",
            "AWS::RDS::DBParameterGroup, rds:CreateDBParameterGroup, rds:DeleteDBParameterGroup",
            "AWS::RDS::DBClusterParameterGroup, rds:CreateDBClusterParameterGroup, rds:DeleteDBClusterParameterGroup"})
    void aRenamedGroupIsRefusedBeforeItIsMadeWhenItsPredecessorMayNotBeDeleted(String type, String create,
                                                                                 String delete) {
        StackResource refused = renameGroup(dispatcherAllowing(create), type, "us-east-1", null);

        assertRefusedFor(refused, delete);
        verifyGroupDeleted(type, "old-group", "us-east-1", never());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any(), anyMap());
        verify(rdsService, never()).createDbParameterGroup(any(), any(), any(), anyMap(), any());
        verify(rdsService, never()).createDbClusterParameterGroup(any(), any(), any(), anyMap(), any());

        StackResource allowed = renameGroup(dispatcherAllowing(create, delete), type, "us-east-1", null);

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        StackResource kept = renameGroup(dispatcherAllowing(create), type, "us-east-1", "Retain");
        assertEquals("CREATE_COMPLETE", kept.getStatus(), kept.getStatusReason());
    }

    @Test
    void aDisplacedInstanceWhoseTemplateKeptItsBackupsIsDeletedKeepingThem() {
        StackResource r = renameInstance(provisioner, "us-east-1", null, Map.of("DBInstanceIdentifier", "olddb",
                "__FlociDbInstanceDeleteAutomatedBackups", "false"));

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        verify(rdsService).deleteDbInstance("olddb", "us-east-1", false);
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb");
    }

    @Test
    void aDisplacedInstanceThatKeptItsBackupsKeepsThemThroughARetryAndASnapshot() {
        stubPredecessorOnFile();
        doThrow(new AwsException("InvalidDBInstanceState", "busy", 400))
                .when(rdsService).deleteDbInstance("olddb", "us-east-1", false);
        StackResource r = renameInstance(provisioner, "us-east-1", "Snapshot", Map.of("DBInstanceIdentifier", "olddb",
                "__FlociDbInstanceDeleteAutomatedBackups", "false"));

        assertFalse(provisioner.completeUpdate(r, "us-east-1").complete());

        doNothing().when(rdsService).deleteDbInstance("olddb", "us-east-1", false);
        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        verify(rdsService, times(2)).deleteDbInstance("olddb", "us-east-1", false);
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
    }

    /** The template that made the displaced instance said so, not the one that replaces it. */
    @Test
    void aDisplacedInstanceTakesItsBackupsWithItWhenOnlyItsReplacementKeepsThem() {
        stubCreatedInstance("newdb");
        StackResource r = provisionReplacing(provisioner, "Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"newdb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","DeleteAutomatedBackups":false}
                """, "us-east-1", "olddb", Map.of("DBInstanceIdentifier", "olddb"), null);

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        verify(rdsService).deleteDbInstance("olddb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1", false);
    }

    @Test
    void failedLaterUpdateRollsBackDbClusterReplacementToThePriorCluster() {
        // A later resource failing the stack update rolls the replacement back: the resource names
        // the prior cluster again, with the attributes it had, and only the replacement is deleted.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineMode":"serverless"}
                """);
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(PRIOR_CLUSTER, r.getPhysicalId());
        assertEquals(PRIOR_CLUSTER, r.getAttributes().get("DBClusterIdentifier"));
        assertEquals("prior.rds.local", r.getAttributes().get("Endpoint.Address"));
        verify(rdsService).deleteDbCluster(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void dbClusterCleanupKeepsThePriorClusterOwedWhileInstancesAreStillAttached() {
        // RDS refuses to delete a cluster with members. The replacement stands regardless; the
        // prior cluster stays owed a delete for the engine's retries, the next committed update
        // or the stack delete, instead of the replacement being blocked on it.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        doThrow(new AwsException("InvalidDBClusterStateFault",
                "DB cluster " + PRIOR_CLUSTER + " still has DB instances.", 400))
                .when(rdsService).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineMode":"serverless"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertNotEquals(PRIOR_CLUSTER, r.getPhysicalId());
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r, "us-east-1");
        assertTrue(cleanup.applicable());
        assertFalse(cleanup.complete());
        assertEquals(PRIOR_CLUSTER, cleanup.previousPhysicalId());
        assertEquals(1, cleanup.attempts());
        assertTrue(cleanup.failureReason().contains("still has DB instances"));
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r), "still owed");
    }

    @Test
    void replacementCleanupTreatsAnAlreadyGoneClusterOrInstanceAsDeleted() {
        doThrow(new AwsException("DBClusterNotFoundFault", "DB cluster gone not found.", 404))
                .when(rdsService).deleteDbCluster("gone", "us-east-1");
        doThrow(new AwsException("DBInstanceNotFound", "DB instance gone not found.", 404))
                .when(rdsService).deleteDbInstance("gone", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::RDS::DBCluster", "gone", "us-east-1"));
        assertDoesNotThrow(() -> provisioner.delete("AWS::RDS::DBInstance", "gone", "us-east-1"));
        verify(rdsService).deleteDbCluster("gone", "us-east-1");
        verify(rdsService).deleteDbInstance("gone", "us-east-1");
    }

    @Test
    void customNamedDbClusterRefusesCreateOnlyPropertyChangeAndKeepsTheCluster() {
        // A cluster the template names explicitly has no distinct physical id to move to, which is
        // the update CloudFormation refuses for a custom-named resource.
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn("provisioned");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"serverless"}
                """, "mycluster");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mycluster and update the stack again."));
        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
    }

    private StackResource renameCluster(CfnResourceDispatcher dispatcher, String updateReplacePolicy,
                                        Map<String, String> priorAttributes) {
        createDbClusterEchoesRequestedId();
        return provisionReplacing(dispatcher, "Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"newcluster","Engine":"aurora-postgresql"}
                """, "us-east-1", "oldcluster", priorAttributes, updateReplacePolicy);
    }

    /** RdsService has the renamed cluster's predecessor on file, with the resource id its snapshot is named for. */
    private void stubPredecessorClusterOnFile() {
        DbCluster predecessor = mock(DbCluster.class);
        when(predecessor.getDbClusterResourceId()).thenReturn("cluster-ABCDEF0123456789ABCDEF01");
        when(rdsService.getDbCluster("oldcluster", "us-east-1")).thenReturn(predecessor);
    }

    @Test
    void aRenamedDbClusterUnderSnapshotIsSnapshotBeforeItsPredecessorIsDeleted() {
        stubPredecessorClusterOnFile();
        StackResource r = renameCluster(provisioner, "Snapshot", Map.of());
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbClusterSnapshot(
                "oldcluster-abcdef0123456789abcdef01", "oldcluster", Map.of(), "us-east-1");
        order.verify(rdsService).deleteDbCluster("oldcluster", "us-east-1");
    }

    @Test
    void aDbClusterSnapshotThatCannotBeTakenKeepsTheRenamedClusterOwedItsDelete() {
        stubPredecessorClusterOnFile();
        doThrow(new AwsException("InvalidDBClusterStateFault", "Failed to create snapshot", 400))
                .when(rdsService).createDbClusterSnapshot(any(), eq("oldcluster"), anyMap(), any());
        StackResource r = renameCluster(provisioner, "Snapshot", Map.of());
        r.setUpdateReplacePolicy("Snapshot");

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r, "us-east-1");

        assertFalse(cleanup.complete());
        assertTrue(cleanup.failureReason().contains("Failed to create snapshot"));
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertEquals("oldcluster", provisioner.updateCleanupPhysicalId(r), "still owed");
    }

    @Test
    void aDbClusterSnapshotAnEarlierAttemptTookIsReplacedByAFreshOne() {
        stubPredecessorClusterOnFile();
        DbClusterSnapshot earlier = new DbClusterSnapshot();
        earlier.setDbClusterSnapshotIdentifier("oldcluster-abcdef0123456789abcdef01");
        when(rdsService.describeDbClusterSnapshots(null, "oldcluster", null, "us-east-1"))
                .thenReturn(List.of(earlier));
        StackResource r = renameCluster(provisioner, "Snapshot", Map.of());
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbClusterSnapshot(
                "oldcluster-abcdef0123456789abcdef01-2", "oldcluster", Map.of(), "us-east-1");
        order.verify(rdsService).deleteDbClusterSnapshot("oldcluster-abcdef0123456789abcdef01", "us-east-1");
        order.verify(rdsService).deleteDbCluster("oldcluster", "us-east-1");
    }

    @Test
    void aRenamedDbClusterIsRefusedBeforeItIsMadeWhenNobodyMayDeleteOrSnapshotItsPredecessor() {
        stubPredecessorClusterOnFile();

        StackResource noDelete = renameCluster(dispatcherAllowing("rds:CreateDBCluster"), "Delete", Map.of());
        assertRefusedFor(noDelete, "rds:DeleteDBCluster");

        StackResource noSnapshot = renameCluster(
                dispatcherAllowing("rds:CreateDBCluster", "rds:DeleteDBCluster"), "Snapshot", Map.of());
        assertRefusedFor(noSnapshot, "rds:CreateDBClusterSnapshot");

        StackResource retained = renameCluster(dispatcherAllowing("rds:CreateDBCluster"), "Retain", Map.of());
        assertEquals("CREATE_COMPLETE", retained.getStatus(), retained.getStatusReason());
        StackResource allowed = renameCluster(dispatcherAllowing(
                "rds:CreateDBCluster", "rds:DeleteDBCluster", "rds:CreateDBClusterSnapshot"), "Snapshot", Map.of());
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void undoingARenamedDbClusterDoesNotAskForTheSnapshotItNeverTakes() {
        stubPredecessorClusterOnFile();
        StackResource renamed = renameCluster(dispatcherAllowing(
                "rds:CreateDBCluster", "rds:DeleteDBCluster", "rds:CreateDBClusterSnapshot"), "Snapshot", Map.of());
        assertEquals("CREATE_COMPLETE", renamed.getStatus(), renamed.getStatusReason());

        provisioner.rollbackUpdate(renamed, "us-east-1", event -> { });

        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void aDisplacedDbClusterThatKeptItsBackupsKeepsThemThroughARetryAndASnapshot() {
        stubPredecessorClusterOnFile();
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).deleteDbCluster("oldcluster", "us-east-1", false);
        StackResource r = renameCluster(provisioner, "Snapshot",
                Map.of("__FlociDbClusterDeleteAutomatedBackups", "false"));
        r.setUpdateReplacePolicy("Snapshot");

        assertFalse(provisioner.completeUpdate(r, "us-east-1").complete());

        doNothing().when(rdsService).deleteDbCluster("oldcluster", "us-east-1", false);
        assertTrue(provisioner.completeUpdate(r, "us-east-1").complete());

        verify(rdsService, times(2)).deleteDbCluster("oldcluster", "us-east-1", false);
        verify(rdsService, never()).deleteDbCluster("oldcluster", "us-east-1");
    }

    @Test
    void renamedDbClusterIsCreatedFirstAndThePriorOneDeletedOnlyAfterCommit() {
        // DBClusterIdentifier is createOnly too: a rename is the same replacement lifecycle, not an
        // eager delete of the prior cluster right after the create.
        createDbClusterEchoesRequestedId();

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"renamed","Engine":"aurora-postgresql"}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("renamed", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("mycluster", provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r, "us-east-1");
        verify(rdsService).deleteDbCluster("mycluster", "us-east-1");
    }

    @Test
    void updateStackKeepsExistingDbClusterWhenCreateOnlyPropertiesUnchanged() {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn("serverless");
        when(existing.isStorageEncrypted()).thenReturn(true);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUserPassword":"rotated",
                 "EngineMode":"serverless","StorageEncrypted":true}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
        verify(rdsService).modifyDbCluster("mycluster", "rotated", null, null, null, null, null, null, null, false, false, "us-east-1", null);
    }

    @Test
    void updateStackTreatsMissingEngineModeAsProvisionedInsteadOfReplacing() {
        // A cluster persisted before EngineMode was tracked reports no mode; a template that names
        // the RDS default explicitly describes the same cluster and must not replace it.
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn(null);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"provisioned","StorageEncrypted":false}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService).modifyDbCluster("mycluster", null, null, null, null, null, null, null, null, false, false, "us-east-1", null);
    }

    // ── the remaining createOnlyProperties of AWS::RDS::DBCluster ──

    private static final String CREATE_ONLY_ATTR = "__FlociDbClusterCreateOnly";
    private static final String CREATE_ONLY_PRIOR_ATTR = "__FlociDbClusterCreateOnlyPrior";

    /**
     * A CreateStack of the template, leaving the cluster on file under a generated physical id
     * and the resource carrying the createOnly record the next update compares against.
     */
    private StackResource createUnnamedCluster(String json) {
        createDbClusterEchoesRequestedId();
        StackResource created = provision("Cluster", "AWS::RDS::DBCluster", json);
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        String id = created.getPhysicalId();
        DbCluster existing = mock(DbCluster.class);
        when(existing.getDbClusterIdentifier()).thenReturn(id);
        when(rdsService.getDbCluster(any(), any())).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn(id);
        when(rdsService.modifyDbCluster(eq(created.getPhysicalId()), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);
        return created;
    }

    private StackResource updateCluster(StackResource committed, String json) {
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1",
                committed.getPhysicalId(), committed.getAttributes());
    }

    /** A template with {@code Engine} and one more property, quoted unless it is a boolean. */
    private static String clusterTemplate(String property, String value) {
        String literal = "true".equals(value) || "false".equals(value) ? value : "\"" + value + "\"";
        return "{\"Engine\":\"aurora-postgresql\",\"" + property + "\":" + literal + "}";
    }

    @Test
    void updateStackReplacesDbClusterWhenDatabaseNameChanges() {
        // DatabaseName is createOnly and the cluster on file records it, so the change is read
        // from the cluster like EngineMode and StorageEncrypted.
        DbCluster existing = priorUnnamedCluster("provisioned", false);
        when(existing.getDatabaseName()).thenReturn("appdb");
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","DatabaseName":"reports"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null, null, null,
                "reports", false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false, Map.of(), null, null);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
    }

    @ParameterizedTest
    @CsvSource({
            "KmsKeyId, alias/aws/rds, arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555",
            "DBSubnetGroupName, private-subnets, public-subnets",
            "DBSystemId, rdsCustomOracle, rdsCustomOracle2",
            "PubliclyAccessible, false, true",
            "ClusterScalabilityType, standard, limitless",
            "SourceRegion, us-west-2, eu-west-1",
            "RestoreType, full-copy, copy-on-write",
            "RestoreToTime, 2026-01-01T00:00:00Z, 2026-02-01T00:00:00Z",
            "UseLatestRestorableTime, false, true"
    })
    void updateStackReplacesDbClusterWhenARecordedCreateOnlyPropertyChanges(
            String property, String before, String after) {
        // Nothing on the cluster on file records these, so the change is read against what the
        // template said when the cluster was created: the same replacement lifecycle as EngineMode,
        // with the prior cluster owed a delete only after the update commits.
        StackResource created = createUnnamedCluster(clusterTemplate(property, before));
        String prior = created.getPhysicalId();
        assertTrue(created.getAttributes().get(CREATE_ONLY_ATTR).contains("\"" + property + "\""));
        assertFalse(created.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR),
                "a create has no record to roll back to");

        StackResource r = updateCluster(created, clusterTemplate(property, after));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertTrue(r.getAttributes().get(CREATE_ONLY_ATTR).contains(after));
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r, "us-east-1");
        assertTrue(cleanup.complete());
        verify(rdsService).deleteDbCluster(prior, "us-east-1");
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR),
                "the committed update drops the record it replaced");
    }

    @ParameterizedTest
    @CsvSource({
            "SnapshotIdentifier, nightly-1, nightly-2, restoreDbClusterFromSnapshot",
            "SourceDBClusterIdentifier, source-a, source-b, restoreDbClusterToPointInTime",
            "SourceDbClusterResourceId, cluster-AAAA, cluster-BBBB, restoreDbClusterToPointInTime"
    })
    void aClusterIsMadeFromTheDataTheTemplateNamesAndReplacedForOtherData(String property, String before,
                                                                          String after, String restore) {
        restoredClustersAreChanged();
        StackResource created = createUnnamedCluster(clusterTemplate(property, before));
        DbCluster restored = rdsService.getDbCluster(created.getPhysicalId(), "us-east-1");
        when(restored.getDatabaseName()).thenReturn("orders");
        when(restored.getEngineMode()).thenReturn("serverless");
        when(restored.isStorageEncrypted()).thenReturn(true);

        StackResource kept = updateCluster(created, clusterTemplate(property, before));
        assertEquals(created.getPhysicalId(), kept.getPhysicalId(), "what the source gave it is no change");
        StackResource replaced = updateCluster(kept, clusterTemplate(property, after));

        assertEquals("CREATE_COMPLETE", replaced.getStatus(), replaced.getStatusReason());
        assertNotEquals(created.getPhysicalId(), replaced.getPhysicalId());
        assertEquals(created.getPhysicalId(), provisioner.updateCleanupPhysicalId(replaced));
        assertEquals(List.of(created.getPhysicalId(), replaced.getPhysicalId()),
                calls(restore).map(call -> call.getArgument(0)).toList());
        assertEquals(0, calls("createDbCluster").count());
        assertEquals(0, calls("deleteDbCluster").count());
    }

    /** The order of AWS's handler: a source cluster is looked at before a snapshot. */
    @Test
    void aSourceClusterGoesBeforeASnapshot() {
        restoredClustersAreChanged();

        createUnnamedCluster("""
                {"Engine":"aurora-postgresql","SnapshotIdentifier":"nightly","SourceDBClusterIdentifier":"source",
                 "UseLatestRestorableTime":true,"RestoreToTime":"2026-01-01T00:00:00Z"}
                """);

        Invocation copy = calls("restoreDbClusterToPointInTime").findFirst().orElseThrow();
        assertEquals("source", copy.getArgument(1));
        assertNull(copy.getArgument(4), "the time is sent only where it is not the latest one");
        assertEquals(true, copy.getArgument(5));
        assertEquals(0, calls("restoreDbClusterFromSnapshot").count());
    }

    @Test
    void theRightToRestoreAClusterIsNoneToChangeIt() {
        restoredClustersAreChanged();
        String template = clusterTemplate("SnapshotIdentifier", "nightly");

        provisioner = dispatcherAllowing("rds:RestoreDBClusterFromSnapshot");
        assertRefusedFor(provision("Cluster", "AWS::RDS::DBCluster", template), "rds:ModifyDBCluster");
        provisioner = dispatcherAllowing("rds:CreateDBCluster", "rds:ModifyDBCluster");
        assertRefusedFor(provision("Cluster", "AWS::RDS::DBCluster", template), "rds:RestoreDBClusterFromSnapshot");
        assertEquals(0, calls("restoreDbClusterFromSnapshot").count());

        provisioner = dispatcherAllowing("rds:RestoreDBClusterFromSnapshot", "rds:ModifyDBCluster");
        createUnnamedCluster(template);
    }

    /** The cluster is then made empty, which the right to copy one is none to do. */
    @Test
    void aClusterWhoseSourceIsNotCopiedNeedsTheRightToCreateOne() {
        String template = """
                {"Engine":"aurora-mysql","SourceDBClusterIdentifier":"source","UseLatestRestorableTime":true}
                """;

        provisioner = dispatcherAllowing("rds:RestoreDBClusterToPointInTime", "rds:RestoreDBClusterFromSnapshot");
        assertRefusedFor(provision("Cluster", "AWS::RDS::DBCluster", template), "rds:CreateDBCluster");
        assertEquals(0, calls("createDbCluster").count());

        provisioner = dispatcherAllowing("rds:CreateDBCluster");
        createUnnamedCluster(template);
    }

    @Test
    void aRestoredClusterThatCannotBeChangedIsDeleted() {
        restoredClustersAreChanged();
        when(rdsService.modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(),
                anyBoolean(), any(), any())).thenThrow(new AwsException("InvalidParameterValue", "no", 400));

        StackResource refused = provision("Cluster", "AWS::RDS::DBCluster",
                clusterTemplate("SnapshotIdentifier", "nightly"));

        assertEquals("CREATE_FAILED", refused.getStatus());
        String restored = calls("restoreDbClusterFromSnapshot").findFirst().orElseThrow().getArgument(0);
        verify(rdsService).deleteDbCluster(restored, "us-east-1");
    }

    private void restoredClustersAreChanged() {
        when(rdsService.modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(),
                anyBoolean(), any(), any())).thenAnswer(invocation -> {
                    DbCluster changed = mock(DbCluster.class);
                    doReturn(invocation.getArgument(0)).when(changed).getDbClusterIdentifier();
                    return changed;
                });
    }

    private Stream<Invocation> calls(String method) {
        return mockingDetails(rdsService).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals(method));
    }

    @Test
    void updateStackKeepsDbClusterWhenRecordedCreateOnlyPropertiesUnchanged() {
        // The same values, a boolean with a fixed default omitted instead of written as false, and
        // a changed mutable property describe the same cluster: it is modified in place and the
        // record stands.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds","UseLatestRestorableTime":false,
                 "DBSubnetGroupName":"private-subnets","MasterUserPassword":"secret"}
                """);
        String record = created.getAttributes().get(CREATE_ONLY_ATTR);

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds",
                 "DBSubnetGroupName":"private-subnets","MasterUserPassword":"rotated"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(created.getPhysicalId(), r.getPhysicalId());
        verify(rdsService).modifyDbCluster(created.getPhysicalId(), "rotated", null, null, null, null, null, null, null, false, false, "us-east-1", null);
        verify(rdsService, times(1)).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
        assertEquals(record, r.getAttributes().get(CREATE_ONLY_ATTR));
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void updateStackReplacesDbClusterWhenPubliclyAccessibleIsSpelledOutAfterBeingOmitted(String value) {
        // PubliclyAccessible has no fixed default: AWS makes an omitted one true or false depending
        // on the subnet group, so a cluster created without it may well be public, and a template
        // that later writes either value is a change CloudFormation replaces on. Absent stays
        // absent in the record rather than being read as false.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        String prior = created.getPhysicalId();
        assertFalse(created.getAttributes().get(CREATE_ONLY_ATTR).contains("PubliclyAccessible"));

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "PubliclyAccessible":%s}
                """.formatted(value));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        assertTrue(r.getAttributes().get(CREATE_ONLY_ATTR).contains("\"PubliclyAccessible\":\"" + value + "\""));

        // And the other way round: dropping it again is a change too.
        provisioner.completeUpdate(r, "us-east-1");
        StackResource dropped = updateCluster(r, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        assertEquals("CREATE_COMPLETE", dropped.getStatus(), dropped.getStatusReason());
        assertNotEquals(r.getPhysicalId(), dropped.getPhysicalId());
    }

    @Test
    void updateStackRecordsCreateOnlyPropertiesOfAClusterProvisionedBeforeTheyWereTracked() {
        // A resource from before the record existed says nothing about what its cluster was
        // created with, so the first update keeps the cluster and records the template; the update
        // after that is compared against the record.
        priorUnnamedCluster("provisioned", false);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn(PRIOR_CLUSTER);
        when(rdsService.modifyDbCluster(eq(PRIOR_CLUSTER), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);

        StackResource first = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds"}
                """);

        assertEquals("CREATE_COMPLETE", first.getStatus(), first.getStatusReason());
        assertEquals(PRIOR_CLUSTER, first.getPhysicalId());
        verify(rdsService).modifyDbCluster(PRIOR_CLUSTER, null, null, null, null, null, null, null, null, false, false, "us-east-1", null);
        assertTrue(first.getAttributes().get(CREATE_ONLY_ATTR).contains("alias/aws/rds"));
        assertEquals("", first.getAttributes().get(CREATE_ONLY_PRIOR_ATTR),
                "a rollback of this update drops the record again");
        provisioner.clearUpdate(first);
        assertFalse(first.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));

        createDbClusterEchoesRequestedId();
        StackResource second = updateCluster(first, """
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/other"}
                """);

        assertEquals("CREATE_COMPLETE", second.getStatus(), second.getStatusReason());
        assertNotEquals(PRIOR_CLUSTER, second.getPhysicalId());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(second));
    }

    @Test
    void failedLaterUpdateRollsBackTheCreateOnlyRecordWithTheDbCluster() {
        // The record follows the cluster: rolled back to the prior cluster, the resource compares
        // the next template against what that cluster was created with, not the replacement.
        StackResource created = createUnnamedCluster(clusterTemplate("KmsKeyId", "alias/aws/rds"));
        String prior = created.getPhysicalId();
        String priorRecord = created.getAttributes().get(CREATE_ONLY_ATTR);
        StackResource r = updateCluster(created, clusterTemplate("KmsKeyId", "alias/other"));
        String replacement = r.getPhysicalId();
        assertNotEquals(prior, replacement);
        assertEquals(priorRecord, r.getAttributes().get(CREATE_ONLY_PRIOR_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(prior, r.getPhysicalId());
        assertEquals(priorRecord, r.getAttributes().get(CREATE_ONLY_ATTR));
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));
        verify(rdsService).deleteDbCluster(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(prior, "us-east-1");

        StackResource again = updateCluster(r, clusterTemplate("KmsKeyId", "alias/aws/rds"));

        assertEquals("CREATE_COMPLETE", again.getStatus(), again.getStatusReason());
        assertEquals(prior, again.getPhysicalId(), "the rolled-back template describes the prior cluster");
        verify(rdsService).modifyDbCluster(prior, null, null, null, null, null, null, null, null, false, false, "us-east-1", null);
        verify(rdsService, times(2)).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
    }

    @Test
    void customNamedDbClusterRefusesRecordedCreateOnlyPropertyChange() {
        createDbClusterEchoesRequestedId();
        StackResource created = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds"}
                """);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(mock(DbCluster.class));

        StackResource r = updateCluster(created, """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","KmsKeyId":"alias/other"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mycluster and update the stack again."));
        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
    }

    // ── VPCSecurityGroups and StorageEncrypted of AWS::RDS::DBInstance ──

    private static final String ENCRYPTION_ATTR = "__FlociDbInstanceStorageEncrypted";
    private static final String KMS_KEY_ATTR = "__FlociDbInstanceKmsKeyId";
    private static final String IN_PLACE_ATTR = "__FlociDbInstancePriorInPlaceUpdate";
    private static final String PLAIN = "{\"Engine\":\"postgres\"}";
    private static final String SG_FIRST = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-first\"]}";
    private static final String SG_SECOND = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-second\"]}";
    private static final String MOVED_TO_SG_SECOND =
            "{\"Engine\":\"postgres\",\"DBSubnetGroupName\":\"app-subnets\",\"VPCSecurityGroups\":[\"sg-second\"]}";
    private static final String ENCRYPTED = "{\"Engine\":\"postgres\",\"StorageEncrypted\":true}";
    private static final String MEMBER = "{\"Engine\":\"aurora-postgresql\",\"DBClusterIdentifier\":\"cluster\"";
    private static final String MEMBER_ON_PARAMETER = MEMBER + ",\"VPCSecurityGroups\":[{\"Ref\":\"Value\"}]}";
    private static final String ENCRYPTED_BY_PARAMETER =
            "{\"Engine\":\"postgres\",\"StorageEncrypted\":{\"Ref\":\"Value\"}}";

    /** The tags each {@code createDbInstance} call made by {@link #createInstance} was given, in order. */
    private final List<Map<String, String>> createdTags = new ArrayList<>();

    /** What one {@code createDbInstance} call asked for, of what these tests read. */
    private record CreateRequest(String id, List<String> groups, DbInstanceSettings settings) { }

    /**
     * A DB instance a CreateStack of {@code template} left on file as {@code onFile}, and every
     * {@code createDbInstance} call made since, that one first.
     */
    private record Created(StackResource resource, String id, String template, DbInstance onFile,
                           List<CreateRequest> requests) {

        /** This instance as an UpdateStack to {@code json} left it, {@code updated}, still under the created id. */
        Created updatedBy(StackResource updated, String json) {
            return new Created(updated, id, json, onFile, requests);
        }
    }

    /**
     * A CreateStack of the unnamed instance {@code json}. RdsService then has it on file with
     * {@code groupsOnFile}, and modifies it in place without changing anything else.
     */
    private Created createInstance(String json, String... groupsOnFile) {
        List<CreateRequest> requests = new ArrayList<>();
        stubCreateDbInstance(invocation -> {
            requests.add(new CreateRequest(invocation.getArgument(0), invocation.getArgument(17),
                    invocation.getArgument(21)));
            createdTags.add(invocation.getArgument(16));
            return dbInstance(invocation.getArgument(0));
        });
        StackResource created = provision("Db", "AWS::RDS::DBInstance", json);
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        DbInstance onFile = stubInstanceOnFile(created.getPhysicalId());
        when(onFile.getVpcSecurityGroupIds()).thenReturn(List.of(groupsOnFile));
        return new Created(created, created.getPhysicalId(), json, onFile, requests);
    }

    /** An UpdateStack from the template the instance was created with to {@code json}. */
    private StackResource updateInstance(Created created, String json) {
        return updateInstance(created, json, engine());
    }

    /**
     * As {@link #updateInstance(Created, String)}, with {@code json} resolved by {@code current}; the
     * previous template still resolves with {@link #engine()}, as the stack was deployed.
     */
    /** The update with the changes the engine finds, which are those of the values and not of the text. */
    private StackResource updateInstance(Created created, String json, CloudFormationTemplateEngine current) {
        JsonNode before = props(created.template());
        JsonNode now = props(json);
        PropertyChanges changes = PropertyChanges.between("AWS::RDS::DBInstance", true, before, now,
                engine().resolveNodeOmittingNoValue(before), current.resolveNodeOmittingNoValue(now));
        return provisioner.provision("Db", "AWS::RDS::DBInstance", now, current, "us-east-1",
                "000000000000", "my-stack", created.id(), created.resource().getAttributes(), event -> { },
                before, changes, null, engine());
    }

    /**
     * An instance created from {@code template} with the stack parameter {@code Value} at
     * {@code before}, then updated to {@code updated} with it at {@code after}; the previous template
     * still resolves with {@code before}. The result is the updated resource under the created id.
     */
    private Created updateThroughParameter(String template, String updated, String before, String after,
                                           String... groupsOnFile) {
        return updateThroughParameter(template, updated, before, after, created -> { }, groupsOnFile);
    }

    /** As above, with {@code beforeUpdate} given the created instance first. */
    private Created updateThroughParameter(String template, String updated, String before, String after,
                                           Consumer<Created> beforeUpdate, String... groupsOnFile) {
        parameters = Map.of("Value", before);
        Created created = createInstance(template, groupsOnFile);
        beforeUpdate.accept(created);
        return created.updatedBy(updateInstance(created, updated, engine(Map.of("Value", after))), updated);
    }

    /** An instance created on {@code sg-first}, then updated to {@code json}; it is kept, under the same id. */
    private StackResource updateFromFirstGroup(String json) {
        return updateFromFirstGroup(json, created -> { });
    }

    /** As {@link #updateFromFirstGroup(String)}, with {@code beforeUpdate} given the created instance first. */
    private StackResource updateFromFirstGroup(String json, Consumer<Created> beforeUpdate) {
        Created created = createInstance(SG_FIRST, "sg-first");
        beforeUpdate.accept(created);
        return updateInstance(created, json);
    }

    /** An instance created encrypted, then replaced by an update that drops StorageEncrypted. */
    private Created replaceEncryptedInstance() {
        Created created = createInstance(ENCRYPTED);
        StackResource replaced = updateInstance(created, PLAIN);
        assertNotEquals(created.id(), replaced.getPhysicalId());
        return created.updatedBy(replaced, PLAIN);
    }

    /** Makes {@code groupIds} the default groups of whatever VPC an update leaves the instance in. */
    private void vpcDefaultGroups(List<String> groupIds) {
        when(rdsService.defaultVpcSecurityGroupIds(eq("us-east-1"), any(), any())).thenReturn(groupIds);
    }

    /** Asserts the update neither modified the instance nor changed its VPC security groups. */
    private void assertInstanceUntouched() {
        assertEquals(0, modifyCalls());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    /** How many times the provisioner asked RdsService to modify an instance, whatever the arguments. */
    private long modifyCalls() {
        return Mockito.mockingDetails(rdsService).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("modifyDbInstance"))
                .count();
    }

    @Test
    void aDbInstanceIsCreatedWithItsVpcSecurityGroupsAndStorageEncrypted() {
        Created created = createInstance("""
                {"Engine":"postgres","VPCSecurityGroups":["sg-first","sg-second"],"StorageEncrypted":true}
                """);

        assertEquals(List.of(new CreateRequest(created.id(), List.of("sg-first", "sg-second"),
                new DbInstanceSettings(true, null, null, null, null, null))), created.requests());
        assertEquals("true", created.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aMalformedStorageEncryptedFailsInsteadOfLeavingTheInstanceUnencrypted() {
        stubCreateDbInstance(mock(DbInstance.class));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"Engine":"postgres","StorageEncrypted":"yes"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("StorageEncrypted must be true or false"), r.getStatusReason());
    }

    /** Every group the previous template declares comes back, however many, and none that was set outside of it. */
    @ParameterizedTest
    @ValueSource(strings = {"sg-first", "sg-first,sg-other"})
    void anUpdateMovesTheInstanceToTheNewGroupsLastAndARollbackPutsTheOldOnesBack(String declared) {
        String[] before = declared.split(",");
        StackResource r = updateInstance(createInstance("{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\""
                + String.join("\",\"", before) + "\"]}", "sg-outside"), SG_SECOND);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).requireVpcSecurityGroupsFit("us-east-1", r.getPhysicalId(), null, List.of("sg-second"));
        order.verify(rdsService).modifyDbInstance(eq(r.getPhysicalId()), any(), any(), any(), any(), any(), any(), any(), any(DbInstanceSettings.class), any(), any(), any(), any());
        order.verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-second"));

        assertTrue(provisioner.rollbackUpdate(r), "the groups were all the update changed");

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of(before));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    /** As an update that drops the groups does, and as there, the groups stay where the VPC has no default one. */
    @ParameterizedTest
    @ValueSource(strings = {"sg-default", ""})
    void aRollbackPutsAnInstanceWhoseTemplateHadNoGroupsOnItsVpcsDefaultGroup(String defaultGroup) {
        List<String> defaultGroups = defaultGroup.isEmpty() ? List.of() : List.of(defaultGroup);
        vpcDefaultGroups(defaultGroups);
        StackResource r = updateInstance(createInstance(PLAIN, "sg-outside"), SG_SECOND);
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService, times(defaultGroups.size())).setDbInstanceVpcSecurityGroups(any(), any(), any());
        verify(rdsService, times(defaultGroups.size())).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(),
                defaultGroups);
    }

    /**
     * A cluster record of an update that kept the cluster, saved with the roles that update itself
     * added and removed (not a before-snapshot to diff against).
     */
    private StackResource clusterAfterUpdate(String rolesAdded, String rolesRemoved) {
        StackResource r = new StackResource();
        r.setLogicalId("Cluster");
        r.setResourceType("AWS::RDS::DBCluster");
        r.setPhysicalId("cluster");
        r.getAttributes().put(IN_PLACE_ATTR, "{\"region\":\"us-east-1\",\"cluster\":true,"
                + "\"otherChanges\":false,\"httpEndpoint\":false,\"vpcSecurityGroups\":[],"
                + "\"min\":null,\"max\":null,\"autoPause\":null,\"rolesAdded\":" + rolesAdded
                + ",\"rolesRemoved\":" + rolesRemoved + "}");
        when(rdsService.getDbCluster("cluster", "us-east-1")).thenReturn(new DbCluster());
        return r;
    }

    @Test
    void aRoleTheRollbackCannotPutBackFailsItAndKeepsTheRecordForARetry() {
        // the update removed arn:role/a; the rollback restores it
        StackResource r = clusterAfterUpdate("[]", "[{\"RoleArn\":\"arn:role/a\"}]");
        when(rdsService.addRoleToDbCluster("us-east-1", "cluster", "arn:role/a", null))
                .thenThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("not available", refused.getMessage());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retry has the record to work from");

        doReturn(null).when(rdsService).addRoleToDbCluster("us-east-1", "cluster", "arn:role/a", null);
        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRoleAssociatedOutsideTheUpdateIsLeftAloneOnRollback() {
        // the update added arn:role/a; a third party also associated arn:role/outside, which this
        // update never touched and the rollback must not remove
        StackResource r = clusterAfterUpdate("[{\"RoleArn\":\"arn:role/a\"}]", "[]");
        DbCluster withBoth = new DbCluster();
        withBoth.setAssociatedRoles(List.of(new DbRoleAssociation("arn:role/a", null),
                new DbRoleAssociation("arn:role/outside", null)));
        when(rdsService.getDbCluster("cluster", "us-east-1")).thenReturn(withBoth);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).removeRoleFromDbCluster("us-east-1", "cluster", "arn:role/a", null);
        verify(rdsService, never()).removeRoleFromDbCluster("us-east-1", "cluster", "arn:role/outside", null);
    }

    /**
     * An UpdateStack of cluster {@code mycluster} from {@code previous} to {@code current}, the cluster
     * on file being {@code onFile} at the update; the update's own call is not what these tests read.
     */
    private StackResource updateClusterInPlace(DbCluster onFile, String previous, String current) {
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(reconciled);
        when(rdsService.setDeletionProtection(eq("us-east-1"), eq("mycluster"), anyBoolean())).thenReturn(reconciled);
        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(current), engine(),
                "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props(previous), null, null, engine());
        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        return r;
    }

    @Test
    void aRollbackPutsBackWhatThePreviousTemplateDeclaredNotWhatAnOperatorChangedOutsideTheStack() {
        DbCluster drifted = mock(DbCluster.class);
        when(drifted.getMasterPassword()).thenReturn("operator-changed");
        when(drifted.isDeletionProtection()).thenReturn(true);
        StackResource r = updateClusterInPlace(drifted,
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"MasterUserPassword\":\"declared\",\"DeletionProtection\":false}",
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"MasterUserPassword\":\"rotated\",\"DeletionProtection\":false}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("declared"), isNull(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
        verify(rdsService).setDeletionProtection("us-east-1", "mycluster", false);
    }

    @Test
    void aRollbackWhoseRestoredBackupWindowOverlapsTheMaintenanceWindowTheUpdateSetPutsThatBackToo() {
        DbCluster before = mock(DbCluster.class);
        when(before.getPreferredBackupWindow()).thenReturn("03:00-04:00");
        when(before.getPreferredMaintenanceWindow()).thenReturn("mon:05:00-mon:06:00");
        StackResource r = updateClusterInPlace(before,
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"PreferredBackupWindow\":\"03:00-04:00\"}",
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"PreferredBackupWindow\":\"05:00-06:00\","
                        + "\"PreferredMaintenanceWindow\":\"mon:03:00-mon:04:00\"}");
        DbCluster after = new DbCluster();
        after.setPreferredBackupWindow("05:00-06:00");
        after.setPreferredMaintenanceWindow("mon:03:00-mon:04:00");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(after);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", null,
                "03:00-04:00", "mon:05:00-mon:06:00");
    }

    private static final String CLUSTER_BASE = "\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\"";

    @Test
    void aRollbackPutsBackTheDataApiTheUpdatedTemplateLeftOutNotWhatTheClusterHadDriftedTo() {
        DbCluster drifted = mock(DbCluster.class);
        when(drifted.isHttpEndpointEnabled()).thenReturn(true);
        DbCluster enabledNow = mock(DbCluster.class);
        when(enabledNow.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.setHttpEndpoint("us-east-1", "mycluster", true)).thenReturn(enabledNow);
        StackResource r = updateClusterInPlace(drifted, "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"EnableHttpEndpoint\":true}");
        DbCluster enabled = new DbCluster();
        enabled.setHttpEndpointEnabled(true);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(enabled);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setHttpEndpoint("us-east-1", "mycluster", false);
    }

    /** An UpdateStack of cluster {@code mycluster} that may fail, to {@code current} from {@code previous}. */
    private StackResource tryUpdatingCluster(String previous, String current) {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(reconciled);
        return provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(current), engine(),
                "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props(previous), null, null, engine());
    }

    @Test
    void anUpdateAppliesTheBackupLogExportAndInsightsSettingsTheNewTemplateDeclares() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14,\"CopyTagsToSnapshot\":false,"
                        + "\"EnableCloudwatchLogsExports\":[\"postgresql\",\"upgrade\"],"
                        + "\"PerformanceInsightsEnabled\":true}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        DbClusterMonitoringSettings insights = new DbClusterMonitoringSettings(null, null, true, null, null, null);
        verify(rdsService).validateClusterMonitoringSettings("us-east-1", "mycluster", insights);
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 14);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", false,
                List.of("postgresql", "upgrade"), null);
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", insights, false);
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL, iam-db-auth, iam-db-auth", "iam-db-auth, iam-db-auth, NULL", "iam-db-auth, NULL, NULL",
            "iam-db-auth, password, password"}, nullValues = "NULL")
    void anUpdateSendsHowTheClustersMasterUserSignsInWhereTheTemplateChangesIt(String before, String after,
                                                                                String sent) {
        StackResource r = tryUpdatingCluster(masterLogin(before), masterLogin(after));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        if (sent == null) {
            verify(rdsService, never()).setClusterMasterAuthentication(any(), any(), any());
        } else {
            InOrder order = inOrder(rdsService);
            order.verify(rdsService).requireClusterMasterAuthentication("us-east-1", "mycluster", sent);
            order.verify(rdsService).modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(),
                    any(), anyBoolean(), anyBoolean(), any(), any());
            order.verify(rdsService).setClusterMasterAuthentication("us-east-1", "mycluster", sent);
        }
    }

    private static String masterLogin(String type) {
        return "{" + CLUSTER_BASE + (type == null ? "}" : ",\"MasterUserAuthenticationType\":\"" + type + "\"}");
    }

    @Test
    void anUpdateWithAMasterLoginTheClusterRefusesChangesNothing() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "not running", 400))
                .when(rdsService).requireClusterMasterAuthentication(any(), any(), any());

        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":9,\"MasterUserAuthenticationType\":\"password\"}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setBackupRetentionPeriod(any(), any(), anyInt());
    }

    @Test
    void aRollbackPutsBackHowTheClustersMasterUserSignedInAndLeavesWhatTheUpdateDidNotSend() {
        StackResource changed = updateClusterInPlace(mock(DbCluster.class), masterLogin("iam-db-auth"),
                masterLogin("password"));
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        assertTrue(provisioner.rollbackUpdate(changed));
        verify(rdsService).setClusterMasterAuthentication("us-east-1", "mycluster", "iam-db-auth");

        Mockito.clearInvocations(rdsService);
        String kept = "{" + CLUSTER_BASE + ",\"MasterUserAuthenticationType\":\"iam-db-auth\","
                + "\"BackupRetentionPeriod\":";
        StackResource other = updateClusterInPlace(mock(DbCluster.class), kept + "7}", kept + "14}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        assertTrue(provisioner.rollbackUpdate(other));
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
        verify(rdsService, never()).setClusterMasterAuthentication(any(), any(), any());
    }

    /** A new cluster has it from its first start; one with the data of another is changed once it has them. */
    @Test
    void aClusterIsMadeWithItsMasterLoginOrChangedToItAfterItsDataIsRestored() {
        createDbClusterEchoesRequestedId();
        createUnnamedCluster(clusterTemplate("MasterUserAuthenticationType", "iam-db-auth"));
        assertEquals("iam-db-auth", calls("createDbCluster").findFirst().orElseThrow().getArgument(23));
        assertEquals(0, calls("setClusterMasterAuthentication").count());

        restoredClustersAreChanged();
        StackResource restored = createUnnamedCluster("{\"Engine\":\"aurora-postgresql\","
                + "\"SnapshotIdentifier\":\"nightly\",\"MasterUserAuthenticationType\":\"iam-db-auth\"}");
        verify(rdsService).setClusterMasterAuthentication("us-east-1", restored.getPhysicalId(), "iam-db-auth");
    }

    @Test
    void anUpdateThatLeavesOutDeclaredSettingsSendsTheDefaultRetentionPeriodAndEndsTheirLogTypes() {
        StackResource r = tryUpdatingCluster(
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14,\"CopyTagsToSnapshot\":true,"
                        + "\"EnableCloudwatchLogsExports\":[\"postgresql\"],\"PerformanceInsightsEnabled\":true}",
                "{" + CLUSTER_BASE + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 1);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", null, List.of(), null);
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateWithARetentionPeriodTheApiRefusesChangesNothing() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\",\"BackupRetentionPeriod\":36}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setBackupRetentionPeriod(any(), any(), anyInt());
    }

    @Test
    void anUpdateWithInsightsSettingsTheClusterRefusesChangesNothing() {
        doThrow(new AwsException("InvalidParameterCombination", "needs Performance Insights", 400))
                .when(rdsService).validateClusterMonitoringSettings(any(), any(), any());

        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\",\"DatabaseInsightsMode\":\"advanced\"}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateThatFailsPartwayThroughTheSettingsPutsTheOnesThePreviousTemplateDeclaredBackAtOnce() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", true, null, null);

        StackResource r = tryUpdatingCluster(
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":7,\"CopyTagsToSnapshot\":false}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14,\"CopyTagsToSnapshot\":true}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 14);
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", false, null, null);
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void anUpdateThatDropsTheSettingsSendsTheDefaultRetentionPeriodAndEndsTheLogTypesOfTheTemplate() {
        DbCluster before = mock(DbCluster.class);
        when(before.getEnabledCloudwatchLogsExports()).thenReturn(List.of("postgresql", "upgrade"));
        StackResource r = updateClusterInPlace(before,
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":7,\"CopyTagsToSnapshot\":true,"
                        + "\"EnableCloudwatchLogsExports\":[\"postgresql\"],\"PerformanceInsightsEnabled\":true}",
                "{" + CLUSTER_BASE + "}");

        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 1);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", null, List.of("upgrade"), null);
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());

        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", true,
                List.of("postgresql"), null);
    }

    @ParameterizedTest
    @CsvSource(value = {"true, null, null", "null, null, null", "true, false, false", "false, true, true",
            "true, true, null", "false, false, null"}, nullValues = "null")
    void anUpdateSendsIamSignInOnlyWhenTheTemplateChangesItToAValue(Boolean before, Boolean after, Boolean sent) {
        updateClusterInPlace(mock(DbCluster.class), "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":7" + iam(before),
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14" + iam(after));

        verify(rdsService).modifyDbCluster(eq("mycluster"), isNull(), eq(sent), any(), any(), any(), any(), any(),
                any(), anyBoolean(), anyBoolean(), any(), any());
    }

    /** A setting changed outside the stack stays when AWS's handler compares it, and else goes to the template's. */
    @Test
    void anUpdateAndItsRollbackLeaveTheComparedSettingsThatTheTemplateDoesNotChange() {
        DbCluster drifted = mock(DbCluster.class);
        when(drifted.getMasterPassword()).thenReturn("operator-changed");
        when(drifted.isIamDatabaseAuthenticationEnabled()).thenReturn(true);
        when(drifted.getPreferredBackupWindow()).thenReturn("07:00-08:00");
        when(drifted.getPreferredMaintenanceWindow()).thenReturn("tue:09:00-tue:10:00");
        when(drifted.getVpcSecurityGroupIds()).thenReturn(List.of("sg-outside"));
        when(drifted.getServerlessV2MinCapacity()).thenReturn(4.0);
        when(drifted.getServerlessV2MaxCapacity()).thenReturn(8.0);
        when(drifted.getEnabledCloudwatchLogsExports()).thenReturn(List.of("postgresql", "upgrade"));
        String kept = "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\",\"ManageMasterUserPassword\":false,"
                + "\"EnableCloudwatchLogsExports\":[\"postgresql\"],"
                + "\"EnableIAMDatabaseAuthentication\":false,\"PreferredBackupWindow\":\"03:00-04:00\","
                + "\"PreferredMaintenanceWindow\":\"mon:05:00-mon:06:00\",\"VpcSecurityGroupIds\":[\"sg-declared\"],"
                + "\"ServerlessV2ScalingConfiguration\":{\"MinCapacity\":1,\"MaxCapacity\":2},"
                + "\"CopyTagsToSnapshot\":false,\"BackupRetentionPeriod\":";
        StackResource r = updateClusterInPlace(drifted, kept + "7}", kept + "14}");

        verify(rdsService).modifyDbCluster("mycluster", null, null, null, null, null, null, null, null, false, false,
                "us-east-1", null);
        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", null, null, null);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", false, null, null);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster("mycluster", null, null, null, null, null, null, null, null, false, false,
                "us-east-1", null);
        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", null, null, null);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", false, null, null);
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
    }

    /** All its settings may be changed outside the stack between the update and its rollback. */
    @Test
    void aRollbackOfAnUpdateOfAClustersTagsPutsBackTheTagsAlone() {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterArn()).thenReturn(CLUSTER_ARN);
        when(onFile.getVpcSecurityGroupIds()).thenReturn(List.of("sg-declared"));
        holdTags(CLUSTER_ARN, DEV);
        String tagged = "{" + CLUSTER_BASE + ",\"VpcSecurityGroupIds\":[\"sg-declared\"],\"EnableHttpEndpoint\":false,"
                + "\"DeletionProtection\":false,\"BackupRetentionPeriod\":7,\"DBClusterParameterGroupName\":\"declared\","
                + "\"ManageMasterUserPassword\":true,\"MasterUserSecret\":{\"KmsKeyId\":\"alias/declared\"},"
                + "\"Tags\":[{\"Key\":\"env\",\"Value\":\"%s\"},{\"Key\":\"team\",\"Value\":\"a\"}]}";
        StackResource r = updateClusterInPlace(onFile, tagged.formatted("dev"), tagged.formatted("prod"));
        assertEquals("prod", stored.get("env"));
        DbCluster changedOutside = new DbCluster();
        changedOutside.setVpcSecurityGroupIds(List.of("sg-outside"));
        changedOutside.setHttpEndpointEnabled(true);
        changedOutside.setDeletionProtection(true);
        changedOutside.setParameterGroupName("outside");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(changedOutside);
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(DEV, stored);
        verify(rdsService, never()).setDeletionProtection(any(), any(), anyBoolean());
        verify(rdsService, never()).setBackupRetentionPeriod(any(), any(), anyInt());
        verify(rdsService).modifyDbCluster("mycluster", null, null, null, null, null, null, null, null, false, false,
                "us-east-1", null);
        verify(rdsService, never()).setHttpEndpoint(any(), any(), anyBoolean());
        assertEquals(List.of(), calls("setDbClusterRequestSettings")
                .filter(call -> call.getArgument(2) != null).toList(), "the groups stay as they are");
    }

    private static String iam(Boolean declared) {
        return declared == null ? "}" : ",\"EnableIAMDatabaseAuthentication\":" + declared + "}";
    }

    @Test
    void aRollbackPutsBackTheSettingsThePreviousTemplateDeclared() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":7,\"CopyTagsToSnapshot\":true,"
                        + "\"EnableCloudwatchLogsExports\":[\"postgresql\"],\"PerformanceInsightsEnabled\":false}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14,\"CopyTagsToSnapshot\":false,"
                        + "\"EnableCloudwatchLogsExports\":[],\"PerformanceInsightsEnabled\":true}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", true,
                List.of("postgresql"), null);
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster",
                new DbClusterMonitoringSettings(null, null, false, null, null, null), false);
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackPutsBackOnlyTheRetentionPeriodAndLogTypesOfWhatThePreviousTemplateLeftOut() {
        DbCluster before = mock(DbCluster.class);
        when(before.getEnabledCloudwatchLogsExports()).thenReturn(List.of("upgrade"));
        StackResource r = updateClusterInPlace(before, "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14,\"CopyTagsToSnapshot\":true,"
                        + "\"EnableCloudwatchLogsExports\":[\"postgresql\"],\"PerformanceInsightsEnabled\":true}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 1);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", null,
                List.of("upgrade"), null);
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateAndItsRollbackSendTheDefaultRetentionPeriodAndNoLogTypesThatNoTemplateDeclared() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class), "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"CopyTagsToSnapshot\":true}");
        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 1);
        verify(rdsService).setClusterSnapshotAndLogSettings("us-east-1", "mycluster", true, null, null);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 1);
        verify(rdsService, never()).setClusterSnapshotAndLogSettings(any(), any(), any(), any(), any());
    }

    /** RDS stops managing a password only for one to use instead, which the previous template has to have declared. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackEndsTheManagementOnlyTheFailedUpdateDeclaredForThePasswordBefore(boolean declaredPassword) {
        DbCluster before = mock(DbCluster.class);
        when(before.getMasterPassword()).thenReturn("previous-Pw-1");
        StackResource r = updateClusterInPlace(before, "{" + CLUSTER_BASE
                        + (declaredPassword ? ",\"MasterUserPassword\":\"previous-Pw-1\"}" : "}"),
                "{" + CLUSTER_BASE + ",\"ManageMasterUserPassword\":true}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq(declaredPassword ? "previous-Pw-1" : null), isNull(),
                any(), any(), any(), eq(declaredPassword ? false : null), isNull(), any(), anyBoolean(), anyBoolean(),
                eq("us-east-1"), any());
    }

    @Test
    void aRollbackThatCannotPutTheSettingsBackIsIncompleteAndKeepsWhatItOwes() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":7}",
                "{" + CLUSTER_BASE + ",\"BackupRetentionPeriod\":14}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).setBackupRetentionPeriod("us-east-1", "mycluster", 7);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("busy", refused.getMessage());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }


    private static final String ENGINE_SETTINGS = "\"StorageType\":\"aurora\",\"NetworkType\":\"IPV4\","
            + "\"EngineLifecycleSupport\":\"open-source-rds-extended-support\",\"AutoMinorVersionUpgrade\":true,"
            + "\"AllocatedStorage\":100,\"Iops\":3000,\"DBClusterInstanceClass\":\"db.r6g.large\"";

    private static final DbClusterEngineSettings DECLARED_ENGINE_SETTINGS = new DbClusterEngineSettings(
            "aurora", "IPV4", "open-source-rds-extended-support", true, null, 100, 3000, "db.r6g.large");

    private static final DbClusterEngineSettings OTHER_ENGINE_SETTINGS = new DbClusterEngineSettings(
            "aurora-iopt1", "DUAL", null, false, null, null, 4000, null);

    private static final String OTHER_ENGINE_SETTINGS_JSON = "\"StorageType\":\"aurora-iopt1\","
            + "\"NetworkType\":\"DUAL\",\"AutoMinorVersionUpgrade\":false,\"Iops\":4000";

    @Test
    void dbClusterAppliesTheStorageNetworkAndSizeSettingsAtCreate() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", DECLARED_ENGINE_SETTINGS);
    }

    @Test
    void dbClusterAppliesTheBacktrackWindowOfAnAuroraMysqlClusterAtCreate() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster",
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-mysql\",\"BacktrackWindow\":86400}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster",
                new DbClusterEngineSettings(null, null, null, null, 86400L, null, null, null));
    }

    @Test
    void dbClusterThatDeclaresNoneOfTheEngineSettingsStoresNoneOfThem() {
        createDbClusterEchoesRequestedId();

        provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "}");

        verify(rdsService, never()).setClusterEngineSettings(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"StorageType\":\"gp2\"",
            "\"StorageType\":\"io1\"",
            "\"NetworkType\":\"IPV6\"",
            "\"EngineLifecycleSupport\":\"forever\"",
            "\"BacktrackWindow\":259201",
            "\"BacktrackWindow\":3600",
            "\"AllocatedStorage\":0",
            "\"Iops\":0",
    })
    void dbClusterWithAnEngineSettingTheApiRefusesIsRefusedBeforeItIsCreated(String setting) {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + setting + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
        verify(rdsService, never()).setClusterEngineSettings(any(), any(), any());
    }

    @Test
    void anUpdateAppliesTheEngineSettingsTheNewTemplateDeclares() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}", "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", DECLARED_ENGINE_SETTINGS);
    }

    @Test
    void anUpdateThatLeavesOutADeclaredEngineSettingLeavesItAsItIs() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}", "{" + CLUSTER_BASE + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).setClusterEngineSettings(any(), any(), any());
    }

    /**
     * AWS's handler turns the local forwarding of writes off with the property that turned it on, in an update and in a
     * rollback, and sends nothing for the global one.
     */
    @Test
    void theForwardingOfWritesFollowsTheTemplate() {
        String forwarding = ",\"EnableLocalWriteForwarding\":true,\"EnableGlobalWriteForwarding\":true";
        DbClusterEngineSettings on = new DbClusterEngineSettings(null, null, null, null, null, null, null, null,
                true, true);
        DbClusterEngineSettings off = DbClusterEngineSettings.NONE.withLocalWriteForwarding(false);
        createDbClusterInGlobalClusterEchoesRequestedId();
        provision("Cluster", "AWS::RDS::DBCluster",
                "{" + CLUSTER_BASE + forwarding + ",\"GlobalClusterIdentifier\":\"global\"}");
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", on);

        assertEquals("CREATE_COMPLETE", tryUpdatingCluster("{" + CLUSTER_BASE + forwarding + "}",
                "{" + CLUSTER_BASE + "}").getStatus());
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", off);

        DbCluster member = mock(DbCluster.class);
        when(member.getGlobalClusterIdentifier()).thenReturn("global");
        when(member.getEngineIdentifier()).thenReturn("aurora-postgresql");
        updateClusterInPlace(member, "{" + CLUSTER_BASE + forwarding + "}",
                "{" + CLUSTER_BASE + forwarding + ",\"StorageType\":\"aurora\"}");
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", new DbClusterEngineSettings("aurora",
                null, null, null, null, null, null, null, null, true));
        StackResource turnedOn = updateClusterInPlace(member, "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + forwarding + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);
        assertTrue(provisioner.rollbackUpdate(turnedOn));
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", off);
    }

    @Test
    void anUpdateThatForwardsWritesToAnotherRegionNeedsAMemberOfAGlobalCluster() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\",\"EnableGlobalWriteForwarding\":true}");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals(0, calls("modifyDbCluster").count());
        assertEquals(0, calls("setClusterEngineSettings").count());
    }

    @Test
    void anUpdateWithAStorageTypeTheClustersEngineRefusesChangesNothing() {
        DbCluster aurora = mock(DbCluster.class);
        when(aurora.getEngineIdentifier()).thenReturn("aurora-postgresql");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(aurora);

        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\",\"StorageType\":\"io2\"}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + CLUSTER_BASE + "}"), null, null, engine());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setClusterEngineSettings(any(), any(), any());
    }

    @Test
    void anUpdateThatFailsPartwayThroughTheEngineSettingsPutsTheOnesThePreviousTemplateDeclaredBackAtOnce() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).setClusterEngineSettings("us-east-1", "mycluster", OTHER_ENGINE_SETTINGS);

        StackResource r = tryUpdatingCluster(
                "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}",
                "{" + CLUSTER_BASE + "," + OTHER_ENGINE_SETTINGS_JSON + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", OTHER_ENGINE_SETTINGS);
        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", DECLARED_ENGINE_SETTINGS);
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aRollbackPutsBackTheEngineSettingsThePreviousTemplateDeclared() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}",
                "{" + CLUSTER_BASE + "," + OTHER_ENGINE_SETTINGS_JSON + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setClusterEngineSettings("us-east-1", "mycluster", DECLARED_ENGINE_SETTINGS);
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackPutsBackNoEngineSettingThePreviousTemplateLeftOut() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class), "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService, never()).setClusterEngineSettings(any(), any(), any());
    }

    @Test
    void aRollbackThatCannotPutTheEngineSettingsBackIsIncompleteAndKeepsWhatItOwes() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + "," + ENGINE_SETTINGS + "}",
                "{" + CLUSTER_BASE + "," + OTHER_ENGINE_SETTINGS_JSON + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).setClusterEngineSettings("us-east-1", "mycluster", DECLARED_ENGINE_SETTINGS);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("busy", refused.getMessage());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }

    private static final String MONITORING_ROLE = "arn:aws:iam::000000000000:role/rds-monitoring";

    private static final String OTHER_MONITORING_ROLE = "arn:aws:iam::000000000000:role/rds-monitoring-two";

    private static final String MONITORING = "\"MonitoringInterval\":60,\"MonitoringRoleArn\":\"" + MONITORING_ROLE + "\"";

    private static final String OTHER_MONITORING = "\"MonitoringInterval\":30,\"MonitoringRoleArn\":\""
            + OTHER_MONITORING_ROLE + "\"";

    private static final DbClusterMonitoringSettings DECLARED_MONITORING =
            new DbClusterMonitoringSettings(60, MONITORING_ROLE, null, null, null, null);

    private static final DbClusterMonitoringSettings OTHER_MONITORING_SETTINGS =
            new DbClusterMonitoringSettings(30, OTHER_MONITORING_ROLE, null, null, null, null);

    private void verifyNoClusterCreated() {
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
    }

    @Test
    void dbClusterAppliesTheMonitoringIntervalAndRoleAtCreate() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + MONITORING + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
        order.verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", DECLARED_MONITORING, true);
    }

    @Test
    void dbClusterThatTurnsMonitoringOffNamesNoRole() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + ",\"MonitoringInterval\":0}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster",
                new DbClusterMonitoringSettings(0, null, null, null, null, null), true);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"MonitoringInterval\":60",
            "\"MonitoringInterval\":0,\"MonitoringRoleArn\":\"" + MONITORING_ROLE + "\"",
            "\"MonitoringRoleArn\":\"" + MONITORING_ROLE + "\"",
    })
    void dbClusterWithAMonitoringIntervalAndRoleThatDoNotGoTogetherIsRefusedBeforeItIsCreated(String setting) {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + setting + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verifyNoClusterCreated();
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateAppliesTheMonitoringSettingsTheNewTemplateDeclares() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}", "{" + CLUSTER_BASE + "," + MONITORING + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).validateClusterMonitoringSettings("us-east-1", "mycluster", DECLARED_MONITORING);
        order.verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", DECLARED_MONITORING, false);
    }

    @Test
    void anUpdateThatLeavesOutTheDeclaredMonitoringSettingsLeavesThemAsTheyAre() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "," + MONITORING + "}", "{" + CLUSTER_BASE + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateThatFailsAfterTheMonitoringSettingsPutsTheOnesThePreviousTemplateDeclaredBackAtOnce() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400))
                .when(rdsService).setClusterEngineSettings(any(), any(), any());

        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "," + MONITORING + "}",
                "{" + CLUSTER_BASE + "," + OTHER_MONITORING + ",\"StorageType\":\"aurora\"}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", OTHER_MONITORING_SETTINGS, false);
        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", DECLARED_MONITORING, false);
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aRollbackPutsBackTheMonitoringSettingsThePreviousTemplateDeclared() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + "," + MONITORING + "}", "{" + CLUSTER_BASE + "," + OTHER_MONITORING + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", DECLARED_MONITORING, false);
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackPutsBackNoMonitoringSettingThePreviousTemplateLeftOut() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class), "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + "," + MONITORING + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    private static final String INSIGHTS_KEY = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";

    private static AwsException keyNotAccessible() {
        return new AwsException("KMSKeyNotAccessibleFault", "The specified KMS key [" + INSIGHTS_KEY
                + "] does not exist, is not enabled or you do not have permissions to access it.", 400);
    }

    private static final String OTHER_INSIGHTS_KEY = "alias/insights-two";

    private static final String INSIGHTS = "\"PerformanceInsightsEnabled\":true,\"PerformanceInsightsKmsKeyId\":\""
            + INSIGHTS_KEY + "\"";

    private static final DbClusterMonitoringSettings INSIGHTS_SETTINGS =
            new DbClusterMonitoringSettings(null, null, true, null, null, INSIGHTS_KEY);

    private static final DbClusterMonitoringSettings OTHER_INSIGHTS_SETTINGS =
            new DbClusterMonitoringSettings(null, null, true, null, null, OTHER_INSIGHTS_KEY);

    @Test
    void dbClusterSendsThePerformanceInsightsKeyAtCreateOnceTheServiceHasCheckedIt() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + INSIGHTS + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).requireClusterInsightsKey("us-east-1", INSIGHTS_SETTINGS);
        order.verify(rdsService).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), any(), any());
        order.verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", INSIGHTS_SETTINGS, true);
    }

    @Test
    void dbClusterWhoseInsightsKeyTheServiceRefusesFailsBeforeItIsCreated() {
        createDbClusterEchoesRequestedId();
        doThrow(keyNotAccessible()).when(rdsService)
                .requireClusterInsightsKey(any(), any());

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", "{" + CLUSTER_BASE + "," + INSIGHTS + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("does not exist, is not enabled"), r.getStatusReason());
        verifyNoClusterCreated();
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void dbClusterWithABlankInsightsKeyDeclaresNoKeyAndStoresNoMonitoringSetting() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster",
                "{" + CLUSTER_BASE + ",\"PerformanceInsightsKmsKeyId\":\"\"}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).requireClusterInsightsKey(any(), any());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateSendsTheInsightsKeyTheNewTemplateDeclaresOnceTheServiceHasCheckedIt() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}", "{" + CLUSTER_BASE + "," + INSIGHTS + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).validateClusterMonitoringSettings("us-east-1", "mycluster", INSIGHTS_SETTINGS);
        order.verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", INSIGHTS_SETTINGS, false);
    }

    @Test
    void anUpdateWithAnInsightsKeyTheServiceRefusesChangesNothing() {
        doThrow(keyNotAccessible()).when(rdsService)
                .validateClusterMonitoringSettings(any(), any(), any());

        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\"," + INSIGHTS + "}");

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUpdateThatLeavesOutTheDeclaredInsightsKeyLeavesItAsItIs() {
        StackResource r = tryUpdatingCluster("{" + CLUSTER_BASE + "," + INSIGHTS + "}", "{" + CLUSTER_BASE + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).setClusterMonitoringSettings(any(), any(), any(), anyBoolean());
    }

    @Test
    void aRollbackPutsBackTheInsightsKeyThePreviousTemplateDeclaredWithoutCheckingItAgain() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + "," + INSIGHTS + "}",
                "{" + CLUSTER_BASE + ",\"PerformanceInsightsEnabled\":true,\"PerformanceInsightsKmsKeyId\":\""
                        + OTHER_INSIGHTS_KEY + "\"}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setClusterMonitoringSettings("us-east-1", "mycluster", INSIGHTS_SETTINGS, false);
        verify(rdsService, never()).setClusterMonitoringSettings("us-east-1", "mycluster", OTHER_INSIGHTS_SETTINGS,
                false);
        verify(rdsService, never()).requireClusterInsightsKey(any(), any());
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    private static final String KEEP_BACKUPS = "\"DeleteAutomatedBackups\":false";

    private StackResource createClusterForDelete(String json) {
        createDbClusterEchoesRequestedId();
        StackResource created = provision("Cluster", "AWS::RDS::DBCluster", json);
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        created.setResourceType("AWS::RDS::DBCluster");
        return created;
    }

    /** An in-place UpdateStack of {@code created} from {@code previous} to {@code current}. */
    private StackResource updateClusterOf(StackResource created, String previous, String current) {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(reconciled);
        StackResource updated = provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(current), engine(),
                "us-east-1", "000000000000", "my-stack", "mycluster", created.getAttributes(), event -> { },
                props(previous), null, null, engine());
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        updated.setResourceType("AWS::RDS::DBCluster");
        return updated;
    }

    private void verifyClusterDeleted(boolean deletesBackups) {
        if (deletesBackups) {
            verify(rdsService).deleteDbCluster("mycluster", "us-east-1");
            verify(rdsService, never()).deleteDbCluster(any(), any(), anyBoolean());
        } else {
            verify(rdsService).deleteDbCluster("mycluster", "us-east-1", false);
            verify(rdsService, never()).deleteDbCluster(any(), any());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, true", "'', true"})
    void aDeleteOfADbClusterKeepsTheAutomatedBackupsTheTemplateSaysToKeep(String declared, boolean deletesBackups) {
        StackResource created = createClusterForDelete("{" + CLUSTER_BASE
                + (declared.isEmpty() ? "" : ",\"DeleteAutomatedBackups\":" + declared) + "}");

        provisioner.delete(created, "us-east-1");

        verifyClusterDeleted(deletesBackups);
    }

    @Test
    void aDbClusterWhoseDeleteAutomatedBackupsIsNotABooleanFailsBeforeItIsCreated() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster",
                "{" + CLUSTER_BASE + ",\"DeleteAutomatedBackups\":\"sometimes\"}");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("DeleteAutomatedBackups must be true or false"), r.getStatusReason());
        verifyNoClusterCreated();
    }

    @Test
    void anUpdateThatTurnsDeleteAutomatedBackupsOffKeepsTheBackupsWhenTheClusterIsDeleted() {
        StackResource created = createClusterForDelete("{" + CLUSTER_BASE + "}");

        StackResource updated = updateClusterOf(created, "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + "," + KEEP_BACKUPS + "}");
        provisioner.delete(updated, "us-east-1");

        verifyClusterDeleted(false);
    }

    @Test
    void anUpdateThatDropsDeleteAutomatedBackupsGoesBackToDeletingTheBackupsWithTheCluster() {
        StackResource created = createClusterForDelete("{" + CLUSTER_BASE + "," + KEEP_BACKUPS + "}");

        StackResource updated = updateClusterOf(created, "{" + CLUSTER_BASE + "," + KEEP_BACKUPS + "}",
                "{" + CLUSTER_BASE + "}");
        provisioner.delete(updated, "us-east-1");

        verifyClusterDeleted(true);
    }

    @Test
    void aRollbackPutsBackTheDeleteAutomatedBackupsTheClusterHadBeforeTheUpdate() {
        StackResource created = createClusterForDelete("{" + CLUSTER_BASE + "," + KEEP_BACKUPS + "}");
        StackResource updated = updateClusterOf(created, "{" + CLUSTER_BASE + "," + KEEP_BACKUPS + "}",
                "{" + CLUSTER_BASE + "}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(updated));
        provisioner.delete(updated, "us-east-1");

        verifyClusterDeleted(false);
    }

    @Test
    void aPasswordSecretThatLostItsKeyDoesNotBlockAnUpdateToANewPassword() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"other\":\"x\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"{{resolve:secretsmanager:old:SecretString:password}}\"}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\"}");

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("rotated"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void anUpdateThatFailsOnARoleAttachedByHandPutsTheSettingsBackAtOnce() {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(reconciled);
        when(rdsService.addRoleToDbCluster("us-east-1", "mycluster", "arn:role/a", null))
                .thenThrow(new AwsException("DBClusterRoleAlreadyExists", "attached", 400));

        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/a\"}]}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\"}"), null, null, engine());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("declared"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedUpdateWhoseOwnRestoreFailsLeavesTheRecordForContinueUpdateRollback() {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(reconciled)
                .thenThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400));
        when(rdsService.addRoleToDbCluster("us-east-1", "mycluster", "arn:role/a", null))
                .thenThrow(new AwsException("DBClusterRoleAlreadyExists", "attached", 400));

        StackResource attempted = provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/a\"}]}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\"}"), null, null, engine());

        assertEquals("Could not restore DB cluster after failed update: busy",
                attempted.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        StackResource previous = new StackResource();
        previous.setResourceType("AWS::RDS::DBCluster");
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertEquals(attempted.getAttributes().get(IN_PLACE_ATTR), previous.getAttributes().get(IN_PLACE_ATTR));
        String record = previous.getAttributes().get(IN_PLACE_ATTR);
        assertFalse(record.contains("\"declared\"") || record.contains("\"rotated\""), record);

        // ContinueUpdateRollback puts the previous password back from what the update holds
        previous.setPhysicalId("mycluster");
        doReturn(reconciled).when(rdsService)
                .modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertTrue(provisioner.rollbackUpdate(previous));
        verify(rdsService, times(2)).modifyDbCluster(eq("mycluster"), eq("declared"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void aClusterItsCallerMayNotPutBackIsLeftToTheStack() {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterIdentifier()).thenReturn("mycluster");
        when(onFile.getAssociatedRoles()).thenReturn(List.of(new DbRoleAssociation("arn:role/old", null)));
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenReturn(onFile);
        DbCluster without = mock(DbCluster.class);
        when(rdsService.removeRoleFromDbCluster("us-east-1", "mycluster", "arn:role/old", null)).thenReturn(without);
        Set<String> allowed = new HashSet<>(Set.of("rds:*"));
        when(rdsService.addRoleToDbCluster("us-east-1", "mycluster", "arn:role/new", null)).thenAnswer(call -> {
            allowed.remove("rds:*");
            allowed.add("rds:ModifyDBCluster");
            throw new AwsException("InvalidDBClusterStateFault", "busy", 400);
        });

        StackResource r = dispatcherAllowing(allowed).provision("Cluster",
                "AWS::RDS::DBCluster", props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/new\"}]}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster",
                Map.of("__FlociAssociatedRoles", "[{\"RoleArn\":\"arn:role/old\"}]"), event -> { },
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/old\"}]}"), null, null, engine());

        assertEquals("busy", r.getStatusReason());
        verify(rdsService, never()).addRoleToDbCluster("us-east-1", "mycluster", "arn:role/old", null);
        verify(rdsService, never()).modifyDbCluster(eq("mycluster"), eq("declared"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(rdsService).addRoleToDbCluster("us-east-1", "mycluster", "arn:role/old", null);
        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("declared"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
    }

    @Test
    void aClusterUpdateSavesNeitherPasswordWithTheStackAndItsRollbackPutsThePreviousOneBack() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"previous-Pw-1\"}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"current-Pw-2\"}");
        assertSavedWithoutPasswords(r);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("previous-Pw-1"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
        assertSavedWithoutPasswords(r);
    }

    @Test
    void aClusterUpdateSavesThePreviousPasswordsReferenceAndARollbackWithoutTheHeldOneResolvesIt() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"password\":\"previous-Pw-1\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);
        String reference = "{{resolve:secretsmanager:old:SecretString:password}}";
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"" + reference + "\"}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"current-Pw-2\"}");
        assertSavedWithoutPasswords(r);
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        assertEquals(reference, saved.path("passwordReference").asText());
        // as a record read back after a restart: the password held for the update is gone
        saved.remove("passwordHeld");
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("previous-Pw-1"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
    }

    /** The parameter has another value by now, and the stack kept what it had in the previous deployment. */
    @Test
    void aRollbackAfterARestartHasThePasswordThatTheStackKeptOfAParameter() {
        when(ssmService.getParameter("/db/password", "us-east-1"))
                .thenReturn(new Parameter("/db/password", "previous-Pw-1", "String"));
        String reference = "{{resolve:ssm:/db/password}}";
        String previous = "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"" + reference + "\"}";
        StackResource r = updateClusterInPlace(mock(DbCluster.class), previous,
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"current-Pw-2\"}");
        assertFalse(provisioner.undoTakesPreviousProperties(r), "the password is held");
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        saved.put("passwordHeld", UUID.randomUUID().toString());
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());
        when(ssmService.getParameter("/db/password", "us-east-1"))
                .thenReturn(new Parameter("/db/password", "moved-Pw-3", "String"));
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.undoTakesPreviousProperties(r));
        assertTrue(provisioner.rollbackUpdate(r, event -> { }, props(previous), new ProvisionContext(
                engine().withDeployedReferences(Map.of(reference, "previous-Pw-1")), "us-east-1", "000000000000",
                "my-stack", "mycluster")));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("previous-Pw-1"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
        assertSavedWithoutPasswords(r);
    }

    /**
     * A previous password given as a literal is held in memory alone, so a record read back after a restart, whose
     * held password is gone, cannot give it back: the live password stays, nothing saved gives the old one away, and
     * the rollback puts back the rest and is not complete.
     */
    @Test
    void aRollbackAfterARestartIsIncompleteWhenThePreviousPasswordWasALiteral() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"previous-Pw-1\",\"DeletionProtection\":false}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"current-Pw-2\",\"DeletionProtection\":true}");
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        assertFalse(saved.has("passwordReference"), saved.toString());
        // as after a restart: the record names a held password this process does not hold
        saved.put("passwordHeld", UUID.randomUUID().toString());
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(refused.getMessage().contains("mycluster still has the master password of the failed update"),
                refused.getMessage());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
        verify(rdsService).setDeletionProtection("us-east-1", "mycluster", false);
        verify(rdsService).modifyDbCluster(eq("mycluster"), isNull(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
        verify(rdsService, never()).modifyDbCluster(eq("mycluster"), eq("previous-Pw-1"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        assertSavedWithoutPasswords(r);
    }

    /** After a restart, it does not know the previous password until the reference to it resolves again. */
    @Test
    void aRollbackAfterARestartIsIncompleteUntilThePreviousPasswordsReferenceResolves() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"password\":\"previous-Pw-1\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);
        String reference = "{{resolve:secretsmanager:old:SecretString:password}}";
        StackResource r = updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"" + reference + "\"}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"current-Pw-2\"}");
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        saved.put("passwordHeld", UUID.randomUUID().toString());
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());
        when(secretsManagerService.getSecretValue(any(), any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret not found.", 400))
                .thenReturn(version);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), isNull(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("previous-Pw-1"), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any());
    }

    /** Neither a password the update left nor one that no template declared before is a rollback's to put back. */
    @ParameterizedTest
    @CsvSource(value = {"null, null", "null, current-Pw-2", "previous-Pw-1, previous-Pw-1"}, nullValues = "null")
    void aRollbackAfterARestartIsCompleteWhenItHasNoPasswordToPutBack(String previous, String current) {
        DbCluster before = mock(DbCluster.class);
        when(before.getMasterPassword()).thenReturn("previous-Pw-1");
        StackResource r = updateClusterInPlace(before,
                "{" + CLUSTER_BASE + ",\"DeletionProtection\":false" + password(previous),
                "{" + CLUSTER_BASE + ",\"DeletionProtection\":true" + password(current));
        ObjectNode saved = (ObjectNode) mapper.readTree(r.getAttributes().get(IN_PLACE_ATTR));
        if (saved.has("passwordHeld")) {
            saved.put("passwordHeld", UUID.randomUUID().toString());
        }
        r.getAttributes().put(IN_PLACE_ATTR, saved.toString());
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setDeletionProtection("us-east-1", "mycluster", false);
    }

    private static String password(String declared) {
        return declared == null ? "}" : ",\"MasterUserPassword\":\"" + declared + "\"}";
    }

    /** What the stack store saves of {@code r} holds neither password the update knew. */
    private void assertSavedWithoutPasswords(StackResource r) {
        String saved = mapper.writeValueAsString(r);
        assertFalse(saved.contains("previous-Pw-1"), saved);
        assertFalse(saved.contains("current-Pw-2"), saved);
    }

    @Test
    void aClusterRecordFromBeforeItsSettingsWereKeptRestoresOnlyTheGroups() {
        StackResource r = new StackResource();
        r.setLogicalId("Cluster");
        r.setResourceType("AWS::RDS::DBCluster");
        r.setPhysicalId("cluster");
        r.getAttributes().put(IN_PLACE_ATTR, "{\"region\":\"us-east-1\",\"cluster\":true,"
                + "\"otherChanges\":true,\"vpcSecurityGroups\":[\"sg-1\"]}");

        assertFalse(provisioner.rollbackUpdate(r), "the settings that record never held stay changed");

        verify(rdsService).setDbClusterRequestSettings("cluster", "us-east-1", List.of("sg-1"), null, null);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
        verify(rdsService, never()).setHttpEndpoint(any(), any(), anyBoolean());
    }

    /** Groups set outside the stack are neither checked nor changed until the template changes its own. */
    @Test
    void anUpdateAndItsRollbackLeaveTheGroupsThatTheTemplateDoesNotChange() {
        String template = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-first\"],\"BackupRetentionPeriod\":%d}";
        StackResource r = updateInstance(createInstance(template.formatted(2), "sg-outside"), template.formatted(3));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(1, modifyCalls());
        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService, never()).requireVpcSecurityGroupsFit(any(), any(), any(), any());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    @Test
    void droppedGroupsPutTheInstanceOnItsVpcsDefaultGroupAndARollbackPutsThemBack() {
        vpcDefaultGroups(List.of("sg-default"));

        StackResource r = updateFromFirstGroup(PLAIN);

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-default"));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void droppedGroupsTakeTheDefaultGroupOfTheVpcTheUpdateMovesTheInstanceTo() {
        when(rdsService.defaultVpcSecurityGroupIds(eq("us-east-1"), any(), eq("app-subnets")))
                .thenReturn(List.of("sg-app-default"));

        StackResource r = updateFromFirstGroup("{\"Engine\":\"postgres\",\"DBSubnetGroupName\":\"app-subnets\"}");

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-app-default"));
    }

    @Test
    void anUpdateWhoseGroupsDoNotFitTheVpcItLeavesTheInstanceInFailsBeforeAnythingChanges() {
        doThrow(new AwsException("InvalidParameterCombination",
                "The DB instance and EC2 security group are in different VPCs.", 400))
                .when(rdsService).requireVpcSecurityGroupsFit(eq("us-east-1"), any(), eq("app-subnets"),
                        eq(List.of("sg-second")));

        StackResource r = updateFromFirstGroup(MOVED_TO_SG_SECOND);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("different VPCs"), r.getStatusReason());
        assertInstanceUntouched();
    }

    @Test
    void aRollbackLeavesTheGroupsOfAnInstanceTheUpdateMovedToAnotherVpc() {
        // A rollback does not move the instance back, and the old VPC's groups cannot go on it there.
        StackResource r = updateFromFirstGroup(MOVED_TO_SG_SECOND, created -> {
            when(created.onFile().getVpcId()).thenReturn("vpc-default", "vpc-app");
            when(created.onFile().getDbSubnetGroupName()).thenReturn("default", "app-subnets");
        });

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-second"));
        assertFalse(provisioner.rollbackUpdate(r), "the move to another VPC has no rollback here");
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        PLAIN + " | " + PLAIN + " | sg-default",
        MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]} | " + MEMBER + "} | sg-default",
        SG_FIRST + " | " + PLAIN + " |"
    })
    void theGroupsStayWhenTheTemplateNeverDeclaredThemAMemberDropsThemOrTheVpcHasNoDefault(
            String template, String updated, String defaultGroup) {
        // AWS's handler gives the VPC's default group only to a standalone instance whose previous
        // template declared groups, and only when there is such a group; a member's are its cluster's.
        vpcDefaultGroups(defaultGroup == null ? List.of() : List.of(defaultGroup));
        Created created = createInstance(template, "sg-manual");

        StackResource r = updateInstance(created, updated);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]} | " + MEMBER + ",\"VPCSecurityGroups\":[\"sg-second\"]} | sg-first",
        MEMBER + "} | " + MEMBER + ",\"VPCSecurityGroups\":[\"sg-cluster\"]} | sg-first",
        MEMBER_ON_PARAMETER + " | " + MEMBER_ON_PARAMETER + " | sg-second"
    })
    void aClusterMemberWhoseTemplateChangesItsGroupsFailsBeforeAnythingChanges(String template, String updated,
                                                                              String groupNow) {
        // AWS's handler sends the change to ModifyDBInstance, and RDS refuses it for a member, even one
        // that names the groups the member already has, or changes them only through a parameter.
        StackResource r = updateThroughParameter(template, updated, "sg-first", groupNow, "sg-cluster").resource();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("Modify vpc security group for the DB Cluster"), r.getStatusReason());
        assertInstanceUntouched();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"AWS::RDS::DBInstance | {}", "AWS::RDS::DBCluster | {}",
        "AWS::RDS::DBInstance | {\"DBClusterIdentifier\":\"cluster\"}"})
    void aNewDatabaseWhoseTemplateNamesNoEngineIsNotMade(String type, String template) {
        StackResource r = provision("Db", type, template);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("must contain the parameter Engine"), r.getStatusReason());
        assertTrue(mockingDetails(rdsService).getInvocations().stream()
                .noneMatch(call -> call.getMethod().getName().startsWith("createDb")));
    }

    @Test
    void aClusterMemberWhoseTemplateKeepsItsGroupsIsGivenThemAndNotRefused() {
        // A member a stack created before Floci applied VPCSecurityGroups has none of them on file, but
        // its template did not change them, so AWS's handler would send RDS nothing to refuse.
        String template = MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]}";
        StackResource r = updateInstance(createInstance(template), template);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void aRollbackOfAnUpdateThatAlsoChangedTheEngineVersionPutsTheGroupsBackAndLeavesTheVersion() {
        // The instance reports the old version when the update starts and the new one once modified.
        StackResource r = updateFromFirstGroup("""
                {"Engine":"postgres","VPCSecurityGroups":["sg-second"],"EngineVersion":"16.4"}
                """, created -> when(created.onFile().getEngineVersion()).thenReturn("16.3", "16.4"));

        assertTrue(provisioner.rollbackUpdate(r), "AWS sends no engine version for a rollback either");
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void aRollbackThatFindsTheInstanceGoneFailsAndKeepsWhatItOwes() {
        StackResource r = updateFromFirstGroup(SG_SECOND);
        doThrow(new AwsException("DBInstanceNotFound", "DB instance not found.", 404))
                .when(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("DBInstanceNotFound", failure.getErrorCode());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }

    @Test
    void aCommittedInPlaceUpdateDropsWhatARollbackWouldHavePutBack() {
        // An in-place update owes no cleanup, so the engine calls completeUpdate and not clearUpdate;
        // a record left here would be put back by the rollback of the next update.
        StackResource r = updateFromFirstGroup(SG_SECOND);
        assertTrue(r.getAttributes().containsKey("__FlociAssociatedRolesPrior"));

        assertFalse(provisioner.completeUpdate(r, "us-east-1").applicable());

        assertFalse(r.getAttributes().containsKey("__FlociAssociatedRolesPrior"));
        assertFalse(r.getAttributes().containsKey(ENCRYPTION_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackPutsBackTheRolesRecordTheUpdateFoundAndNotOneAnOlderFlociLeftBehind() {
        // Before completeUpdate dropped it, a committed in-place update left the roles record it
        // overwrote on the resource, and a stack can still carry one from then. The update found one
        // record, writes another, and the rollback has to put back the one it found.
        String found = "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/declared\"}]";
        String written = "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/new\",\"FeatureName\":\"s3Import\"}]";
        StackResource r = updateFromFirstGroup(
                "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-second\"],\"AssociatedRoles\":" + written + "}",
                created -> {
                    doReturn(created.onFile()).when(rdsService).addRoleToDbInstance(any(), any(), any(), any());
                    created.resource().getAttributes().putAll(Map.of("__FlociAssociatedRoles", found,
                            "__FlociAssociatedRolesPrior", "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/old\"}]"));
                });
        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(written, r.getAttributes().get("__FlociAssociatedRoles"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(found, r.getAttributes().get("__FlociAssociatedRoles"));
    }

    @Test
    void aDbInstanceIsCreatedWithItsKeysPublicAccessDeletionProtectionAndManagedPasswordAsTheTemplateSetsThem() {
        Created created = createInstance("""
                {"Engine":"postgres","StorageEncrypted":true,"KmsKeyId":"alias/db",
                 "PerformanceInsightsKMSKeyId":"alias/pi","PubliclyAccessible":false,"DeletionProtection":true,
                 "ManageMasterUserPassword":true,"MasterUserSecret":{"KmsKeyId":"alias/secret"}}
                """);

        verify(rdsService).createDbInstance(any(), any(), any(), any(), any(), any(), any(), anyInt(),
                anyBoolean(), any(), any(), any(), any(), anyBoolean(), eq(true), eq("alias/secret"), anyMap(),
                anyList(), any(), any(), anyBoolean(),
                eq(new DbInstanceSettings(true, "alias/db", null, null, null, null)
                        .withPerformanceInsightsKmsKeyId("alias/pi")),
                eq(false), any(), eq(true), isNull());
        assertEquals("alias/db", created.resource().getAttributes().get(KMS_KEY_ATTR));
    }

    @Test
    void aKmsKeyIdChangeCreatesTheReplacementAsItsCreateOnlyPropertyRequires() {
        String second = """
                {"Engine":"postgres","StorageEncrypted":true,"KmsKeyId":"alias/second"}
                """;
        Created created = createInstance("""
                {"Engine":"postgres","StorageEncrypted":true,"KmsKeyId":"alias/first"}
                """);

        StackResource replaced = updateInstance(created, second);

        assertNotEquals(created.id(), replaced.getPhysicalId());
        assertEquals(new CreateRequest(replaced.getPhysicalId(), List.of(),
                        new DbInstanceSettings(true, "alias/second", null, null, null, null)),
                created.updatedBy(replaced, second).requests().get(1));
        assertInstanceUntouched();
    }

    @Test
    void anUpdateSetsPublicAccessAndADroppedDeletionProtectionIsLeftToTheStoredSetting() {
        Created created = createInstance("""
                {"Engine":"postgres","PubliclyAccessible":true,"DeletionProtection":true}
                """);

        updateInstance(created, """
                {"Engine":"postgres","PubliclyAccessible":false}
                """);

        verify(rdsService).modifyDbInstance(eq(created.id()), any(), any(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class), eq(false), any(), isNull(), isNull());
    }

    /** Dropped or as it was, public access is not sent, and the instance keeps what it has. */
    @ParameterizedTest
    @CsvSource({"true, , ", "true, true, ", ", , ", "true, false, false", "false, true, true", ", true, true"})
    void anUpdateSendsPublicAccessOnlyWhenItsTemplateChangesIt(String before, String after, Boolean sent) {
        String setting = ",\"PubliclyAccessible\":";
        Created created = createInstance("{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":2"
                + (before == null ? "" : setting + before) + "}");

        updateInstance(created, "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":3"
                + (after == null ? "" : setting + after) + "}");

        verify(rdsService).modifyDbInstance(eq(created.id()), any(), any(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class), eq(sent), any(), any(), any());
    }

    /** Dropped or as it was, deletion protection is not sent, and the instance keeps what it has. */
    @ParameterizedTest
    @CsvSource({"true, , ", "true, true, ", "false, false, ", ", , ", "true, false, false", "false, true, true",
            ", true, true"})
    void anUpdateSendsDeletionProtectionOnlyWhenItsTemplateChangesIt(String before, String after, Boolean sent) {
        String setting = ",\"DeletionProtection\":";
        Created created = createInstance("{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":2"
                + (before == null ? "" : setting + before) + "}");

        updateInstance(created, "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":3"
                + (after == null ? "" : setting + after) + "}");

        verify(rdsService).modifyDbInstance(eq(created.id()), any(), any(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class), any(), any(), eq(sent), any());
    }

    /** Dropped or as it was, the password is not sent, and the instance keeps what it has. */
    @ParameterizedTest
    @CsvSource({"declared, declared, ", "declared, , ", "declared, rotated, rotated", ", added, added"})
    void anUpdateSendsTheMasterPasswordOnlyWhenItsTemplateChangesIt(String before, String after, String sent) {
        String setting = ",\"MasterUserPassword\":\"";
        Created created = createInstance("{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":2"
                + (before == null ? "" : setting + before + "\"") + "}");

        updateInstance(created, "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":3"
                + (after == null ? "" : setting + after + "\"") + "}");

        verify(rdsService).modifyDbInstance(eq(created.id()), eq(sent), isNull(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class), any(), any(), any(), any());
    }

    /** Dropped or as it was, IAM database authentication is not sent, and the instance keeps what it has. */
    @ParameterizedTest
    @CsvSource({"true, , ", "true, true, ", ", , ", "true, false, false", "false, true, true", ", true, true"})
    void anUpdateSendsIamSignInOnlyWhenItsTemplateChangesIt(String before, String after, Boolean sent) {
        String setting = ",\"EnableIAMDatabaseAuthentication\":";
        Created created = createInstance("{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":2"
                + (before == null ? "" : setting + before) + "}");

        updateInstance(created, "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":3"
                + (after == null ? "" : setting + after) + "}");

        ArgumentCaptor<Boolean> iamAuthentication = ArgumentCaptor.forClass(Boolean.class);
        verify(rdsService).modifyDbInstance(eq(created.id()), any(), iamAuthentication.capture(), any(), any(), any(),
                any(), any(), any(DbInstanceSettings.class), any(), any(), any(), any());
        assertEquals(sent, iamAuthentication.getValue());
    }

    @Test
    void aManagedPasswordChangeOnAnUpdateIsRefusedBeforeAnythingChanges() {
        Created created = createInstance(PLAIN);

        StackResource refused = updateInstance(created, """
                {"Engine":"postgres","ManageMasterUserPassword":true}
                """);

        assertTrue(refused.getStatusReason().contains("ManageMasterUserPassword cannot change"),
                refused.getStatusReason());
        assertInstanceUntouched();
    }

    @Test
    void aClusterIsCreatedWithItsManagedMasterPasswordAndSecretKey() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ManageMasterUserPassword":true,"MasterUserSecret":{"KmsKeyId":"alias/secret"}}
                """);

        verify(rdsService).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), eq(true), eq("alias/secret"), any(),
                anyBoolean(), any(), anyBoolean(), any(), isNull(), isNull());
    }

    @Test
    void aStorageEncryptedChangeCreatesTheReplacementAndDeletesTheOldInstanceOnlyOnCommit() {
        // Dropping StorageEncrypted: true is the change to an unencrypted instance, which AWS can
        // only make by creating another one.
        Created replaced = replaceEncryptedInstance();

        String replacement = replaced.resource().getPhysicalId();
        assertEquals(new CreateRequest(replacement, List.of(), DbInstanceSettings.defaults()),
                replaced.requests().get(1));
        assertInstanceUntouched();
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbInstance(any());
        assertEquals(replaced.id(), provisioner.updateCleanupPhysicalId(replaced.resource()));

        assertTrue(provisioner.completeUpdate(replaced.resource(), "us-east-1").complete());

        verify(rdsService).deleteDbInstance(replaced.id(), "us-east-1");
        assertEquals("false", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aRolledBackReplacementIsDeletedAndTheRecordFollowsTheOldInstanceBack() {
        Created replaced = replaceEncryptedInstance();
        String replacement = replaced.resource().getPhysicalId();

        assertTrue(provisioner.rollbackUpdate(replaced.resource()));

        assertEquals(replaced.id(), replaced.resource().getPhysicalId());
        verify(rdsService).deleteDbInstance(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbInstance(replaced.id(), "us-east-1");
        assertEquals("true", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aReplacementWhoseDeleteFailsStillLeavesTheRecordWithTheOldInstance() {
        // The resource names the old instance again before the delete is tried, so the rollback is
        // done, and the next cleanup deletes the replacement.
        Created replaced = replaceEncryptedInstance();
        String replacement = replaced.resource().getPhysicalId();
        doThrow(new AwsException("InvalidDBInstanceState", "DB instance is busy.", 400))
                .when(rdsService).deleteDbInstance(replacement, "us-east-1");

        assertTrue(provisioner.rollbackUpdate(replaced.resource()));

        assertEquals(replaced.id(), replaced.resource().getPhysicalId());
        assertEquals(replacement, provisioner.updateCleanupPhysicalId(replaced.resource()));
        assertEquals("true", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aCustomNamedInstanceRefusesAStorageEncryptedChange() {
        Created created = createInstance("{\"DBInstanceIdentifier\":\"mydb\",\"Engine\":\"postgres\"}");

        StackResource r = updateInstance(created, """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","StorageEncrypted":true}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mydb and update the stack again."));
        assertEquals(1, created.requests().size());
        assertEquals(0, modifyCalls());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        ENCRYPTED + " | " + ENCRYPTED + " | true | false",
        ENCRYPTED + " | " + PLAIN + " | true | true",
        ENCRYPTED_BY_PARAMETER + " | " + ENCRYPTED_BY_PARAMETER + " | false | true"
    })
    void anInstanceFromBeforeStorageEncryptedWasRecordedIsComparedWithThePreviousTemplate(
            String template, String updated, String encryptedNow, boolean replaced) {
        // Its template said true, but nothing records that, so the update reads the previous template,
        // resolved with the parameters it was deployed with: keeping true keeps the instance, dropping
        // it, or turning the parameter it reads to false, replaces the instance.
        Created result = updateThroughParameter(template, updated, "true", encryptedNow,
                created -> created.resource().getAttributes().remove(ENCRYPTION_ATTR));

        assertEquals(replaced, !result.id().equals(result.resource().getPhysicalId()));
        assertEquals(String.valueOf(!replaced), result.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void deleteDelegatesToRdsServiceForEachRdsType() {
        // Stack deletion tears down RDS resources via the physical id set at provision time.
        provisioner.delete("AWS::RDS::DBInstance", "mydb", "us-east-1");
        verify(rdsService).deleteDbInstance("mydb", "us-east-1");

        provisioner.delete("AWS::RDS::DBCluster", "mycluster", "us-east-1");
        verify(rdsService).deleteDbCluster("mycluster", "us-east-1");

        provisioner.delete("AWS::RDS::DBSubnetGroup", "my-subnet-group", "us-east-1");
        verify(rdsService).deleteDbSubnetGroup("my-subnet-group", "us-east-1");

        provisioner.delete("AWS::RDS::DBParameterGroup", "my-pg", "us-east-1");
        verify(rdsService).deleteDbParameterGroup("my-pg", "us-east-1");

        provisioner.delete("AWS::RDS::DBClusterParameterGroup", "my-cpg", "us-east-1");
        verify(rdsService).deleteDbClusterParameterGroup("my-cpg", "us-east-1");

        provisioner.delete("AWS::RDS::DBProxy", "app-proxy", "us-east-1");
        verify(rdsService).deleteDbProxy("app-proxy", "us-east-1");

        provisioner.delete("AWS::RDS::DBProxyTargetGroup",
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-abc", "us-east-1");
        verify(rdsService).clearDbProxyTargetGroupByArn(
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-abc", "us-east-1");
    }

    @Test
    void targetGroupDeleteIsIdempotentWhenProxyDeletionAlreadyRemovedIt() {
        String targetGroupArn =
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-already-gone";
        Mockito.doThrow(new AwsException("DBProxyTargetGroupNotFoundFault",
                "target group not found", 404))
                .when(rdsService).clearDbProxyTargetGroupByArn(targetGroupArn, "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete(
                "AWS::RDS::DBProxyTargetGroup", targetGroupArn, "us-east-1"));
        verify(rdsService).clearDbProxyTargetGroupByArn(targetGroupArn, "us-east-1");
    }

    @Test
    void provisionsDbProxyFromCrossStackSplitSubnetImport() {
        importResolver = name -> "VpcSubnets".equals(name) ? "subnet-a,subnet-b" : null;
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("my-proxy");
        when(proxy.getDbProxyArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db-proxy:my-proxy");
        when(rdsService.createDbProxy(any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"my-proxy","EngineFamily":"POSTGRESQL",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "Auth":[{"AuthScheme":"SECRETS","SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db"}],
                 "VpcSubnetIds":{"Fn::Split":[",",{"Fn::ImportValue":"VpcSubnets"}]}}
                """);

        ArgumentCaptor<List<String>> subnets = ArgumentCaptor.forClass(List.class);
        verify(rdsService).createDbProxy(eq("my-proxy"), eq("POSTGRESQL"), anyBoolean(), anyBoolean(),
                any(), any(), subnets.capture(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                isNull(), isNull());
        assertEquals(List.of("subnet-a", "subnet-b"), subnets.getValue());
    }

    // ── Tags of AWS::RDS::DBInstance and AWS::RDS::DBCluster ──

    private static final String TAGS_ATTR = "__FlociDbTags";
    private static final String UNDO_ATTR = "__FlociDbTagsUndo";
    private static final String DB_ARN = "arn:aws:rds:us-east-1:000000000000:db:tagged";
    private static final String CLUSTER_ARN = "arn:aws:rds:us-east-1:000000000000:cluster:tagged";
    private static final String DEV_TAGS = "{\"Engine\":\"postgres\",\"Tags\":["
            + "{\"Key\":\"env\",\"Value\":\"dev\"},{\"Key\":\"team\",\"Value\":\"a\"}]}";
    private static final String PROD_TAGS = "{\"Engine\":\"postgres\",\"Tags\":["
            + "{\"Key\":\"env\",\"Value\":\"prod\"},{\"Key\":\"owner\",\"Value\":\"b\"}]}";
    private static final String PROD_KEEPING_TEAM = "{\"Engine\":\"postgres\",\"Tags\":["
            + "{\"Key\":\"env\",\"Value\":\"prod\"},{\"Key\":\"team\",\"Value\":\"a\"}]}";
    private static final Map<String, String> DEV = Map.of("env", "dev", "team", "a");
    private static final Map<String, String> PROD = Map.of("env", "prod", "owner", "b");
    private static final String DEV_RECORD = "{\"env\":\"dev\",\"team\":\"a\"}";
    private static final String PROD_RECORD = "{\"env\":\"prod\",\"owner\":\"b\"}";

    /** The tags RdsService holds for the resource a test works on, as {@link #holdTags} changes them. */
    private Map<String, String> stored;
    /** While set, the stored tags refuse a change, as a store that refuses the write does. */
    private final AtomicBoolean refuseTagWrites = new AtomicBoolean();

    /**
     * RdsService holds {@code initial} as the tags of {@code arn} and changes them as {@code replaceTags} does:
     * the keys it removes go, the ones it sets are set, and the answer is the tags from before.
     */
    private void holdTags(String arn, Map<String, String> initial) {
        stored = new LinkedHashMap<>(initial);
        when(rdsService.replaceTags(eq(arn), any(), any())).thenAnswer(invocation -> {
            if (refuseTagWrites.get()) {
                throw new AwsException("DBInstanceNotFound", "DB instance not found.", 404);
            }
            Map<String, String> before = Map.copyOf(stored);
            Collection<String> removed = invocation.getArgument(2);
            removed.forEach(stored::remove);
            stored.putAll(invocation.<Map<String, String>>getArgument(1));
            return before;
        });
    }

    /** The names of the tag writes the provisioner asked RdsService for, in order, whatever the arguments. */
    private List<String> tagWrites() {
        return Mockito.mockingDetails(rdsService).getInvocations().stream()
                .map(invocation -> invocation.getMethod().getName())
                .filter(name -> name.equals("addTagsToResource") || name.equals("removeTagsFromResource")
                        || name.equals("replaceTags"))
                .toList();
    }

    /** A created instance that RdsService has on file under {@link #DB_ARN}, holding {@code initial}. */
    private Created createInstanceHolding(String json, Map<String, String> initial) {
        Created created = createInstance(json);
        when(created.onFile().getDbInstanceArn()).thenReturn(DB_ARN);
        holdTags(DB_ARN, initial);
        return created;
    }

    @Test
    void aDbInstanceIsCreatedWithItsTagsAtTheFirstWrite() {
        Created created = createInstance(DEV_TAGS);

        assertEquals(List.of(DEV), createdTags);
        assertEquals(List.of(), tagWrites(), "the tags went in with the create, not after it");
        assertEquals(DEV_RECORD, created.resource().getAttributes().get(TAGS_ATTR));
    }

    @Test
    void aDbInstanceWithoutTagsIsCreatedWithAnEmptyMapAndIsNeverTagged() {
        Created created = createInstance(PLAIN);

        assertEquals(List.of(Map.of()), createdTags);
        assertEquals(List.of(), tagWrites());
        assertFalse(created.resource().getAttributes().containsKey(TAGS_ATTR), "nothing was declared to record");
    }

    @Test
    void theTagsOfADbInstanceResolveParametersBeforeTheyAreStored() {
        parameters = Map.of("Env", "staging");

        createInstance("{\"Engine\":\"postgres\",\"Tags\":[{\"Key\":\"env\",\"Value\":{\"Ref\":\"Env\"}}]}");

        assertEquals(List.of(Map.of("env", "staging")), createdTags);
    }

    @Test
    void aTagsOnlyUpdateChangesTheTagsInPlaceInOneWriteAndKeepsTheInstance() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);

        StackResource r = updateInstance(created, PROD_TAGS);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(created.id(), r.getPhysicalId(), "no replacement");
        assertEquals(1, createdTags.size(), "no second instance was created");
        verify(rdsService).replaceTags(DB_ARN, PROD, List.of("team"));
        assertEquals(List.of("replaceTags"), tagWrites(), "one commit, not an add and a remove");
        assertEquals(PROD, stored);
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
        assertEquals(PROD_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR + "Prior"), "kept for a rollback");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void anUpdateThatLeavesTheTagsAloneWritesNone() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);

        StackResource r = updateInstance(created, DEV_TAGS);

        assertEquals(List.of(), tagWrites());
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
    }

    @Test
    void aTemplateThatDropsItsTagsRemovesThemAndLeavesOnesAddedOutsideTheStack() {
        Created created = createInstanceHolding(DEV_TAGS, Map.of("env", "dev", "team", "a", "outside", "x"));

        StackResource r = updateInstance(created, PLAIN);

        verify(rdsService).replaceTags(DB_ARN, Map.of(), List.of("env", "team"));
        assertEquals(Map.of("outside", "x"), stored);
        assertEquals("{}", r.getAttributes().get(TAGS_ATTR));
    }

    @Test
    void aTagTheUpdateDoesNotChangeIsLeftAsItIsEvenWhenItWasChangedOutsideTheStack() {
        Created created = createInstanceHolding(DEV_TAGS, Map.of("env", "dev", "team", "hand"));

        updateInstance(created, PROD_KEEPING_TEAM);

        assertEquals(Map.of("env", "prod", "team", "hand"), stored);
    }

    /** The previous properties then have those of the refused update beside them, which never got to its tags. */
    @Test
    void theTagsOfARefusedUpdateAreSetByTheNextOne() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);
        StackResource left = created.resource();
        left.getAttributes().put("__FlociHandlerUndoOwed", "true");

        updateInstance(created.updatedBy(left, PROD_TAGS), PROD_TAGS);

        assertEquals(PROD, stored);
    }

    /** What a failed update added stands beside the previous properties, and a value it changed does not. */
    @Test
    void theNextUpdatePutsBackTheTagsThatAFailedOneLeft() {
        Created created = createInstanceHolding(DEV_TAGS, PROD);
        StackResource left = created.resource();
        left.getAttributes().put("__FlociHandlerUndoOwed", "true");

        updateInstance(created.updatedBy(left, DEV_TAGS.replace("[", "[{\"Key\":\"owner\",\"Value\":\"b\"},")),
                DEV_TAGS);

        assertEquals(DEV, stored);
    }

    @Test
    void aRollbackPutsTheTagsBackAndIsCompleteWhenTheyWereAllTheUpdateChanged() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);
        StackResource r = updateInstance(created, PROD_TAGS);
        assertEquals(PROD, stored);
        assertTrue(r.getAttributes().containsKey(UNDO_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(DEV, stored);
        assertEquals(List.of("replaceTags", "replaceTags"), tagWrites(), "the update and its undo, one commit each");
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
    }

    @Test
    void aRollbackLeavesATagAddedOutsideTheStackThatTheUpdateThenDeclaredAsItsOwn() {
        String declaresTeam = "{\"Engine\":\"postgres\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}";
        String alsoDeclaresK = "{\"Engine\":\"postgres\",\"Tags\":["
                + "{\"Key\":\"team\",\"Value\":\"a\"},{\"Key\":\"K\",\"Value\":\"Y\"}]}";
        Created created = createInstanceHolding(declaresTeam, Map.of("team", "a", "K", "X"));
        StackResource r = updateInstance(created, alsoDeclaresK);
        assertEquals(Map.of("team", "a", "K", "Y"), stored);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(Map.of("team", "a", "K", "X"), stored, "the outside value is back, not removed");
    }

    @Test
    void aRollbackPutsBackAnOutsideValueThatChangedBetweenProvisionsAndNotTheOneTheTemplateHeld() {
        Created created = createInstanceHolding(DEV_TAGS, Map.of("env", "hand", "team", "a"));
        StackResource r = updateInstance(created, PROD_TAGS);
        assertEquals(Map.of("env", "prod", "owner", "b"), stored);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(Map.of("env", "hand", "team", "a"), stored);
    }

    @Test
    void aRollbackThatCannotRestoreTheTagsKeepsWhatItOwesAndAnotherTryFinishes() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);
        StackResource r = updateInstance(created, PROD_TAGS);
        refuseTagWrites.set(true);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("DBInstanceNotFound", failure.getErrorCode());
        assertEquals(PROD, stored);
        assertEquals(PROD_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR + "Prior"), "a retried rollback tries again");
        assertTrue(r.getAttributes().containsKey(UNDO_ATTR));

        refuseTagWrites.set(false);
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(DEV, stored);
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR));
    }

    @Test
    void anUpdateThatFailsAfterChangingTheTagsPutsBackWhatEachTagHeld() {
        String groupsAndDev = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-first\"],\"Tags\":["
                + "{\"Key\":\"env\",\"Value\":\"dev\"},{\"Key\":\"team\",\"Value\":\"a\"}]}";
        String groupsAndProd = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-second\"],\"Tags\":["
                + "{\"Key\":\"env\",\"Value\":\"prod\"},{\"Key\":\"owner\",\"Value\":\"b\"}]}";
        Created created = createInstance(groupsAndDev, "sg-first");
        when(created.onFile().getDbInstanceArn()).thenReturn(DB_ARN);
        holdTags(DB_ARN, Map.of("env", "hand", "team", "a", "outside", "x"));
        doThrow(new AwsException("InvalidParameterValue", "No such group.", 400))
                .when(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", created.id(), List.of("sg-second"));

        StackResource r = updateInstance(created, groupsAndProd);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals(List.of("replaceTags"), tagWrites());
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(Map.of("env", "hand", "team", "a", "outside", "x"), stored);
    }

    @Test
    void aReplacementInstanceIsCreatedWithTheNewTagsAndTheDisplacedOneIsNeverRetagged() {
        Created created = createInstance("{\"Engine\":\"postgres\",\"StorageEncrypted\":true,\"Tags\":["
                + "{\"Key\":\"env\",\"Value\":\"dev\"},{\"Key\":\"team\",\"Value\":\"a\"}]}");

        StackResource replaced = updateInstance(created, PROD_TAGS);

        assertNotEquals(created.id(), replaced.getPhysicalId());
        assertEquals(List.of(DEV, PROD), createdTags);
        assertEquals(List.of(), tagWrites());
        assertEquals(PROD_RECORD, replaced.getAttributes().get(TAGS_ATTR));

        assertTrue(provisioner.rollbackUpdate(replaced));

        assertEquals(created.id(), replaced.getPhysicalId());
        assertEquals(List.of(), tagWrites(), "the displaced instance kept its tags, so there is nothing to put back");
        assertEquals(DEV_RECORD, replaced.getAttributes().get(TAGS_ATTR));
    }

    @Test
    void aDbClusterIsCreatedWithItsTagsAtTheFirstWrite() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
                 "MasterUserPassword":"secret","Tags":[{"Key":"env","Value":"dev"},{"Key":"team","Value":"a"}]}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).createDbCluster("tagged", "aurora-postgresql", null, "admin", "secret", null, false,
                null, null, null, false, "us-east-1", null, null, null, false, null, null, false, null, false, DEV,
                null, null);
        assertEquals(List.of(), tagWrites(), "the tags went in with the create, not after it");
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR));
    }

    @Test
    void aDbClusterWithoutTagsIsNeverTagged() {
        createDbClusterEchoesRequestedId();

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(List.of(), tagWrites());
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR));
    }

    /** An UpdateStack of the cluster "tagged", which holds {@code initial} and was last provisioned with DEV. */
    private StackResource updateTaggedCluster(String json, Map<String, String> initial) {
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster("tagged", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("tagged");
        when(reconciled.getDbClusterArn()).thenReturn(CLUSTER_ARN);
        when(rdsService.modifyDbCluster(eq("tagged"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(reconciled);
        holdTags(CLUSTER_ARN, initial);
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1", "tagged",
                Map.of("DBClusterIdentifier", "tagged", TAGS_ATTR, DEV_RECORD));
    }

    private static final String CLUSTER_PROD = """
            {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
             "MasterUserPassword":"secret","Tags":[{"Key":"env","Value":"prod"},{"Key":"owner","Value":"b"}]}
            """;

    @Test
    void aTagsOnlyUpdateChangesADbClusterTagsInPlaceInOneWriteAndKeepsTheCluster() {
        StackResource r = updateTaggedCluster(CLUSTER_PROD, DEV);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals("tagged", r.getPhysicalId(), "no replacement");
        verify(rdsService).replaceTags(CLUSTER_ARN, PROD, List.of("team"));
        assertEquals(List.of("replaceTags"), tagWrites());
        assertEquals(PROD, stored);
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertEquals(PROD_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR + "Prior"), "kept for a rollback");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aRollbackPutsADbClusterTagsBackAsTheyWere() {
        StackResource r = updateTaggedCluster(CLUSTER_PROD, Map.of("env", "hand", "team", "a", "outside", "x"));
        assertEquals(Map.of("env", "prod", "owner", "b", "outside", "x"), stored);

        // The tags were all the update changed, so the rollback is complete.
        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(Map.of("env", "hand", "team", "a", "outside", "x"), stored);
        assertEquals(DEV_RECORD, r.getAttributes().get(TAGS_ATTR));
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
    }

    @Test
    void aCommittedUpdateDropsWhatARollbackWouldHavePutBack() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);
        StackResource r = updateInstance(created, PROD_TAGS);
        assertTrue(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertTrue(r.getAttributes().containsKey(UNDO_ATTR));

        provisioner.completeUpdate(r, "us-east-1");

        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
        assertEquals(PROD_RECORD, r.getAttributes().get(TAGS_ATTR));
    }

    // ── In-place rollback of AWS::RDS::DBCluster ──

    private static final String CLUSTER_PLAIN = """
            {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
             "MasterUserPassword":"secret"}
            """;

    /**
     * An UpdateStack of the cluster "tagged" to {@code json}. RdsService has it with the settings {@code before} gives
     * when the update starts and, when the update ends, those {@code after} then changes.
     */
    private StackResource updateCluster(String json, Consumer<DbCluster> before, Consumer<DbCluster> after) {
        DbCluster atStart = mock(DbCluster.class);
        before.accept(atStart);
        DbCluster atEnd = mock(DbCluster.class);
        before.accept(atEnd);
        after.accept(atEnd);
        when(rdsService.getDbCluster("tagged", "us-east-1")).thenReturn(atStart, atEnd);
        DbCluster modified = mock(DbCluster.class);
        before.accept(modified);
        when(modified.getDbClusterIdentifier()).thenReturn("tagged");
        when(modified.getDbClusterArn()).thenReturn(CLUSTER_ARN);
        when(rdsService.modifyDbCluster(eq("tagged"), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), eq("us-east-1"), any())).thenReturn(modified);
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1", "tagged",
                Map.of("DBClusterIdentifier", "tagged"));
    }

    @Test
    void aRollbackOfAClusterUpdateThatChangedNothingIsComplete() {
        StackResource r = updateCluster(CLUSTER_PLAIN, cluster -> { }, cluster -> { });
        Mockito.clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService, times(1)).setDbClusterRequestSettings(any(), any(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackOfAClusterUpdateThatOnlyChangedItsGroupsPutsThemBackAndIsComplete() {
        StackResource r = updateCluster("""
                {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
                 "MasterUserPassword":"secret","VpcSecurityGroupIds":["sg-second"]}
                """, cluster -> when(cluster.getVpcSecurityGroupIds()).thenReturn(List.of("sg-first")), cluster -> { });

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setDbClusterRequestSettings("tagged", "us-east-1", List.of("sg-first"), null, null);
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aClusterRollbackThatCannotPutTheGroupsBackFailsAndKeepsWhatItOwes() {
        StackResource r = updateCluster("""
                {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
                 "MasterUserPassword":"secret","VpcSecurityGroupIds":["sg-second"]}
                """, cluster -> when(cluster.getVpcSecurityGroupIds()).thenReturn(List.of("sg-first")), cluster -> { });
        doThrow(new AwsException("DBClusterNotFoundFault", "DB cluster not found.", 404))
                .when(rdsService).setDbClusterRequestSettings("tagged", "us-east-1", List.of("sg-first"), null, null);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("DBClusterNotFoundFault", failure.getErrorCode());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }

    // ── What a committed update leaves for a later rollback ──

    @Test
    void aCommittedInstanceUpdateLeavesNothingForALaterRollbackToRestore() {
        Created created = createInstanceHolding(DEV_TAGS, DEV);
        StackResource r = updateInstance(created, PROD_TAGS);
        assertTrue(r.getAttributes().containsKey(UNDO_ATTR));
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR));

        provisioner.completeUpdate(r, "us-east-1");
        Mockito.clearInvocations(rdsService);
        provisioner.rollbackUpdate(r);

        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
        assertEquals(List.of(), tagWrites(), "the old tags are not put back by a rollback of some later update");
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
        assertEquals(PROD, stored);
    }

    @Test
    void aCommittedClusterUpdateLeavesNothingForALaterRollbackToRestore() {
        StackResource r = updateTaggedCluster(CLUSTER_PROD, DEV);
        assertTrue(r.getAttributes().containsKey(UNDO_ATTR));
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR));

        provisioner.completeUpdate(r, "us-east-1");
        Mockito.clearInvocations(rdsService);
        provisioner.rollbackUpdate(r);

        assertFalse(r.getAttributes().containsKey(UNDO_ATTR));
        assertFalse(r.getAttributes().containsKey(TAGS_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
        assertEquals(List.of(), tagWrites(), "the old tags are not put back by a rollback of some later update");
        verify(rdsService, never()).setDbClusterRequestSettings(any(), any(), any(), any(), any());
        assertEquals(PROD, stored);
    }

    @Test
    void aCommittedClusterGroupChangeIsNotUndoneByALaterRollback() {
        StackResource r = updateCluster("""
                {"DBClusterIdentifier":"tagged","Engine":"aurora-postgresql","MasterUsername":"admin",
                 "MasterUserPassword":"secret","VpcSecurityGroupIds":["sg-second"]}
                """, cluster -> when(cluster.getVpcSecurityGroupIds()).thenReturn(List.of("sg-first")), cluster -> { });
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR));

        provisioner.completeUpdate(r, "us-east-1");
        Mockito.clearInvocations(rdsService);
        provisioner.rollbackUpdate(r);

        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
        verify(rdsService, never()).setDbClusterRequestSettings(any(), any(), any(), any(), any());
    }
}
