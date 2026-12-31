package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.AdditionalStorageVolume;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceEngineOptions;
import io.floci.aws.services.rds.model.DbInstanceEngineState;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStoredSettings;
import io.floci.aws.services.rds.model.LogExportChanges;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.ProcessorFeatures;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.aws.services.rds.model.RequestedStorage;
import io.floci.aws.services.rds.model.StorageVolumeChange;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The backup, storage, monitoring and placement settings of {@code AWS::RDS::DBInstance}: a create sends what the
 * template declares, an update what it changed, and a rollback the same with the two templates swapped. An instance
 * whose template names a source of its data is created from that and then given the settings.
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
    private static final String PLAIN = """
            {"Engine":"postgres","AllocatedStorage":50,"AvailabilityZone":"us-east-1b"}""";
    /** {@link #SETTINGS} with the ones that go to RDS by themselves. */
    private static final String ALL_SETTINGS = SETTINGS.replace("\"Port\":6000", """
            "Port":6000,"DeletionProtection":true,"PubliclyAccessible":true,"PromotionTier":3,"NetworkType":"DUAL",
            "DBParameterGroupName":"params","CACertificateIdentifier":"rds-ca-rsa4096-g1",
            "ProcessorFeatures":[{"Name":"coreCount","Value":"4"},{"Name":"threadsPerCore","Value":"1"}],
            "AdditionalStorageVolumes":[{"VolumeName":"RDSDBDATA2","StorageType":"GP3","AllocatedStorage":"50"}],
            "PerformanceInsightsKMSKeyId":"alias/one\"""");
    /** Another value for each of {@link #ALL_SETTINGS}. */
    private static final String OTHER_SETTINGS = """
            {"Engine":"postgres","AllocatedStorage":50,"BackupRetentionPeriod":14,
             "PreferredBackupWindow":"05:00-06:00","PreferredMaintenanceWindow":"mon:07:00-mon:08:00",
             "CopyTagsToSnapshot":false,"MonitoringInterval":15,"MonitoringRoleArn":"%s-2",
             "EnablePerformanceInsights":false,"PerformanceInsightsRetentionPeriod":62,
             "EngineLifecycleSupport":"open-source-rds-extended-support",
             "EnableCloudwatchLogsExports":["postgresql"],"MaxAllocatedStorage":300,"StorageType":"io2",
             "LicenseModel":"bring-your-own-license","Iops":2000,"DatabaseInsightsMode":"advanced",
             "AvailabilityZone":"us-east-1b","MultiAZ":false,"OptionGroupName":"others",
             "AutoMinorVersionUpgrade":true,"Port":6001,"DeletionProtection":false,"PubliclyAccessible":false,
             "PromotionTier":5,"NetworkType":"IPV4","DBParameterGroupName":"others",
             "ProcessorFeatures":[{"Name":"coreCount","Value":"6"},{"Name":"threadsPerCore","Value":"1"}],
             "AdditionalStorageVolumes":[{"VolumeName":"rdsdbdata3","StorageType":"io2","AllocatedStorage":100}],
             "CACertificateIdentifier":"rds-ca-ecc384-g1","PerformanceInsightsKMSKeyId":"alias/two"}""".formatted(ROLE);

    private static final String ARN = "arn:aws:rds:us-east-1:000000000000:db:db";
    private static final String START = "startDbInstanceAutomatedBackupsReplication";
    private static final String WEST = "\"Engine\":\"postgres\",\"AutomaticBackupReplicationRegion\":\"us-west-2\"";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    /** The replicas of the instance's automated backups, by Region. */
    private final Map<String, DbInstanceAutomatedBackup> replicas = new TreeMap<>();
    private final RdsService rds = mock(RdsService.class, call -> switch (call.getMethod().getName()) {
        case "createDbInstance", "restoreDbInstanceFromDbSnapshot", "restoreDbInstanceFromDbClusterSnapshot" ->
                created(call.getArgument(0));
        case "createDbInstanceReadReplica" ->
                created(call.<ReadReplicaRequest>getArgument(0).dbInstanceIdentifier());
        case "restoreDbInstanceToPointInTime" ->
                created(call.<PointInTimeRestoreRequest>getArgument(0).targetDbInstanceIdentifier());
        case "modifyDbInstance", "setInstancePromotionTier", "setInstanceNetworkType" -> onFile();
        case START -> replicas.put(call.getArgument(0), replica(call.getArgument(2), call.getArgument(3)));
        case "stopDbInstanceAutomatedBackupsReplication" -> replicas.remove(call.<String>getArgument(0));
        case "replicatingBackup" -> Optional.ofNullable(replicas.get(call.<String>getArgument(1)));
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

    private static DbInstanceAutomatedBackup replica(int retentionDays, String kmsKeyId) {
        DbInstanceAutomatedBackup replica = new DbInstanceAutomatedBackup();
        replica.setBackupRetentionPeriod(retentionDays);
        replica.setKmsKeyId(kmsKeyId);
        return replica;
    }

    @BeforeEach
    void setUp() {
        onFile.setDbInstanceArn(ARN);
        onFile.setBackupRetentionPeriod(5);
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
                null, "postgresql-license", 12000, 500, null, "standard", DbInstanceEngineOptions.NONE), sent.get(21));
        assertEquals(6000, sent.get(23));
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

    /** A template that drops the network type leaves the instance the one it has. */
    @Test
    void theNetworkTypeIsCheckedBeforeTheInstanceChangesAndSetWhenItDiffers() {
        String dual = "{\"Engine\":\"postgres\",\"NetworkType\":\"DUAL\",\"DBSubnetGroupName\":\"group\"}";
        StackResource created = create(dual);
        verify(rds).requireInstanceNetworkType("DUAL", null, "group", "us-east-1");
        verify(rds).setInstanceNetworkType("us-east-1", created.getPhysicalId(), "DUAL");

        update(created, dual, dual.replace("\"NetworkType\":\"DUAL\",", ""));
        assertEquals(1, arguments("setInstanceNetworkType").size());

        doThrow(new AwsException("NetworkTypeNotSupported", "no IPv6", 400)).when(rds)
                .requireInstanceNetworkType("DUAL", created.getPhysicalId(), "group", "us-east-1");
        StackResource refused = provision(dual, created.getPhysicalId(), dual.replace("DUAL", "IPV4"),
                created.getAttributes());
        assertEquals("no IPv6", refused.getStatusReason());
        assertEquals(1, arguments("modifyDbInstance").size(), "the refused update changes nothing");
    }

    @Test
    void aRollbackPutsBackEverySettingThePreviousTemplateDeclares() {
        StackResource created = createThatFollowsItsUpdates();
        update(created, PLAIN, ALL_SETTINGS);
        DbInstanceStoredSettings first = DbInstanceStoredSettings.of(onFile);

        StackResource updated = update(created, ALL_SETTINGS, OTHER_SETTINGS);
        JsonNode second = mapper.valueToTree(DbInstanceStoredSettings.of(onFile));
        mapper.<JsonNode>valueToTree(first).properties().forEach(setting ->
                assertNotEquals(setting.getValue(), second.get(setting.getKey()), setting.getKey()));

        assertTrue(provisioner.rollbackUpdate(updated), "the settings were all the update changed");

        assertEquals(first, DbInstanceStoredSettings.of(onFile));
    }

    /** AWS's handler sends nothing for them, but turns the log types off and sets the limit to the storage there is. */
    @Test
    void aRollbackLeavesTheSettingsThePreviousTemplateDoesNotDeclareButTheLogTypesAndTheStorageLimit() {
        StackResource created = createThatFollowsItsUpdates();
        StackResource updated = update(created, PLAIN,
                ALL_SETTINGS.replace("\"AllocatedStorage\":50", "\"AllocatedStorage\":80"));
        DbInstance expected = new DbInstance();
        DbInstanceStoredSettings.of(onFile).restoreTo(expected);
        assertEquals(200, expected.getMaxAllocatedStorage());
        expected.setMaxAllocatedStorage(80);
        expected.setEnabledCloudwatchLogsExports(List.of());

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(DbInstanceStoredSettings.of(expected), DbInstanceStoredSettings.of(onFile));
        assertEquals(80, onFile.getAllocatedStorage());
    }

    /** Also when the previous template names no storage type, which is io1 with Iops. */
    @ParameterizedTest
    @ValueSource(strings = {"\"StorageType\":\"io1\",", ""})
    void aRollbackPutsBackTheIopsOfThePreviousTemplate(String storageType) {
        String template = "{\"Engine\":\"postgres\"," + storageType + "\"Iops\":%d}";
        onFile.setStorageType("io1");
        onFile.setIops(1000);
        StackResource updated = update(createThatFollowsItsUpdates(), template.formatted(1000),
                template.formatted(2000));
        assertEquals(2000, onFile.getIops());

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(1000, onFile.getIops());
        assertEquals("io1", onFile.getStorageType());
    }

    @Test
    void aRollbackThatMovesOneWindowIntoTheWayOfTheOtherPutsThatBackToo() {
        String backupWindow = "{\"Engine\":\"postgres\",\"PreferredBackupWindow\":\"%s\"%s}";
        onFile.setPreferredBackupWindow("03:00-04:00");
        onFile.setPreferredMaintenanceWindow("mon:05:00-mon:06:00");
        StackResource updated = update(createThatFollowsItsUpdates(), backupWindow.formatted("03:00-04:00", ""),
                backupWindow.formatted("05:00-06:00", ",\"PreferredMaintenanceWindow\":\"mon:03:00-mon:04:00\""));
        assertEquals("mon:03:00-mon:04:00", onFile.getPreferredMaintenanceWindow());

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals("03:00-04:00", onFile.getPreferredBackupWindow());
        assertEquals("mon:05:00-mon:06:00", onFile.getPreferredMaintenanceWindow());
    }

    /** What the cluster decides for its members no update of a member changes, so no rollback does. */
    @Test
    void aRollbackLeavesAClusterMemberWhatItsClusterDecides() {
        String member = "{\"Engine\":\"aurora-postgresql\",\"DBClusterIdentifier\":\"cluster\",\"MultiAZ\":%s,"
                + "\"Port\":%d,\"StorageType\":\"%s\",\"MasterUserPassword\":\"password%d\"}";
        onFile.setDbClusterIdentifier("cluster");
        onFile.setMasterPassword("of-the-cluster");
        String before = member.formatted(true, 5433, "aurora", 1);
        StackResource updated = update(create(before), before, member.formatted(false, 5432, "aurora-iopt1", 2));

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(1, arguments("modifyDbInstance").size(), "the update's own");
        assertEquals(List.of(), arguments("restoreDbInstanceSettings"));
    }

    /** An instance of {@link #PLAIN} that RdsService gives the settings it is asked for. */
    private StackResource createThatFollowsItsUpdates() {
        when(rds.modifyDbInstance(any(), any(), any(), any(), any(), any(), any(), any(), any(DbInstanceSettings.class),
                any(), any(), any(), any())).thenAnswer(call -> {
                    call.<DbInstanceSettings>getArgument(8).applyTo(onFile);
                    applyTo(onFile, call.<DbInstanceSettings>getArgument(8).engineOptions());
                    call.<DbInstanceScalingChanges>getArgument(10).applyTo(onFile);
                    ifSent(call.getArgument(5), onFile::setOptionGroupName);
                    ifSent(call.getArgument(7), onFile::setAutoMinorVersionUpgrade);
                    ifSent(call.getArgument(9), onFile::setPubliclyAccessible);
                    ifSent(call.getArgument(11), onFile::setDeletionProtection);
                    ifSent(call.getArgument(12), onFile::setParameterGroupName);
                    return onFile;
                });
        when(rds.setInstancePromotionTier(any(), any(), anyInt())).thenAnswer(call -> {
            onFile.setPromotionTier(call.<Integer>getArgument(2));
            return onFile;
        });
        when(rds.setInstanceNetworkType(any(), any(), any())).thenAnswer(call -> {
            onFile.setNetworkType(call.getArgument(2));
            return onFile;
        });
        when(rds.restoreDbInstanceSettings(any(), any(), any())).thenAnswer(call -> {
            call.<DbInstanceStoredSettings>getArgument(2).restoreTo(onFile);
            return onFile;
        });
        return create(PLAIN);
    }

    private static void applyTo(DbInstance instance, DbInstanceEngineOptions sent) {
        DbInstanceEngineState held = instance.getEngineState();
        Map<String, String> features = sent.processorFeatures();
        Map<String, AdditionalStorageVolume> volumes = new TreeMap<>();
        held.additionalStorageVolumes().forEach(volume -> volumes.put(volume.volumeName(), volume));
        for (StorageVolumeChange change : Objects.requireNonNullElse(sent.additionalStorageVolumes(),
                List.<StorageVolumeChange>of())) {
            volumes.put(change.volume().volumeName(), change.volume());
            if (change.deletes()) {
                volumes.remove(change.volume().volumeName());
            }
        }
        instance.setEngineState(new DbInstanceEngineState(held.characterSetName(), held.timezone(),
                sent.dedicatedLogVolume() != null ? sent.dedicatedLogVolume() : held.dedicatedLogVolume(),
                Boolean.TRUE.equals(sent.useDefaultProcessorFeatures()) ? null
                        : features == null ? held.processorFeatures()
                        : new ProcessorFeatures(Integer.parseInt(features.get("coreCount")),
                                Integer.parseInt(features.get("threadsPerCore"))),
                List.copyOf(volumes.values()), sent.masterUserAuthenticationType() != null
                        ? sent.masterUserAuthenticationType() : held.masterUserAuthenticationType()));
    }

    private static <T> void ifSent(T value, Consumer<T> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private static final String ENGINE_OPTIONS = """
            {"Engine":"sqlserver-se","StorageType":"io2","DedicatedLogVolume":%s,"UseDefaultProcessorFeatures":%s,
             "AdditionalStorageVolumes":[%s]}""";
    private static final String DATA2 = "{\"VolumeName\":\"rdsdbdata2\",\"AllocatedStorage\":\"50\",\"Iops\":3000}";
    private static final String DATA3 = "{\"VolumeName\":\"rdsdbdata3\"}";

    @Test
    void aCreateSendsTheSettingsOfItsEngine() {
        create("""
                {"Engine":"sqlserver-se","CharacterSetName":"Latin1_General_BIN2","Timezone":"UTC",
                 "DedicatedLogVolume":"false",
                 "ProcessorFeatures":[{"Name":"coreCount","Value":4},{"Name":"threadsPerCore","Value":"1"}],
                 "AdditionalStorageVolumes":[{"VolumeName":"RDSDBDATA2","StorageType":"GP3","AllocatedStorage":"50",
                    "Iops":4000,"StorageThroughput":250,"MaxAllocatedStorage":100}]}""");

        assertEquals(new DbInstanceEngineOptions("Latin1_General_BIN2", "UTC", false,
                Map.of("coreCount", "4", "threadsPerCore", "1"), null, List.of(new StorageVolumeChange(
                        new AdditionalStorageVolume("rdsdbdata2", "gp3", 50, 4000, 250, 100), false)), null),
                ((DbInstanceSettings) arguments("createDbInstance").getFirst().get(21)).engineOptions());
    }

    /** A volume that leaves the list is deleted, and a property that leaves the template changes nothing. */
    @Test
    void anUpdateSendsTheVolumesAndSwitchesOfTheEngineThatChanged() {
        String before = ENGINE_OPTIONS.formatted(true, false, DATA2 + "," + DATA3);
        StackResource created = create(before);

        update(created, before, ENGINE_OPTIONS.formatted(false, true, DATA3));
        update(created, before, "{\"Engine\":\"sqlserver-se\",\"StorageType\":\"io2\",\"Iops\":2000}");
        update(created, before, ENGINE_OPTIONS.formatted(true, false, DATA2.replace("50", "60") + "," + DATA3));

        assertEquals(List.of(new DbInstanceEngineOptions(null, null, false, null, true,
                                List.of(StorageVolumeChange.deletionOf("rdsdbdata2")), null),
                        DbInstanceEngineOptions.NONE,
                        new DbInstanceEngineOptions(null, null, null, null, null, List.of(new StorageVolumeChange(
                                new AdditionalStorageVolume("rdsdbdata2", null, 60, 3000, null, null), false)), null)),
                arguments("modifyDbInstance").stream()
                        .map(sent -> ((DbInstanceSettings) sent.get(8)).engineOptions()).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"Timezone\":\"UTC\"                   | \"Timezone\":\"GMT Standard Time\"       | true",
            "\"Timezone\":\"UTC\"                   | \"Port\":1434                              | true",
            "\"Port\":1433                            | \"CharacterSetName\":\"Thai_CI_AS\"     | true",
            "\"CharacterSetName\":\"Thai_CI_AS\"    | \"CharacterSetName\":\"Thai_CI_AS\",\"Port\":1434 | false"})
    void anotherCollationOrTimeZoneTakesAnotherInstance(String before, String after, boolean replaces) {
        String first = "{\"Engine\":\"sqlserver-se\"," + before + "}";
        StackResource created = create(first);

        StackResource updated = update(created, first, "{\"Engine\":\"sqlserver-se\"," + after + "}");

        assertEquals(replaces, !created.getPhysicalId().equals(updated.getPhysicalId()));
    }

    @Test
    void aRollbackPutsTheVolumesBackButNoneSmaller() {
        String before = ENGINE_OPTIONS.formatted(true, false, DATA2);
        onFile.setStorageType("io2");
        onFile.setEngineState(new DbInstanceEngineState(null, null, true, null,
                List.of(new AdditionalStorageVolume("rdsdbdata2", "gp3", 50, 3000, null, null)), null));
        StackResource created = createThatFollowsItsUpdates();

        StackResource updated = update(created, before, ENGINE_OPTIONS.formatted(false, true, """
                {"VolumeName":"rdsdbdata2","AllocatedStorage":80,"Iops":4000},{"VolumeName":"rdsdbdata4"}"""));
        assertEquals(List.of("rdsdbdata2", "rdsdbdata4"), onFile.getEngineState().additionalStorageVolumes().stream()
                .map(AdditionalStorageVolume::volumeName).toList());
        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(new DbInstanceEngineState(null, null, true, null,
                List.of(new AdditionalStorageVolume("rdsdbdata2", "gp3", 80, 3000, null, null)), null),
                onFile.getEngineState());
    }

    /** The copy is asked for its log volume, and what no copy can have goes to RDS with the change after it. */
    @Test
    void aCopyIsMadeWithTheLogVolumeItsTemplateGives() {
        create("""
                {"DBSnapshotIdentifier":"snap","StorageType":"io2","DedicatedLogVolume":true,"Timezone":"UTC",
                 "UseDefaultProcessorFeatures":true}""");

        assertEquals(new RequestedStorage(null, "io2", null, null, true),
                arguments("restoreDbInstanceFromDbSnapshot").getFirst().get(11));
        assertEquals(new DbInstanceEngineOptions(null, null, null, null, true, null, null),
                ((DbInstanceSettings) arguments("modifyDbInstance").getFirst().get(8)).engineOptions());
    }

    /** It is sent only where the template changes it, so that a change made outside the stack is kept. */
    @Test
    void howTheMasterUserSignsInIsSentWhereTheTemplateChangesIt() {
        String iam = "{\"Engine\":\"postgres\",\"MasterUserAuthenticationType\":\"iam-db-auth\"}";
        StackResource created = create(iam);
        assertEquals("iam-db-auth", ((DbInstanceSettings) arguments("createDbInstance").getFirst().get(21))
                .engineOptions().masterUserAuthenticationType());

        update(created, iam, iam.replace("}", ",\"BackupRetentionPeriod\":9}"));
        update(created, iam, iam.replace("iam-db-auth", "password"));
        update(created, iam, "{\"Engine\":\"postgres\",\"BackupRetentionPeriod\":9}");

        assertEquals(Arrays.asList(null, "password", null), arguments("modifyDbInstance").stream()
                .map(sent -> ((DbInstanceSettings) sent.get(8)).engineOptions().masterUserAuthenticationType())
                .toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"MasterUserAuthenticationType\":\"password\" | password",
            "\"BackupRetentionPeriod\":3                    | iam-db-auth"})
    void aRollbackPutsBackHowTheMasterUserSignedInWhereTheTemplateSaidSo(String before, String after) {
        String previous = "{\"Engine\":\"postgres\"," + before + "}";
        onFile.setEngineState(DbInstanceEngineState.NONE);
        StackResource created = createThatFollowsItsUpdates();
        onFile.setEngineState(new DbInstanceEngineState(null, null, false, null, List.of(),
                "password".equals(after) ? "password" : null));

        StackResource updated = update(created, previous,
                "{\"Engine\":\"postgres\",\"MasterUserAuthenticationType\":\"iam-db-auth\"}");
        assertEquals("iam-db-auth", onFile.getEngineState().masterUserAuthenticationType());
        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(after, onFile.getEngineState().masterUserAuthenticationType());
    }

    @Test
    void aCopyIsGivenTheMasterLoginOfItsTemplateWithTheChangeAfterIt() {
        create("{\"DBSnapshotIdentifier\":\"snap\",\"MasterUserAuthenticationType\":\"iam-db-auth\"}");

        assertEquals("iam-db-auth", ((DbInstanceSettings) arguments("modifyDbInstance").getFirst().get(8))
                .engineOptions().masterUserAuthenticationType());
    }

    /** In the order AWS's handler looks at them: a point in time, the source of a replica, a snapshot. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"DBSnapshotIdentifier\":\"snap\"                                        | restoreDbInstanceFromDbSnapshot",
            "\"DBClusterSnapshotIdentifier\":\"snap\"                          | restoreDbInstanceFromDbClusterSnapshot",
            "\"SourceDBInstanceIdentifier\":\"primary\",\"DBSnapshotIdentifier\":\"s\"  | createDbInstanceReadReplica",
            "\"SourceDBClusterIdentifier\":\"pool\",\"DBSnapshotIdentifier\":\"s\"    | createDbInstanceReadReplica",
            "\"SourceDBInstanceIdentifier\":\"p\",\"UseLatestRestorableTime\":true      | restoreDbInstanceToPointInTime",
            "\"SourceDbiResourceId\":\"db-1\",\"RestoreTime\":\"2026-01-02T03:04:05Z\"  | restoreDbInstanceToPointInTime",
            "\"SourceDBInstanceAutomatedBackupsArn\":\"arn\"                          | restoreDbInstanceToPointInTime",
            "\"UseLatestRestorableTime\":false,\"DBSnapshotIdentifier\":\"\"          | createDbInstance"})
    void aNewInstanceGetsItsDataFromWhatTheTemplateNames(String source, String method) {
        create("{\"Engine\":\"postgres\"," + source + "}");

        List<String> creating = List.of("createDbInstance", "restoreDbInstanceFromDbSnapshot",
                "restoreDbInstanceFromDbClusterSnapshot", "createDbInstanceReadReplica",
                "restoreDbInstanceToPointInTime");
        assertEquals(List.of(method), creating.stream().filter(name -> !arguments(name).isEmpty()).toList());
        assertEquals("createDbInstance".equals(method) ? 0 : 1, arguments("modifyDbInstance").size());
    }

    @Test
    void theSnapshotOfAnInstanceBesideThatOfAClusterIsRefusedInTheOperationsWords() {
        StackResource refused = provision("{\"DBSnapshotIdentifier\":\"one\",\"DBClusterSnapshotIdentifier\":\"two\"}",
                null, null, Map.of());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("DBSnapshotIdentifier can't be specified when DBClusterSnapshotIdentifier is specified",
                refused.getStatusReason());
        assertEquals(List.of(), arguments("restoreDbInstanceFromDbSnapshot"));
        assertEquals(List.of(), arguments("restoreDbInstanceFromDbClusterSnapshot"));
    }

    /** The service refuses it beside another source; left out here, the instance would be made from that one. */
    @Test
    void aSourceOfSpacesReachesTheService() {
        create("{\"Engine\":\"postgres\",\"SourceDBInstanceIdentifier\":\" \",\"SourceDbiResourceId\":\"db-1\"}");

        PointInTimeRestoreRequest request =
                (PointInTimeRestoreRequest) arguments("restoreDbInstanceToPointInTime").getFirst().getFirst();
        assertEquals(" ", request.sourceDbInstanceIdentifier());
        assertEquals("db-1", request.sourceDbiResourceId());
        assertEquals("postgres", request.engine());
    }

    @Test
    void anInstanceWithASourceIsGivenTheSettingsItsRequestHasNoMemberFor() {
        StackResource created = create(SETTINGS.replace("\"Engine\":\"postgres\"", """
                "Engine":"postgres","DBSnapshotIdentifier":"snap","StorageEncrypted":true,"KmsKeyId":"key",
                "EngineVersion":"16.4",
                "MasterUserPassword":"password2","DeletionProtection":true,"PubliclyAccessible":false,
                "DBParameterGroupName":"params","EnableIAMDatabaseAuthentication":true,
                "VPCSecurityGroups":["sg-1"]"""));

        assertEquals(Arrays.asList(created.getPhysicalId(), "snap", null, "us-east-1b", true, null, List.of("sg-1"),
                Map.of(), "us-east-1", 6000, true, new RequestedStorage(50, "gp3", 12000, 500), null, false, null,
                null, "postgres"), arguments("restoreDbInstanceFromDbSnapshot").getFirst());
        assertEquals(Arrays.asList(created.getPhysicalId(), "password2", null, null, null, "options", "us-east-1", false,
                new DbInstanceSettings(null, null, 7, "01:00-02:00", "sun:03:00-sun:04:00", true, 60, ROLE, true, 31,
                        "open-source-rds-extended-support-disabled", List.of("postgresql", "upgrade"), null, 200, "gp3",
                        null, "postgresql-license", 12000, 500, null, "standard", DbInstanceEngineOptions.NONE),
                false, new DbInstanceScalingChanges(null, 50, "16.4", null), true, "params"),
                arguments("modifyDbInstance").getFirst());
    }

    /** Who may only copy an instance would otherwise give the copy a password of their own and read it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DBSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"MasterUserPassword\":\"password2\" | true",
            "DBClusterSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"MasterUserPassword\":\"pass2\" | true",
            "SourceDBInstanceIdentifier | CreateDBInstanceReadReplica | \"MasterUserPassword\":\"password2\" | true",
            "SourceDbiResourceId | RestoreDBInstanceToPointInTime | \"DBParameterGroupName\":\"mine\" | true",
            "DBSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"MasterUserPassword\":\"false\" | true",
            "DBSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"MasterUserPassword\":0 | true",
            "DBSnapshotIdentifier|RestoreDBInstanceFromDBSnapshot|\"MasterUserAuthenticationType\":\"password\"|true",
            "DBSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"MonitoringInterval\":0 | false",
            "DBSnapshotIdentifier | RestoreDBInstanceFromDBSnapshot | \"DeletionProtection\":\"false\" | false"})
    void theRightToCopyAnInstanceIsNoneToChangeTheCopy(String source, String copy, String setting, boolean changes) {
        String template = "{\"" + source + "\":\"source\"," + setting + "}";

        allow("rds:" + copy);
        StackResource made = provision(template, null, null, Map.of());
        assertEquals(changes ? "CREATE_FAILED" : "CREATE_COMPLETE", made.getStatus(), made.getStatusReason());
        if (changes) {
            assertTrue(made.getStatusReason().contains("rds:ModifyDBInstance"), made.getStatusReason());
            verify(rds, never()).deleteCreated(any(DbInstance.class));
            for (String method : List.of("restoreDbInstanceFromDbSnapshot", "restoreDbInstanceFromDbClusterSnapshot",
                    "createDbInstanceReadReplica", "restoreDbInstanceToPointInTime")) {
                assertEquals(List.of(), arguments(method));
            }
        }

        allow("rds:" + copy, "rds:ModifyDBInstance");
        create(template);
    }

    private void allow(String... actions) {
        provisioner = CfnProvisionerFixture.builder().ssm(mock(SsmService.class)).objectMapper(mapper)
                .rds(rds, operationCaller).access(CfnResourceAccesses.enforcing("""
                        {"Statement": {"Effect": "Allow", "Resource": "*", "Action": ["%s"]}}""".formatted(
                        String.join("\", \"", actions)))).build();
    }

    /** A restored instance has the default windows, a replica those of its source. */
    @ParameterizedTest
    @CsvSource({"DBSnapshotIdentifier, mon:02:00-mon:02:30", "SourceDBInstanceIdentifier,"})
    void aBackupWindowAloneKeepsTheOtherWindowOfARestoredInstanceClearOfIt(String source, String maintenanceWindow) {
        create("{\"" + source + "\":\"source\",\"PreferredBackupWindow\":\"01:00-02:00\"}");

        DbInstanceSettings sent = (DbInstanceSettings) arguments("modifyDbInstance").getFirst().get(8);
        assertEquals("01:00-02:00", sent.preferredBackupWindow());
        assertEquals(maintenanceWindow, sent.preferredMaintenanceWindow());
    }

    @Test
    void aSettingRdsRefusesTakesTheInstanceItIsForWithIt() {
        when(rds.modifyDbInstance(any(), any(), any(), any(), any(), any(), any(), any(), any(DbInstanceSettings.class),
                any(), any(), any(), any())).thenThrow(new AwsException("InvalidParameterValue", "no such type", 400));

        StackResource refused = provision("{\"DBSnapshotIdentifier\":\"snap\",\"StorageType\":\"standard\"}", null,
                null, Map.of());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("no such type", refused.getStatusReason());
        verify(rds).deleteCreated(onFile);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"ManageMasterUserPassword\":true | ManageMasterUserPassword cannot be set",
            "\"RestoreTime\":\"yesterday\"     | RestoreTime must be a time"})
    void aSourceThatCannotBeUsedAsDeclaredCreatesNothing(String property, String reason) {
        StackResource refused = provision("{\"DBSnapshotIdentifier\":\"snap\"," + property + "}", null, null, Map.of());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains(reason), refused.getStatusReason());
        assertEquals(List.of(), arguments("restoreDbInstanceFromDbSnapshot"));
        assertEquals(List.of(), arguments("restoreDbInstanceToPointInTime"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"DBSnapshotIdentifier\":\"one\"  | \"DBSnapshotIdentifier\":\"two\"       | true",
            "\"DBSnapshotIdentifier\":\"one\"  | \"DBClusterSnapshotIdentifier\":\"one\" | true",
            "\"Engine\":\"postgres\"           | \"SourceDBInstanceIdentifier\":\"two\" | true",
            "\"Engine\":\"postgres\",\"UseLatestRestorableTime\":false | \"UseLatestRestorableTime\":true,\"SourceDbiResourceId\":\"db-1\" | true",
            "\"DBSnapshotIdentifier\":\"one\"  | \"Engine\":\"postgres\"                | false",
            "\"DBSnapshotIdentifier\":\"one\"  | \"DBSnapshotIdentifier\":\"one\"       | false"})
    void anotherSourceReplacesTheInstanceAndADroppedOneKeepsIt(String before, String after, boolean replaces) {
        StackResource created = create("{" + before + "}");

        StackResource updated = update(created, "{" + before + "}", "{" + after + "}");

        assertEquals(replaces, !created.getPhysicalId().equals(updated.getPhysicalId()));
    }

    @Test
    void aReplicaWhoseSourceTheTemplateDropsIsPromotedWhichARollbackCannotUndo() {
        String before = "{\"SourceDBInstanceIdentifier\":\"primary\"}";
        StackResource created = create(before);
        onFile.setReadReplicaSourceDbInstanceIdentifier("primary");
        doAnswer(call -> {
            onFile.setReadReplicaSourceDbInstanceIdentifier(null);
            return onFile;
        }).when(rds).promoteReadReplica(any(), any(), any(), any());

        StackResource updated = update(created, before, "{\"BackupRetentionPeriod\":2}");

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        verify(rds).promoteReadReplica(created.getPhysicalId(), 2, null, "us-east-1");
        assertFalse(provisioner.rollbackUpdate(updated), "the instance stays promoted");
    }

    @Test
    void aReplicaOfAClusterIsMadeOfItAndPromotedWithoutIt() {
        String before = "{\"SourceDBClusterIdentifier\":\"pool\",\"DBInstanceClass\":\"db.m5d.large\"}";
        StackResource created = create(before);
        ReadReplicaRequest asked = (ReadReplicaRequest) arguments("createDbInstanceReadReplica").getFirst().getFirst();
        assertEquals("pool", asked.sourceDbClusterIdentifier());
        assertNull(asked.sourceDbInstanceIdentifier());
        assertEquals("db.m5d.large", asked.dbInstanceClass());
        onFile.setReadReplicaSourceDbClusterIdentifier("pool");

        StackResource promoted = update(created, before, "{\"DBInstanceClass\":\"db.m5d.large\"}");
        assertEquals(created.getPhysicalId(), promoted.getPhysicalId());
        verify(rds).promoteReadReplica(created.getPhysicalId(), null, null, "us-east-1");

        StackResource moved = update(created, before, before.replace("pool", "other"));
        assertNotEquals(created.getPhysicalId(), moved.getPhysicalId());
    }

    @Test
    void anUpdateChangesTheParameterGroup() {
        String before = "{\"Engine\":\"postgres\",\"DBParameterGroupName\":\"one\"}";
        StackResource created = create(before);

        update(created, before, before.replace("one", "two"));

        assertEquals("two", arguments("modifyDbInstance").getFirst().get(12));
    }

    @Test
    void aCreateReplicatesTheAutomatedBackupsAndDeletesTheInstanceWhenRdsRefuses() {
        String template = "{" + WEST + """
                ,"AutomaticBackupReplicationRetentionPeriod":14,"AutomaticBackupReplicationKmsKeyId":"key"}""";
        create(template);
        // no caller to check without IAM enforcement
        assertEquals(List.of(Arrays.asList("us-west-2", ARN, 14, "key", null)), arguments(START));
        verify(rds, never()).deleteCreated(any(DbInstance.class));

        doThrow(new AwsException("InvalidDBInstanceState", "Automated backups are not enabled", 400))
                .when(rds).startDbInstanceAutomatedBackupsReplication(any(), any(), any(), any(), any());
        StackResource refused = provision(template, null, null, Map.of());
        assertEquals("CREATE_FAILED", refused.getStatus());
        verify(rds).deleteCreated(onFile);
    }

    @Test
    void aReplicationThatCannotStartIsRefusedBeforeTheInstanceIsCreated() {
        doThrow(new AwsException("InvalidDBInstanceState", "belongs to DB cluster", 400))
                .when(rds).requireReplicableBackups(anyString(), eq("us-east-1"), eq("cluster"), eq(1), eq("us-west-2"), eq(9));

        StackResource refused = provision("{" + WEST + """
                ,"DBClusterIdentifier":"cluster","AutomaticBackupReplicationRetentionPeriod":9}""", null, null, Map.of());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(List.of(), arguments("createDbInstance"));
    }

    /** Without a period of their own the replicas are kept as long as the backups of the instance, 5 days here. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"Engine\":\"postgres\" | " + WEST + " | {us-west-2=5 null} | 1",
            WEST + " | \"Engine\":\"postgres\" | {} | 0",
            WEST + " | \"AutomaticBackupReplicationRegion\":\"eu-west-1\" | {eu-west-1=5 null} | 1",
            WEST + " | " + WEST + ",\"AutomaticBackupReplicationRetentionPeriod\":9 | {us-west-2=9 null} | 1",
            WEST + " | " + WEST + ",\"AutomaticBackupReplicationKmsKeyId\":\"key\" | {us-west-2=5 key} | 1",
            WEST + " | " + WEST + ",\"BackupRetentionPeriod\":5 | {us-west-2=5 null} | 1",
            WEST + ",\"AutomaticBackupReplicationRetentionPeriod\":9 | " + WEST
                    + ",\"AutomaticBackupReplicationRetentionPeriod\":9,\"BackupRetentionPeriod\":5"
                    + " | {us-west-2=9 null} | 0",
            WEST + " | " + WEST + ",\"CopyTagsToSnapshot\":true | {us-west-2=5 null} | 0"})
    void anUpdateMovesTheReplicationItChangesAndARollbackPutsItBack(String before, String after, String expected,
                                                                    int starts) {
        StackResource created = create("{" + before + "}");
        String replicasBefore = replicas();
        int startsBefore = arguments(START).size();

        StackResource updated = update(created, "{" + before + "}", "{" + after + "}");
        assertEquals(expected, replicas());
        assertEquals(starts, arguments(START).size() - startsBefore);

        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(replicasBefore, replicas());
    }

    @Test
    void aReplicationThatCannotStartIsRefusedBeforeTheUpdateChangesTheInstance() {
        StackResource created = create("{" + WEST + "}");
        doThrow(new AwsException("InvalidDBInstanceState", "Automated backups are not enabled", 400))
                .when(rds).requireReplicableBackups(onFile, 0, "us-west-2", 0);

        StackResource refused = provision("{" + WEST + ",\"BackupRetentionPeriod\":0}", created.getPhysicalId(),
                "{" + WEST + "}", created.getAttributes());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(List.of(), arguments("modifyDbInstance"));
        assertEquals("{us-west-2=5 null}", replicas());
    }

    @Test
    void theReplicationStartsAgainWhenTheOneThatReplacesItIsRefused() {
        StackResource created = create("{" + WEST + "}");
        doThrow(new AwsException("InvalidDBInstanceAutomatedBackupState", "already replicating", 400))
                .when(rds).startDbInstanceAutomatedBackupsReplication(eq("eu-west-1"), any(), any(), any(), any());

        StackResource refused = provision("{" + WEST.replace("us-west-2", "eu-west-1") + "}", created.getPhysicalId(),
                "{" + WEST + "}", created.getAttributes());

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(provisioner.retainsFailedUpdateState(refused));
        assertTrue(provisioner.rollbackUpdate(refused));
        assertEquals("{us-west-2=5 null}", replicas());
    }

    /** A stack from before the property was applied, or whose replication a request stopped, has nothing to stop. */
    @Test
    void anUpdateDropsAReplicationThatIsNotThere() {
        StackResource created = create("{" + WEST + "}");
        replicas.clear();

        update(created, "{" + WEST + "}", "{\"Engine\":\"postgres\"}");

        assertEquals(List.of(), arguments("stopDbInstanceAutomatedBackupsReplication"));
    }

    private String replicas() {
        Map<String, String> shown = new TreeMap<>();
        replicas.forEach((region, replica) ->
                shown.put(region, replica.getBackupRetentionPeriod() + " " + replica.getKmsKeyId()));
        return shown.toString();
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
