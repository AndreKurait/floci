package io.floci.aws.services.rds.export;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.ExportTask;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement RDS writes a snapshot export as the task's {@code IamRoleArn}: the role has to trust
 * {@code export.rds.amazonaws.com} for the snapshot and be allowed {@code s3:PutObject} on each object, and floci-duck
 * converts a table with a session reaching only that table's staging objects, never with the account's id.
 */
class PostgresSnapshotExporterRoleTest {

    private static final String ACCOUNT = "000000000000";
    private static final String STAGING = "floci-rds-export-staging";
    private static final String SNAPSHOT = "arn:aws:rds:us-east-1:000000000000:snapshot:snap";
    private static final String ROLE = "arn:aws:iam::000000000000:role/rds-export";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/export";
    private static final Map<String, List<String>> ENCRYPTION = Map.of(
            "s3:x-amz-server-side-encryption", List.of("aws:kms"),
            "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(KEY));
    private static final IamService.ForwardAccessCredentials SESSION =
            new IamService.ForwardAccessCredentials("ASIAEXPORTSTAGING001", "staging-secret", "staging-token");

    private RdsContainerManager containerManager;
    private FlociDuckClient duckClient;
    private S3Service s3Service;
    private ServiceRoleCallAuthorizer roles;
    private IamEnforcementFilter enforcement;
    private PostgresSnapshotExporter exporter;
    private final SnapshotExportSource source = new SnapshotExportSource(SNAPSHOT, "postgres:16-alpine", "dbadmin",
            "secret", Instant.parse("2026-10-13T08:00:00Z"), "-- dump");
    private final SnapshotExporter.Progress progress = new SnapshotExporter.Progress() {
        @Override
        public void extracting(int percent) {
        }

        @Override
        public boolean canceled() {
            return false;
        }

        @Override
        public boolean abandonedByReset() {
            return false;
        }
    };

    @BeforeEach
    void setUp() {
        containerManager = mock(RdsContainerManager.class);
        duckClient = mock(FlociDuckClient.class);
        s3Service = mock(S3Service.class);
        roles = mock(ServiceRoleCallAuthorizer.class);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(SESSION);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().rds().exportStagingBucket()).thenReturn(STAGING);
        exporter = new PostgresSnapshotExporter(containerManager, duckClient, s3Service, JacksonConfig.jsonMapper(),
                Clock.fixed(Instant.parse("2026-10-13T09:05:00Z"), ZoneOffset.UTC), config, roles, enforcement);

        when(containerManager.startForExport(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restore-container", "appdb-export", "localhost", 5432));
        when(containerManager.queryPostgres(eq("restore-container"), eq("dbadmin"), eq("postgres"), anyString()))
                .thenReturn("\"appdb\"\n");
        when(containerManager.queryPostgres(eq("restore-container"), eq("dbadmin"), eq("appdb"),
                argThat(sql -> sql.contains("pg_attribute"))))
                .thenReturn("{\"schema\":\"public\",\"table\":\"items\",\"column\":\"id\",\"type\":\"int4\"}\n");
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(4);
            out.write("{\"id\":1}\n".getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(containerManager).queryPostgres(eq("restore-container"), eq("dbadmin"), eq("appdb"),
                argThat(sql -> sql.startsWith("SELECT row_to_json")), any(OutputStream.class),
                eq(PostgresSnapshotExporter.TABLE_READ_TIMEOUT_SECONDS));
        when(s3Service.bucketExists(STAGING)).thenReturn(true);
        when(s3Service.openObjectStream(eq(STAGING), anyString(), isNull()))
                .thenAnswer(invocation -> new ByteArrayInputStream(new byte[]{'P', 'A', 'R', '1'}));
    }

    private ExportTask task() {
        ExportTask task = new ExportTask();
        task.setExportTaskIdentifier("appdb-export");
        task.setRuntimeArn("arn:aws:rds:us-east-1:000000000000:export-task:appdb-export");
        task.setRuntimeVolumeId("export-0123456789abcdef");
        task.setSourceArn(SNAPSHOT);
        task.setIamRoleArn(ROLE);
        task.setKmsKeyArn(KEY);
        task.setS3Bucket("exports");
        task.setS3Prefix("search/rds");
        task.setRegion("us-east-1");
        task.setAccountId(ACCOUNT);
        return task;
    }

    @Test
    void aRoleThatMayNotPutTheExportGetsNothingWrittenAndTheTaskFails() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyMap(), anyMap()))
                .thenReturn(Decision.DENY);

        AwsException refused = assertThrows(AwsException.class, () -> exporter.export(task(), source, progress));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(ROLE), refused.getMessage());
        assertTrue(refused.getMessage().contains("export.rds.amazonaws.com"), refused.getMessage());
        verify(s3Service, never()).putObjectFromStream(eq("exports"), anyString(), any(), anyString(), any(), any());
        verify(s3Service, never()).putObject(eq("exports"), anyString(), any(), anyString(), any(),
                any(PutObjectOptions.class));
    }

    @Test
    void aRoleThatMayPutTheExportWritesEachObjectAfterItsCheck() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyMap(), anyMap()))
                .thenReturn(Decision.ALLOW);

        exporter.export(task(), source, progress);

        verify(roles).authorizeWithResourceKeys(eq("export.rds"), eq(ROLE), eq("s3:PutObject"),
                argThat(arn -> arn.startsWith("arn:aws:s3:::exports/search/rds/appdb-export/appdb/public.items/")),
                eq(SNAPSHOT), eq(ACCOUNT), eq(Map.of()), eq(ENCRYPTION));
        verify(roles, times(3)).authorizeWithResourceKeys(eq("export.rds"), eq(ROLE), eq("s3:PutObject"),
                anyString(), eq(SNAPSHOT), eq(ACCOUNT), eq(Map.of()), eq(ENCRYPTION));
        verify(s3Service).putObjectFromStream(eq("exports"), anyString(), any(), anyString(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyObjectIsEncryptedWithTheTasksKeyWhichTheRoleIsAskedForUnderEnforcement(boolean enforced) {
        when(enforcement.enforces()).thenReturn(enforced);
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyMap(), anyMap()))
                .thenReturn(Decision.ALLOW);

        exporter.export(task(), source, progress);

        ArgumentCaptor<PutObjectOptions> written = ArgumentCaptor.forClass(PutObjectOptions.class);
        verify(s3Service).putObjectFromStream(eq("exports"), anyString(), any(), anyString(), any(),
                written.capture());
        verify(s3Service, times(2)).putObject(eq("exports"), anyString(), any(), anyString(), any(),
                written.capture());
        assertEquals(3, written.getAllValues().size());
        for (PutObjectOptions options : written.getAllValues()) {
            assertEquals("aws:kms", options.getServerSideEncryption());
            assertEquals(KEY, options.getSseKmsKeyId());
            assertEquals(enforced ? ROLE : null, options.getCallerRole());
            assertTrue(options.isInParts());
        }
    }

    @Test
    void flociDuckConvertsATableWithASessionReachingOnlyItsStagingObjects() {
        when(roles.authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyMap(), anyMap()))
                .thenReturn(Decision.ALLOW);

        exporter.export(task(), source, progress);

        verify(duckClient).execute(eq("SELECT 1 AS ok"), anyString(), isNull(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()));
        verify(duckClient, never()).execute(anyString(), any(), any(), eq(ACCOUNT));
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(ACCOUNT), eq("export.rds.amazonaws.com"),
                eq(List.of(STAGING + "/rds-export/export-0123456789abcdef/1/")),
                eq(List.of(STAGING + "/rds-export/export-0123456789abcdef/1/data.gz.parquet")), any());
        verify(enforcement).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    @Test
    void withEnforcementOffTheExportIsWrittenAsBefore() {
        when(enforcement.enforces()).thenReturn(false);

        exporter.export(task(), source, progress);

        verify(duckClient).execute(eq("SELECT 1 AS ok"), anyString(), isNull(), eq(ACCOUNT));
        verify(roles, never()).authorizeWithResourceKeys(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyMap(), anyMap());
    }
}
