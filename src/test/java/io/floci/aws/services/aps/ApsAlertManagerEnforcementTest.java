package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.AlertManagerDefinition;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * While IAM enforcement is on, an alert manager definition that may notify is not run: Cortex's Alertmanager would
 * publish its alerts signed as the workspace's account, where Amazon Managed Service for Prometheus publishes as its
 * service principal, which the topic's access policy must allow, and nothing checks that policy for the publish yet.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsAlertManagerEnforcementTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CORTEX = "http://cortex.test:9009";
    private static final String NOTIFYING = encoded("""
            alertmanager_config: |
              route:
                receiver: default
              receivers:
                - name: default
                  sns_configs:
                    - topic_arn: arn:aws:sns:us-east-1:000000000000:alerts
                      sigv4:
                        region: us-east-1
            """);
    private static final String QUIET = encoded("""
            alertmanager_config: |
              route:
                receiver: default
              receivers:
                - name: default
            """);
    private static final String HIDDEN_WEBHOOK = encoded("""
            alertmanager_config: |
              route:
                receiver: default
              receivers:
                - name: default
                  sns_configs:
                    - topic_arn: arn:aws:sns:us-east-1:000000000000:alerts
                      sigv4:
                        region: us-east-1
              receivers:
                - name: default
                  webhook_configs:
                    - url: http://example.com
            """);

    private final CortexAdminClient cortex = mock(CortexAdminClient.class);
    private final AtomicBoolean enforced = new AtomicBoolean(true);
    private ApsService service;
    private String workspaceId;
    private String tenant;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), mock(TlsCertificateManager.class),
                cortex, () -> "http://floci.test:4566", enforced::get);
        workspaceId = service.createWorkspace(REGION, "alerts", null, null).getWorkspaceId();
        tenant = ACCOUNT + "_" + workspaceId;
        CortexSidecarManager.Ready ready = new CortexSidecarManager.Ready(CORTEX, 1);
        when(cortex.ready()).thenReturn(Optional.of(ready));
        when(cortex.require()).thenReturn(ready);
        when(cortex.isStarted()).thenReturn(true);
        when(cortex.writeRuntimeConfig(anyString())).thenReturn(true);
    }

    @Test
    void aDefinitionThatNotifiesIsRefusedBeforeCortexIsAsked() {
        AwsException created = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING));

        assertEquals("ValidationException", created.getErrorCode());
        assertEquals(400, created.getHttpStatus());
        assertTrue(created.getMessage().contains("IAM enforcement"), created.getMessage());
        verify(cortex, never()).ready();
        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAlertManagerDefinition(REGION, workspaceId)).getErrorCode());
    }

    @Test
    void aDefinitionThatNotifiesNothingIsRunAndOneThatNotifiesDoesNotReplaceIt() {
        AlertManagerDefinition quiet = service.createAlertManagerDefinition(REGION, workspaceId, QUIET);

        assertEquals("ACTIVE", quiet.getStatus());
        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString());
        AwsException replaced = assertThrows(AwsException.class,
                () -> service.putAlertManagerDefinition(REGION, workspaceId, NOTIFYING));
        assertEquals("ValidationException", replaced.getErrorCode());
        assertEquals(QUIET, service.describeAlertManagerDefinition(REGION, workspaceId).getEncodedData());
        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString());
    }

    /** One stored while enforcement was off is not handed to a Cortex started once it is on, and is reported failed. */
    @Test
    void aStoredDefinitionThatNotifiesIsNotHandedToCortexAndIsDeletedFromIt() {
        enforced.set(false);
        when(cortex.ready()).thenReturn(Optional.empty());
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        enforced.set(true);

        assertEquals(CORTEX, service.syncedCortex());

        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
        AlertManagerDefinition stored = service.describeAlertManagerDefinition(REGION, workspaceId);
        assertEquals("CREATION_FAILED", stored.getStatus());
        assertTrue(stored.getStatusReason().contains("IAM enforcement"), stored.getStatusReason());
    }

    /** With enforcement off the same definition is run, publishing to Floci. */
    @Test
    void withEnforcementOffADefinitionThatNotifiesIsRun() {
        enforced.set(false);

        assertEquals("ACTIVE", service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING).getStatus());

        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString());
    }

    /**
     * Whatever enforcement is, a receiver other than Amazon SNS is refused where the first reading of the file does
     * not find it: here under a second list of receivers, of which Cortex could take the last.
     */
    @Test
    void aReceiverOtherThanSnsIsRefusedWhateverEnforcementIs() {
        for (boolean on : new boolean[] {false, true}) {
            enforced.set(on);

            AwsException refused = assertThrows(AwsException.class,
                    () -> service.createAlertManagerDefinition(REGION, workspaceId, HIDDEN_WEBHOOK));

            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
        }
        verify(cortex, never()).ready();
        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
    }

    /**
     * Whatever enforcement is, a definition that Cortex would read otherwise than it is read here, or that sends a
     * receiver's requests elsewhere, is refused before Cortex is asked, and nothing is stored.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.aps.ApsAlertManagerDefinitionRulesTest#refusedDefinitions")
    void aDefinitionCortexWouldReadOtherwiseOrSendElsewhereIsRefusedWhateverEnforcementIs(
            String what, String definition, String reason) {
        for (boolean on : new boolean[] {false, true}) {
            enforced.set(on);

            AwsException refused = assertThrows(AwsException.class,
                    () -> service.createAlertManagerDefinition(REGION, workspaceId, encoded(definition)));

            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertTrue(refused.getMessage().contains(reason), refused.getMessage());
        }
        verify(cortex, never()).ready();
        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAlertManagerDefinition(REGION, workspaceId)).getErrorCode());
    }

    /**
     * The service the application builds reads IAM enforcement from Floci's configuration, each time a definition
     * is read: off, a definition that notifies is run; on, the same definition is refused.
     */
    @Test
    void theServiceTheApplicationBuildsReadsEnforcementFromTheConfiguration() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        CortexSidecarManager floci = mock(CortexSidecarManager.class);
        when(floci.flociEndpoint()).thenReturn("http://floci.test:4566");
        ApsService wired = new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT), config,
                mock(TlsCertificateManager.class), cortex, floci, new ApsLoggingStore(storageFactory),
                mock(CloudWatchLogsService.class));
        String workspace = wired.createWorkspace(REGION, "wired", null, null).getWorkspaceId();

        assertEquals("ACTIVE", wired.createAlertManagerDefinition(REGION, workspace, NOTIFYING).getStatus());

        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        AwsException refused = assertThrows(AwsException.class,
                () -> wired.putAlertManagerDefinition(REGION, workspace, NOTIFYING));
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("IAM enforcement"), refused.getMessage());
    }

    private static String encoded(String file) {
        return Base64.getEncoder().encodeToString(file.getBytes(StandardCharsets.UTF_8));
    }
}
