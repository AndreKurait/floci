package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStoredSettings;
import io.floci.aws.services.rds.model.LogExportChanges;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The backup, storage, monitoring and placement settings of {@code AWS::RDS::DBInstance}: a create sends what the
 * template declares, an update what it changed, and a failed update puts back what the instance had.
 */
class RdsInstanceSettingsCfnProvisionerTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/metrics";
    private static final String SETTINGS = """
            {"Engine":"postgres","AllocatedStorage":50,"BackupRetentionPeriod":7,
             "PreferredBackupWindow":"01:00-02:00","PreferredMaintenanceWindow":"sun:03:00-sun:04:00",
             "CopyTagsToSnapshot":true,"MonitoringInterval":60,"MonitoringRoleArn":"%s",
             "EnablePerformanceInsights":true,"PerformanceInsightsRetentionPeriod":31,
             "EngineLifecycleSupport":"open-source-rds-extended-support-disabled",
             "EnableCloudwatchLogsExports":["postgresql","upgrade"],"MaxAllocatedStorage":200,"StorageType":"GP3",
             "LicenseModel":"postgresql-license","Iops":12000,"StorageThroughput":500,
             "DatabaseInsightsMode":"standard","AvailabilityZone":"us-east-1b","MultiAZ":true,
             "OptionGroupName":"options","AutoMinorVersionUpgrade":false,"Port":6000}""".formatted(ROLE);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RdsService rds = mock(RdsService.class, call -> switch (call.getMethod().getName()) {
        case "createDbInstance" -> created(call.getArgument(0));
        case "modifyDbInstance", "setInstancePromotionTier" -> onFile();
        default -> Mockito.RETURNS_DEFAULTS.answer(call);
    });
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final DbInstance onFile = new DbInstance();
    private CfnResourceDispatcher provisioner;

    private DbInstance onFile() {
        return onFile;
    }

    private DbInstance created(String id) {
        onFile.setDbInstanceIdentifier(id);
        return onFile;
    }

    @BeforeEach
    void setUp() {
        onFile.setAllocatedStorage(50);
        when(rds.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        provisioner = CfnProvisionerFixture.builder().ssm(mock(SsmService.class)).objectMapper(mapper)
                .rds(rds, operationCaller).build();
    }

    @Test
    void aCreateSendsEverySettingTheTemplateDeclares() {
        create(SETTINGS);

        List<Object> sent = arguments("createDbInstance").getFirst();
        assertEquals("us-east-1b", sent.get(12));
        assertEquals(true, sent.get(13));
        assertEquals("options", sent.get(18));
        assertEquals(false, sent.get(20));
        assertEquals(new DbInstanceSettings(null, null, 7, "01:00-02:00", "sun:03:00-sun:04:00", true, 60, ROLE, true,
                31, "open-source-rds-extended-support-disabled", List.of("postgresql", "upgrade"), null, 200, "gp3",
                null, "postgresql-license", 12000, 500, null, "standard"), sent.get(21));
        assertEquals(6000, sent.get(23));
        verify(operationCaller).requireMayPassRoles("rds:CreateDBInstance", Map.of("MonitoringRoleArn", ROLE),
                "us-east-1");
    }

    @Test
    void anUpdateSendsOnlyWhatTheTemplateChanged() {
        StackResource created = create(SETTINGS);

        update(created, SETTINGS, SETTINGS.replace("\"BackupRetentionPeriod\":7", "\"BackupRetentionPeriod\":14")
                .replace("\"MultiAZ\":true", "\"MultiAZ\":false").replace("\"Port\":6000", "\"Port\":6001")
                .replace("\"OptionGroupName\":\"options\"", "\"OptionGroupName\":\"others\"")
                .replace("\"AutoMinorVersionUpgrade\":false", "\"AutoMinorVersionUpgrade\":true"));

        List<Object> sent = arguments("modifyDbInstance").getFirst();
        assertEquals("others", sent.get(5));
        assertEquals(true, sent.get(7));
        assertEquals(new DbInstanceSettings(null, null, 14, null, null, null), sent.get(8));
        assertEquals(new DbInstanceScalingChanges(null, null, null, null, false, 6001), sent.get(10));
        verify(operationCaller, never()).requireMayPassRoles(eq("rds:ModifyDBInstance"), anyMap(), anyString());
    }

    /** The storage limit goes to the storage there is, which turns autoscaling off, and the log types are turned off. */
    @Test
    void anUpdateThatDropsTheSettingsLeavesAllButTheStorageLimitAndTheLogTypes() {
        StackResource created = create(SETTINGS);

        update(created, SETTINGS, """
                {"Engine":"postgres","AllocatedStorage":50,"AvailabilityZone":"us-east-1b"}""");

        List<Object> sent = arguments("modifyDbInstance").getFirst();
        assertEquals(new DbInstanceSettings(null, null, null, null, null, null, null, null, null, null, null, null,
                new LogExportChanges(List.of(), List.of("postgresql", "upgrade")), 50, null, null, null, null, null),
                sent.get(8));
        assertEquals(DbInstanceScalingChanges.unchanged(), sent.get(10));
    }

    /** Storage grows by 10 percent at least, so a limit equal to the declared size would be below it. */
    @ParameterizedTest
    @CsvSource({"52, 55", "80, 80"})
    void aDroppedStorageLimitFollowsTheStorageTheSameUpdateSets(int declared, int limit) {
        StackResource created = create(SETTINGS);

        update(created, SETTINGS, SETTINGS.replace("\"MaxAllocatedStorage\":200,", "")
                .replace("\"AllocatedStorage\":50", "\"AllocatedStorage\":" + declared));

        DbInstanceSettings sent = (DbInstanceSettings) arguments("modifyDbInstance").getFirst().get(8);
        assertEquals(limit, sent.maxAllocatedStorage());
    }

    /** RDS judges a storage type with its IOPS and throughput, and Performance Insights with its retention. */
    @Test
    void anUpdateSendsTheSettingsThatAreJudgedTogetherTogether() {
        StackResource created = create(SETTINGS);

        update(created, SETTINGS, SETTINGS.replace("\"StorageType\":\"GP3\"", "\"StorageType\":\"io2\"")
                .replace("\"PerformanceInsightsRetentionPeriod\":31", "\"PerformanceInsightsRetentionPeriod\":62"));

        DbInstanceSettings sent = (DbInstanceSettings) arguments("modifyDbInstance").getFirst().get(8);
        assertEquals(List.of("io2", 12000, 500, true, 62), List.of(sent.storageType(), sent.iops(),
                sent.storageThroughput(), sent.performanceInsightsEnabled(), sent.performanceInsightsRetentionPeriod()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"AvailabilityZone\":\"us-east-1a\"                  | \"AvailabilityZone\":\"us-east-1c\" | true",
            "\"AvailabilityZone\":\"us-east-1a\"                  | \"MultiAZ\":false                   | true",
            "\"MultiAZ\":false                                    | \"AvailabilityZone\":\"us-east-1a\" | true",
            "\"AvailabilityZone\":\"us-east-1a\"                  | \"MultiAZ\":true                    | false",
            "\"AvailabilityZone\":\"us-east-1a\",\"MultiAZ\":true | \"AvailabilityZone\":\"us-east-1a\" | false"})
    void anInstanceMovesToAnotherZoneByReplacementUnlessMultiAzDropsTheZone(String before, String after,
                                                                            boolean replaces) {
        String first = "{\"Engine\":\"postgres\"," + before + "}";
        StackResource created = create(first);

        StackResource updated = update(created, first, "{\"Engine\":\"postgres\"," + after + "}");

        if (replaces) {
            assertNotEquals(created.getPhysicalId(), updated.getPhysicalId());
        } else {
            assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        }
        assertEquals(replaces ? 2 : 1, arguments("createDbInstance").size());
        assertEquals(replaces ? 0 : 1, arguments("modifyDbInstance").size());
    }

    @Test
    void aMonitoringRoleTheStackMayNotPassFailsItBeforeAnythingIsCreatedOrChanged() {
        doThrow(new AwsException("AccessDenied", "may not pass the role", 403)).when(operationCaller)
                .requireMayPassRoles(anyString(), anyMap(), anyString());

        StackResource refused = provision(SETTINGS, null, null, Map.of());
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("may not pass the role"), refused.getStatusReason());
        assertEquals(List.of(), arguments("createDbInstance"));

        String plain = "{\"Engine\":\"postgres\"}";
        StackResource created = create(plain);
        StackResource unchanged = provision(SETTINGS.replace("\"AvailabilityZone\":\"us-east-1b\",", ""),
                created.getPhysicalId(), plain, created.getAttributes());
        assertTrue(unchanged.getStatusReason().contains("may not pass the role"), unchanged.getStatusReason());
        assertEquals(List.of(), arguments("modifyDbInstance"));
    }

    @Test
    void thePromotionTierIsSetOnCreateAndUpdateWhenItDiffers() {
        String template = "{\"Engine\":\"postgres\",\"PromotionTier\":%d}";
        onFile.setPromotionTier(1);

        StackResource created = create(template.formatted(1));
        verify(rds, never()).setInstancePromotionTier(any(), any(), anyInt());

        update(created, template.formatted(1), template.formatted(5));
        verify(rds).setInstancePromotionTier("us-east-1", created.getPhysicalId(), 5);

        StackResource refused = provision(template.formatted(16), null, null, Map.of());
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(1, arguments("createDbInstance").size());
    }

    @Test
    void aRollbackPutsBackTheSettingsTheInstanceHad() {
        String before = "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":3}";
        StackResource created = create(before);
        onFile.setBackupRetentionPeriod(3);
        onFile.setMultiAz(false);
        DbInstanceStoredSettings prior = DbInstanceStoredSettings.of(onFile);
        when(rds.modifyDbInstance(any(), any(), any(), any(), any(), any(), any(), any(), any(DbInstanceSettings.class),
                any(), any(), any())).thenAnswer(call -> {
                    onFile.setBackupRetentionPeriod(9);
                    onFile.setMultiAz(true);
                    onFile.setMonitoringRoleArn(ROLE);
                    return onFile;
                });
        StackResource updated = update(created, before, """
                {"Engine":"postgres","BackupRetentionPeriod":9,"MultiAZ":true,"MonitoringInterval":60,
                 "MonitoringRoleArn":"%s"}""".formatted(ROLE));

        assertTrue(provisioner.rollbackUpdate(updated), "the settings were all the update changed");

        verify(rds).restoreDbInstanceSettings("us-east-1", created.getPhysicalId(), prior);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, true", "'', true"})
    void aDeleteKeepsTheAutomatedBackupsTheTemplateSaysToKeep(String declared, boolean deletesBackups) {
        StackResource created = create(declared.isEmpty() ? "{\"Engine\":\"postgres\"}"
                : "{\"Engine\":\"postgres\",\"DeleteAutomatedBackups\":" + declared + "}");
        created.setResourceType("AWS::RDS::DBInstance");

        provisioner.delete(created, "us-east-1");

        if (deletesBackups) {
            verify(rds).deleteDbInstance(created.getPhysicalId(), "us-east-1");
        } else {
            verify(rds).deleteDbInstance(created.getPhysicalId(), "us-east-1", false);
        }
    }

    private StackResource create(String json) {
        StackResource created = provision(json, null, null, Map.of());
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        when(rds.getDbInstance(created.getPhysicalId(), "us-east-1")).thenReturn(onFile);
        return created;
    }

    private StackResource update(StackResource created, String before, String after) {
        StackResource updated = provision(after, created.getPhysicalId(), before, created.getAttributes());
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        return updated;
    }

    private StackResource provision(String json, String physicalId, String before, Map<String, String> attributes) {
        return provisioner.provision("Db", "AWS::RDS::DBInstance", mapper.readTree(json), engine(), "us-east-1",
                "000000000000", "my-stack", physicalId, attributes, event -> { },
                before == null ? null : mapper.readTree(before), null, null, engine());
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack", "stack/id", Map.of(),
                Map.of(), Map.of(), Map.<String, Boolean>of(), Map.<String, JsonNode>of(), mapper, name -> null);
    }

    /** What each call of {@code method} the provisioner made was given, in order. */
    private List<List<Object>> arguments(String method) {
        return Mockito.mockingDetails(rds).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals(method))
                .map(Invocation::getArguments).map(Arrays::asList).toList();
    }
}
