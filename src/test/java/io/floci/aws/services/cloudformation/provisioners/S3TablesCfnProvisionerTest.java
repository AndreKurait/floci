package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.TableBucket;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class S3TablesCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String BUCKET_ARN = "arn:aws:s3tables:us-east-1:000000000000:bucket/analytics";
    private static final String RENAMED_ARN = "arn:aws:s3tables:us-east-1:000000000000:bucket/renamed";
    private static final String KMS_KEY_ARN =
            "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String NAMESPACE_ID = BUCKET_ARN + "|raw";
    private static final Caller STACK_ROLE = Caller.role("arn:aws:iam::000000000000:role/stack");

    private final S3TablesService service = mock(S3TablesService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final S3TablesCfnProvisioner provisioner = new S3TablesCfnProvisioner(service, operationCaller);

    private static ProvisionContext context(String prior) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "MyStack", prior);
    }

    private static StackResource resource(String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Resource");
        resource.setResourceType("AWS::S3Tables::" + type);
        return resource;
    }

    private static TableBucket bucket(String name, Object encryption, Map<String, String> tags) {
        return new TableBucket(name, "arn:aws:s3tables:us-east-1:000000000000:bucket/" + name,
                "2026-01-01T00:00:00Z", "000000000000", encryption, null, tags);
    }

    @Test
    void bucketCreateMapsNameEncryptionAndTagsAndExposesTheArn() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));
        when(operationCaller.caller(REGION)).thenReturn(STACK_ROLE);
        StackResource resource = resource("TableBucket");

        provisioner.provision(resource, ProvisionContexts.json("""
                {"TableBucketName":"analytics",
                 "EncryptionConfiguration":{"SSEAlgorithm":"aws:kms","KMSKeyArn":"%s"},
                 "Tags":[{"Key":"team","Value":"data"}]}
                """.formatted(KMS_KEY_ARN)), context(null));

        verify(service).createTableBucket("analytics",
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), null, Map.of("team", "data"), REGION,
                STACK_ROLE);
        assertEquals(BUCKET_ARN, resource.getPhysicalId());
        assertEquals(Map.of("TableBucketARN", BUCKET_ARN), resource.getAttributes());
    }

    @Test
    void bucketWithoutAnEncryptionConfigurationPassesNone() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("{\"TableBucketName\":\"analytics\"}"),
                context(null));

        verify(service).createTableBucket("analytics", null, null, Map.of(), REGION, null);
    }

    @Test
    void bucketWithoutNameFailsBeforeCreatingAnything() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("TableBucket"), ProvisionContexts.json("{\"Tags\":[]}"), context(null)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void bucketUpdateDrivesTagsAndEncryptionToTheTemplateInPlace() throws Exception {
        Map<String, String> current = new LinkedHashMap<>();
        current.put("keep", "1");
        current.put("drop", "2");
        TableBucket existing = bucket("analytics", null, current);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        when(operationCaller.caller(REGION)).thenReturn(STACK_ROLE);
        StackResource resource = resource("TableBucket");

        TagFixtures.gave(resource, "drop");
        provisioner.provision(resource, ProvisionContexts.json("""
                {"TableBucketName":"analytics",
                 "EncryptionConfiguration":{"SSEAlgorithm":"aws:kms","KMSKeyArn":"%s"},
                 "Tags":[{"Key":"keep","Value":"1"},{"Key":"new","Value":"3"}]}
                """.formatted(KMS_KEY_ARN)), context(BUCKET_ARN));

        verify(service).untagResource(BUCKET_ARN, List.of("drop"), REGION);
        verify(service).tagResource(BUCKET_ARN, Map.of("new", "3"), REGION);
        verify(service).putTableBucketEncryption(BUCKET_ARN,
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), REGION, STACK_ROLE);
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString(), any());
        assertEquals(BUCKET_ARN, resource.getPhysicalId());
    }

    @Test
    void bucketUpdateThatDropsTheEncryptionConfigurationRestoresTheDefault() throws Exception {
        TableBucket existing = bucket("analytics", Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN),
                Map.of());
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("{\"TableBucketName\":\"analytics\"}"),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, """
                        {"TableBucketName":"analytics","EncryptionConfiguration":{"SSEAlgorithm":"aws:kms"}}
                        """));

        verify(service).deleteTableBucketEncryption(BUCKET_ARN, REGION);
    }

    @Test
    void bucketUpdateLeavesSettingsTheStackNeverDeclared() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics",
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), Map.of("owner", "ops")));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("{\"TableBucketName\":\"analytics\"}"),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN,
                        "{\"TableBucketName\":\"analytics\"}"));

        verify(service, never()).deleteTableBucketEncryption(anyString(), anyString());
        verify(service, never()).untagResource(anyString(), anyList(), anyString());
    }

    /** What was changed outside the stack stays, as the update does not change it. */
    @Test
    void bucketUpdateLeavesASettingItDoesNotChange() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics",
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), Map.of("owner", "ops")));
        String prior = """
                {"TableBucketName":"analytics","EncryptionConfiguration":{"SSEAlgorithm":"AES256"},
                 "Tags":[{"Key":"stack","Value":"v1"}]}""";

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(prior.replace("v1", "v2")),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, prior));

        verify(service).tagResource(BUCKET_ARN, Map.of("stack", "v2"), REGION);
        verify(service, never()).putTableBucketEncryption(anyString(), any(), anyString(), any());
    }

    /** Each request needs its own action, on a create too: a role that may do another one may not do these. */
    @Test
    void aBucketsEncryptionAndTagsNeedTheirOwnActions() throws Exception {
        TableBucket stored = bucket("analytics", Map.of("sseAlgorithm", "AES256"), Map.of("stack", "v1"));
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(stored);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any())).thenReturn(stored);
        String plain = "{\"TableBucketName\":\"analytics\"}";
        String full = """
                {"TableBucketName":"analytics","EncryptionConfiguration":{"SSEAlgorithm":"aws:kms"},
                 "Tags":[{"Key":"team","Value":"data"}]}""";
        String others = "s3tables:PutTableBucketLogging";

        assertNeeds("s3tables:PutTableBucketEncryption", null, full, null, "s3tables:CreateTableBucket",
                "s3tables:TagResource");
        assertNeeds("s3tables:TagResource", null, full, null, "s3tables:CreateTableBucket",
                "s3tables:PutTableBucketEncryption");
        assertNeeds("s3tables:PutTableBucketEncryption", BUCKET_ARN, full, plain, others, "s3tables:TagResource",
                "s3tables:UntagResource");
        assertNeeds("s3tables:TagResource", BUCKET_ARN, full, plain, others, "s3tables:PutTableBucketEncryption",
                "s3tables:UntagResource");
        assertNeeds("s3tables:DeleteTableBucketEncryption", BUCKET_ARN, plain, full, others,
                "s3tables:PutTableBucketEncryption", "s3tables:UntagResource");
        assertNeeds("s3tables:UntagResource", BUCKET_ARN, plain, full, others,
                "s3tables:DeleteTableBucketEncryption", "s3tables:TagResource");
    }

    /** Whoever may do {@code others} is refused for {@code action} before anything is written, and else is not. */
    private void assertNeeds(String action, String prior, String properties, String priorProperties,
                             String... others) throws Exception {
        clearInvocations(service);
        StackResource refused = provisionAs(prior, properties, priorProperties, others);

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("not authorized to perform: " + action),
                refused.getStatusReason());
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString(), any());
        verify(service, never()).putTableBucketEncryption(anyString(), any(), anyString(), any());
        verify(service, never()).deleteTableBucketEncryption(anyString(), anyString());
        verify(service, never()).tagResource(anyString(), anyMap(), anyString());
        verify(service, never()).untagResource(anyString(), anyList(), anyString());
        verify(service, never()).putTableBucketStorageClass(anyString(), any(), anyString());
        verify(service, never()).putTableBucketMetricsConfiguration(anyString(), anyString());
        verify(service, never()).deleteTableBucketMetricsConfiguration(anyString(), anyString());
        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());

        StackResource allowed = provisionAs(prior, properties, priorProperties,
                Stream.concat(Stream.of(action), Stream.of(others)).toArray(String[]::new));
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed::getStatusReason);
    }

    private StackResource provisionAs(String prior, String properties, String priorProperties, String... actions)
            throws Exception {
        CfnResourceAccess access = CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": ["%s"]}}""".formatted(
                String.join("\", \"", actions)));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, access).provision("Resource", "AWS::S3Tables::TableBucket",
                ProvisionContexts.json(properties), CloudFormationTemplateEngine.standalone("000000000000", REGION,
                        "MyStack", mapper, value -> value), REGION, "000000000000", "MyStack", prior,
                prior == null ? null : Map.of("TableBucketARN", prior), event -> { },
                priorProperties == null ? null : ProvisionContexts.json(priorProperties));
    }

    @Test
    void bucketRollbackRestoresTheTagsAndEncryptionTheUpdateStartedFrom() throws Exception {
        TableBucket existing = bucket("analytics", null, Map.of("stack", "v1"));
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, ProvisionContexts.json("""
                {"TableBucketName":"analytics","Tags":[{"Key":"stack","Value":"v2"}]}
                """), context(BUCKET_ARN));
        existing.setTags(new LinkedHashMap<>(Map.of("stack", "v2")));
        existing.setEncryptionConfiguration(Map.of("sseAlgorithm", "AES256"));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).restoreTableBucketEncryption(BUCKET_ARN, null, REGION);
        verify(service).tagResource(BUCKET_ARN, Map.of("stack", "v1"), REGION);
        assertFalse(resource.getAttributes().containsKey(S3TablesCfnProvisioner.SNAPSHOT_ATTR));
    }

    private static final String STORAGE_CLASS_ONLY =
            "{\"TableBucketName\":\"analytics\",\"StorageClassConfiguration\":{\"StorageClass\":\"INTELLIGENT_TIERING\"}}";
    private static final String METRICS_ONLY =
            "{\"TableBucketName\":\"analytics\",\"MetricsConfiguration\":{\"Status\":\"Enabled\"}}";
    private static final String PLAIN = "{\"TableBucketName\":\"analytics\"}";

    // Catches: a StorageClassConfiguration or MetricsConfiguration that create accepts and drops.
    @Test
    void bucketCreatePassesTheStorageClassAndEnablesMetrics() throws Exception {
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("""
                {"TableBucketName":"analytics",
                 "StorageClassConfiguration":{"StorageClass":"INTELLIGENT_TIERING"},
                 "MetricsConfiguration":{"Status":"Enabled"}}"""), context(null));

        verify(service).createTableBucket("analytics", null, Map.of("storageClass", "INTELLIGENT_TIERING"),
                Map.of(), REGION, null);
        verify(service).putTableBucketMetricsConfiguration(BUCKET_ARN, REGION);
    }

    // Catches: a Disabled Status that turns metrics on, and an unknown Status that is taken for Enabled.
    @Test
    void bucketCreateWithMetricsDisabledEnablesNothingAndAnUnknownStatusIsRefused() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));
        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(
                "{\"TableBucketName\":\"analytics\",\"MetricsConfiguration\":{\"Status\":\"Disabled\"}}"),
                context(null));
        verify(service, never()).putTableBucketMetricsConfiguration(anyString(), anyString());
        clearInvocations(service);

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource("TableBucket"),
                ProvisionContexts.json(
                        "{\"TableBucketName\":\"analytics\",\"MetricsConfiguration\":{\"Status\":\"Paused\"}}"),
                context(null)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    // Catches: an update that skips the storage class or metrics change, or writes it twice.
    @Test
    void bucketUpdateDrivesTheStorageClassAndMetricsToTheTemplate() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics", null, Map.of()));
        when(service.getTableBucketStorageClass(BUCKET_ARN, REGION)).thenReturn(Map.of("storageClass", "STANDARD"));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("""
                {"TableBucketName":"analytics",
                 "StorageClassConfiguration":{"StorageClass":"INTELLIGENT_TIERING"},
                 "MetricsConfiguration":{"Status":"Enabled"}}"""),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, PLAIN));

        verify(service).putTableBucketStorageClass(BUCKET_ARN, Map.of("storageClass", "INTELLIGENT_TIERING"), REGION);
        verify(service).putTableBucketMetricsConfiguration(BUCKET_ARN, REGION);
    }

    // Catches: a removed MetricsConfiguration that leaves metrics on, and a removed StorageClassConfiguration
    // that writes a class: the API has no call that clears one.
    @Test
    void bucketUpdateThatDropsMetricsDeletesThemAndLeavesTheStorageClass() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION))
                .thenReturn(bucket("analytics", null, Map.of()).withMetricsConfigurationEnabled(true));
        when(service.getTableBucketStorageClass(BUCKET_ARN, REGION))
                .thenReturn(Map.of("storageClass", "INTELLIGENT_TIERING"));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(PLAIN),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, """
                        {"TableBucketName":"analytics",
                         "StorageClassConfiguration":{"StorageClass":"INTELLIGENT_TIERING"},
                         "MetricsConfiguration":{"Status":"Enabled"}}"""));

        verify(service).deleteTableBucketMetricsConfiguration(BUCKET_ARN, REGION);
        verify(service, never()).putTableBucketStorageClass(anyString(), any(), anyString());
    }

    // Catches: a write of a setting that already holds the template's value.
    @Test
    void bucketUpdateLeavesAStorageClassAndMetricsItDoesNotChange() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION))
                .thenReturn(bucket("analytics", null, Map.of()).withMetricsConfigurationEnabled(true));
        when(service.getTableBucketStorageClass(BUCKET_ARN, REGION))
                .thenReturn(Map.of("storageClass", "INTELLIGENT_TIERING"));
        String both = """
                {"TableBucketName":"analytics",
                 "StorageClassConfiguration":{"StorageClass":"INTELLIGENT_TIERING"},
                 "MetricsConfiguration":{"Status":"Enabled"}}""";

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(both),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, both));

        verify(service, never()).putTableBucketStorageClass(anyString(), any(), anyString());
        verify(service, never()).putTableBucketMetricsConfiguration(anyString(), anyString());
        verify(service, never()).deleteTableBucketMetricsConfiguration(anyString(), anyString());
    }

    // Catches: a rollback that leaves the storage class or metrics the failed update set.
    @Test
    void bucketRollbackRestoresTheStorageClassAndMetricsTheUpdateStartedFrom() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics", null, Map.of()));
        // The class is read to decide the update, to snapshot it, then by the rollback.
        when(service.getTableBucketStorageClass(BUCKET_ARN, REGION)).thenReturn(Map.of("storageClass", "STANDARD"),
                Map.of("storageClass", "STANDARD"), Map.of("storageClass", "INTELLIGENT_TIERING"));
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, ProvisionContexts.json("""
                {"TableBucketName":"analytics",
                 "StorageClassConfiguration":{"StorageClass":"INTELLIGENT_TIERING"},
                 "MetricsConfiguration":{"Status":"Enabled"}}"""), context(BUCKET_ARN));
        when(service.getTableBucket(BUCKET_ARN, REGION))
                .thenReturn(bucket("analytics", null, Map.of()).withMetricsConfigurationEnabled(true));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).putTableBucketStorageClass(BUCKET_ARN, Map.of("storageClass", "STANDARD"), REGION);
        verify(service).deleteTableBucketMetricsConfiguration(BUCKET_ARN, REGION);
    }

    // Catches: a role that may create or tag a bucket changing its storage class or metrics.
    @Test
    void aBucketsStorageClassAndMetricsNeedTheirOwnActions() throws Exception {
        TableBucket stored = bucket("analytics", null, Map.of());
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(stored);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any())).thenReturn(stored);
        String others = "s3tables:PutTableBucketLogging";

        assertNeeds("s3tables:PutTableBucketStorageClass", BUCKET_ARN, STORAGE_CLASS_ONLY, PLAIN, others);
        assertNeeds("s3tables:PutTableBucketMetricsConfiguration", BUCKET_ARN, METRICS_ONLY, PLAIN, others);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(stored.withMetricsConfigurationEnabled(true));
        // The stack's own check wants either action for a changed property, so a role with the other one passes it.
        clearInvocations(service);
        StackResource refusedDrop = provisionAs(BUCKET_ARN, PLAIN, METRICS_ONLY,
                "s3tables:PutTableBucketMetricsConfiguration");
        assertEquals("CREATE_FAILED", refusedDrop.getStatus());
        assertTrue(refusedDrop.getStatusReason().contains(
                "not authorized to perform: s3tables:DeleteTableBucketMetricsConfiguration"),
                refusedDrop.getStatusReason());
        verify(service, never()).deleteTableBucketMetricsConfiguration(anyString(), anyString());
        assertEquals("CREATE_COMPLETE", provisionAs(BUCKET_ARN, PLAIN, METRICS_ONLY,
                "s3tables:DeleteTableBucketMetricsConfiguration").getStatus());

        // A create is asked before the bucket is made, so a role without the action leaves no bucket behind.
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        assertNeeds("s3tables:PutTableBucketMetricsConfiguration", null, METRICS_ONLY, null,
                "s3tables:CreateTableBucket");
    }

    private static final String REMOVAL_TYPE = "icebergUnreferencedFileRemoval";
    private static final String REMOVE_AFTER_3_AND_10 = """
            {"TableBucketName":"analytics",
             "UnreferencedFileRemoval":{"Status":"Enabled","UnreferencedDays":3,"NoncurrentDays":10}}""";
    private static final Map<String, Object> ENABLED_3_AND_10 = removal("enabled", 3, 10);

    /** What the API holds for an unreferenced file removal. */
    private static Map<String, Object> removal(String status, int unreferencedDays, int noncurrentDays) {
        return Map.of("status", status, "settings", Map.of(REMOVAL_TYPE,
                Map.of("unreferencedDays", unreferencedDays, "noncurrentDays", noncurrentDays)));
    }

    private static TableBucket bucketHolding(Map<String, Object> removal) {
        TableBucket bucket = bucket("analytics", null, Map.of());
        bucket.setMaintenanceConfigurations(removal == null ? Map.of() : Map.of(REMOVAL_TYPE, removal));
        return bucket;
    }

    // Catches: an UnreferencedFileRemoval that create accepts and drops.
    @Test
    void bucketCreatePutsTheUnreferencedFileRemovalOnTheNewBucket() throws Exception {
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(REMOVE_AFTER_3_AND_10), context(null));

        verify(service).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE, ENABLED_3_AND_10, REGION);
    }

    // Catches: a maintenance configuration put for a bucket whose template has none.
    @Test
    void bucketCreateWithoutAnUnreferencedFileRemovalPutsNoMaintenance() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(PLAIN), context(null));

        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a Status without days, or days without a Status, that is dropped or given a made-up half.
    @Test
    void bucketCreateKeepsAStatusWithoutDaysAndDaysWithoutAStatus() throws Exception {
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("""
                {"TableBucketName":"analytics","UnreferencedFileRemoval":{"Status":"Disabled"}}"""), context(null));
        provisioner.provision(resource("TableBucket"), ProvisionContexts.json("""
                {"TableBucketName":"analytics","UnreferencedFileRemoval":{"NoncurrentDays":7}}"""), context(null));

        verify(service).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE, Map.of("status", "disabled"), REGION);
        verify(service).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE,
                Map.of("settings", Map.of(REMOVAL_TYPE, Map.of("noncurrentDays", 7))), REGION);
    }

    // Catches: a Status or day count the schema does not allow that is stored, or refused after the bucket is made.
    @Test
    void bucketCreateRefusesAStatusAndDaysTheSchemaDoesNotAllowBeforeCreatingAnything() {
        for (String removal : List.of("{\"Status\":\"enabled\"}", "{\"Status\":\"Paused\"}",
                "{\"Status\":\"Enabled\",\"UnreferencedDays\":0}", "{\"NoncurrentDays\":-1}",
                "{\"UnreferencedDays\":\"soon\"}")) {
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource("TableBucket"),
                    ProvisionContexts.json("{\"TableBucketName\":\"analytics\",\"UnreferencedFileRemoval\":"
                            + removal + "}"), context(null)), removal);

            assertEquals("ValidationError", error.getErrorCode(), removal);
        }
        verifyNoInteractions(service);
    }

    // Catches: an update that skips the change, or puts it twice.
    @Test
    void bucketUpdateDrivesTheUnreferencedFileRemovalToTheTemplateOnce() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucketHolding(removal("disabled", 1, 2)));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(REMOVE_AFTER_3_AND_10),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, PLAIN));

        verify(service, times(1)).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
        verify(service).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE, ENABLED_3_AND_10, REGION);
    }

    // Catches: a put of the value the bucket already holds.
    @Test
    void bucketUpdateLeavesAnUnreferencedFileRemovalTheBucketAlreadyHas() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucketHolding(ENABLED_3_AND_10));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(REMOVE_AFTER_3_AND_10),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, PLAIN));

        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a change made outside the stack that is put back by an update that does not change it.
    @Test
    void bucketUpdateLeavesAnUnreferencedFileRemovalItDoesNotChange() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucketHolding(removal("disabled", 1, 2)));
        String tagged = REMOVE_AFTER_3_AND_10.replace("}}", "},\"Tags\":[{\"Key\":\"stack\",\"Value\":\"v2\"}]}");

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(tagged),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, REMOVE_AFTER_3_AND_10));

        verify(service).tagResource(BUCKET_ARN, Map.of("stack", "v2"), REGION);
        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a dropped UnreferencedFileRemoval that writes something: the API has no call that clears one.
    @Test
    void bucketUpdateThatDropsTheUnreferencedFileRemovalLeavesTheConfiguration() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucketHolding(ENABLED_3_AND_10));

        provisioner.provision(resource("TableBucket"), ProvisionContexts.json(PLAIN),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, REMOVE_AFTER_3_AND_10));

        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a rollback that leaves the unreferenced file removal the failed update put.
    @Test
    void bucketRollbackPutsBackTheUnreferencedFileRemovalTheUpdateStartedFrom() throws Exception {
        Map<String, Object> before = removal("disabled", 1, 2);
        TableBucket existing = bucketHolding(before);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, ProvisionContexts.json(REMOVE_AFTER_3_AND_10), context(BUCKET_ARN));
        verify(service, never()).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE, before, REGION);
        existing.setMaintenanceConfigurations(Map.of(REMOVAL_TYPE, ENABLED_3_AND_10));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).putTableBucketMaintenance(BUCKET_ARN, REMOVAL_TYPE, before, REGION);
    }

    // The API has no call that removes a configuration, so the first one an update makes stays.
    @Test
    void bucketRollbackLeavesAnUnreferencedFileRemovalTheBucketHadNoneBefore() throws Exception {
        TableBucket existing = bucketHolding(null);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, ProvisionContexts.json(REMOVE_AFTER_3_AND_10), context(BUCKET_ARN));
        existing.setMaintenanceConfigurations(Map.of(REMOVAL_TYPE, ENABLED_3_AND_10));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service, times(1)).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a rollback that writes a configuration the update did not change.
    @Test
    void bucketRollbackWritesNoUnreferencedFileRemovalTheUpdateDidNotChange() throws Exception {
        TableBucket existing = bucketHolding(removal("disabled", 1, 2));
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, ProvisionContexts.json(REMOVE_AFTER_3_AND_10),
                ProvisionContexts.update(REGION, "000000000000", "MyStack", BUCKET_ARN, REMOVE_AFTER_3_AND_10));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service, never()).putTableBucketMaintenance(anyString(), anyString(), any(), anyString());
    }

    // Catches: a role that may create or tag a bucket putting its unreferenced file removal, or the bucket being
    // made before the refusal.
    @Test
    void aBucketsUnreferencedFileRemovalNeedsItsOwnAction() throws Exception {
        TableBucket stored = bucketHolding(removal("disabled", 1, 2));
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(stored);
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any())).thenReturn(stored);

        assertNeeds("s3tables:PutTableBucketMaintenanceConfiguration", null, REMOVE_AFTER_3_AND_10, null,
                "s3tables:CreateTableBucket");
        assertNeeds("s3tables:PutTableBucketMaintenanceConfiguration", BUCKET_ARN, REMOVE_AFTER_3_AND_10, PLAIN,
                "s3tables:PutTableBucketLogging", "s3tables:TagResource");
    }

    @Test
    void anotherNameMakesAnotherBucketAndTheOldOneIsDeletedOnceTheUpdateIsDone() throws Exception {
        when(service.createTableBucket(eq("renamed"), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("renamed", null, Map.of()));

        StackResource updated = replaced("TableBucket", BUCKET_ARN, PLAIN, "{\"TableBucketName\":\"renamed\"}");

        assertEquals(RENAMED_ARN, updated.getPhysicalId());
        assertEquals(RENAMED_ARN, updated.getAttributes().get("TableBucketARN"));
        verify(service, never()).deleteTableBucket(anyString(), anyString());
        provisioner.completeUpdate(updated);
        verify(service).deleteTableBucket(BUCKET_ARN, REGION);
    }

    @Test
    void aRollbackDeletesTheBucketThatReplacedTheOldOne() throws Exception {
        when(service.createTableBucket(eq("renamed"), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("renamed", null, Map.of()));
        StackResource updated = replaced("TableBucket", BUCKET_ARN, PLAIN, "{\"TableBucketName\":\"renamed\"}");

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(BUCKET_ARN, updated.getPhysicalId());
        assertEquals(BUCKET_ARN, updated.getAttributes().get("TableBucketARN"));
        verify(service).deleteTableBucket(RENAMED_ARN, REGION);
        verify(service, never()).deleteTableBucket(BUCKET_ARN, REGION);
    }

    /** An update of {@code prior}, made from {@code before}, as the engine runs it. */
    private StackResource replaced(String type, String prior, String before, String after) throws Exception {
        StackResource previous = resource(type);
        previous.setPhysicalId(prior);
        if (type.equals("TableBucket")) {
            previous.getAttributes().put("TableBucketARN", prior);
        }
        return ProvisionContexts.provisionUpdate(provisioner, previous, ProvisionContexts.json(after),
                ProvisionContexts.standalone(prior, ProvisionContexts.json(before)));
    }

    @Test
    void bucketUpdateFailsForABucketThatIsGone() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION))
                .thenThrow(new AwsException("NotFoundException", "The table bucket does not exist.", 404));

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("TableBucket"), ProvisionContexts.json("{\"TableBucketName\":\"analytics\"}"), context(BUCKET_ARN)));

        assertEquals("NotFoundException", error.getErrorCode());
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString(), any());
    }

    @Test
    void namespaceCreateUsesTheBucketArnAndTheNameAndRefIsTheCompositeId() throws Exception {
        when(service.createNamespace(anyString(), anyList(), eq(REGION))).thenReturn(new Namespace("raw", "now"));
        StackResource resource = resource("Namespace");

        provisioner.provision(resource,
                ProvisionContexts.json("{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"raw\"}"),
                context(null));

        verify(service).createNamespace(BUCKET_ARN, List.of("raw"), REGION);
        assertEquals(NAMESPACE_ID, resource.getPhysicalId());
        assertEquals(Set.of(), resource.getAttributes().keySet());
    }

    @Test
    void namespaceUpdateOfAnExistingNamespaceCreatesNothing() throws Exception {
        when(service.getNamespace(BUCKET_ARN, "raw", REGION)).thenReturn(new Namespace("raw", "now"));
        StackResource resource = resource("Namespace");

        provisioner.provision(resource,
                ProvisionContexts.json("{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"raw\"}"),
                context(NAMESPACE_ID));

        verify(service, never()).createNamespace(anyString(), anyList(), anyString());
        assertEquals(NAMESPACE_ID, resource.getPhysicalId());
    }

    @Test
    void anotherNameMakesAnotherNamespaceAndTheOldOneIsDeletedOnceTheUpdateIsDone() throws Exception {
        String properties = "{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"%s\"}";

        StackResource updated = replaced("Namespace", NAMESPACE_ID, properties.formatted("raw"),
                properties.formatted("curated"));

        assertEquals(BUCKET_ARN + "|curated", updated.getPhysicalId());
        verify(service).createNamespace(BUCKET_ARN, List.of("curated"), REGION);
        verify(service, never()).deleteNamespace(anyString(), anyString(), anyString());
        provisioner.completeUpdate(updated);
        verify(service).deleteNamespace(BUCKET_ARN, "raw", REGION);
    }

    @Test
    void namespaceWithoutABucketArnFailsBeforeCreatingAnything() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("Namespace"), ProvisionContexts.json("{\"Namespace\":\"raw\"}"), context(null)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void deleteRemovesTheBucketByArnAndToleratesOneThatIsGone() {
        provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION);
        verify(service).deleteTableBucket(BUCKET_ARN, REGION);

        doThrow(new AwsException("NotFoundException", "gone", 404)).when(service)
                .deleteTableBucket(BUCKET_ARN, REGION);
        provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION);
    }

    @Test
    void deleteSplitsTheCompositeIdToRemoveTheNamespace() {
        provisioner.delete("AWS::S3Tables::Namespace", NAMESPACE_ID, REGION);

        verify(service).deleteNamespace(BUCKET_ARN, "raw", REGION);
    }

    @Test
    void rollbackDeletesABucketThatAnUpdateCreatedFromAStub() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));
        String stubId = "Resource-0123abcd";
        StackResource stub = resource("TableBucket");
        stub.setPhysicalId(stubId);
        stub.getAttributes().put("Arn", "arn:aws:stub:::Resource");
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, stub, ProvisionContexts.json(PLAIN),
                ProvisionContexts.standalone(stubId, ProvisionContexts.json(PLAIN)));
        assertEquals(BUCKET_ARN, updated.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(service).deleteTableBucket(BUCKET_ARN, REGION);
        assertEquals(stubId, updated.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:aws:stub:::Resource"), updated.getAttributes());
    }

    // Catches: a bucket left behind when its metrics fail after an update created it.
    @Test
    void aReplacingBucketWhoseMetricsFailIsDeletedAtOnce() throws Exception {
        when(service.bucketArn(REGION, "analytics")).thenReturn(BUCKET_ARN);
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION), any()))
                .thenReturn(bucket("analytics", null, Map.of()));
        doThrow(new AwsException("InternalServerErrorException", "no metrics", 500))
                .when(service).putTableBucketMetricsConfiguration(BUCKET_ARN, REGION);
        StackResource resource = resource("TableBucket");
        resource.setPhysicalId(RENAMED_ARN);

        assertThrows(AwsException.class, () -> provisioner.provision(resource, ProvisionContexts.json(METRICS_ONLY),
                context(RENAMED_ARN)));

        verify(service).deleteTableBucket(BUCKET_ARN, REGION);
        verify(service, never()).deleteTableBucket(RENAMED_ARN, REGION);
    }

    @Test
    void deleteKeepsAPipeInTheNamespaceName() {
        provisioner.delete("AWS::S3Tables::Namespace", BUCKET_ARN + "|raw|archive", REGION);

        verify(service).deleteNamespace(BUCKET_ARN, "raw|archive", REGION);
    }

    @Test
    void deleteLeavesABucketThatIsNotEmptyToFailTheStack() {
        doThrow(new AwsException("ConflictException", "The table bucket is not empty.", 409)).when(service)
                .deleteTableBucket(BUCKET_ARN, REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION));

        assertEquals("ConflictException", error.getErrorCode());
        verify(service, never()).deleteNamespace(anyString(), anyString(), anyString());
    }
}
