package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.AlertManagerDefinition;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceCallKey;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.aps.ApsValidationAssertions.assertInvalidField;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A workspace's alert notifications are published to Amazon SNS with a key of the workspace's own, which under IAM
 * enforcement is a service-call key for {@code aps.amazonaws.com} and that workspace, so each publish is decided by the
 * topic's access policy as AMP's is. A definition handed to Cortex gets a new key, the one it replaces is retired once
 * Cortex holds the new one, and a definition no longer in Cortex has its key retired. The secret is in the file Cortex
 * is handed alone: never in the definition AMP's API returns, nor in Alertmanager's status.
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
    private final RecordingKeys keys = new RecordingKeys();
    private ApsService service;
    private String workspaceId;
    private String workspaceArn;
    private String tenant;

    /** Mints numbered keys and records what it minted and retired. */
    private static final class RecordingKeys implements ApsPublishKeys {
        final List<Key> minted = new ArrayList<>();
        final List<String> mintedFor = new ArrayList<>();
        final List<Key> retired = new ArrayList<>();

        @Override
        public Key mint(String workspaceArn, String accountId) {
            int n = minted.size() + 1;
            Key key = new Key("AKIAPUBLISHKEY00000" + n, "publish-secret-" + n);
            minted.add(key);
            mintedFor.add(workspaceArn + " " + accountId);
            return key;
        }

        @Override
        public void retire(Key key) {
            if (key != null) {
                retired.add(key);
            }
        }

        Key last() {
            return minted.getLast();
        }
    }

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), mock(TlsCertificateManager.class),
                cortex, () -> "http://floci.test:4566", keys);
        PrometheusWorkspace workspace = service.createWorkspace(REGION, "alerts", null, null);
        workspaceId = workspace.getWorkspaceId();
        workspaceArn = workspace.getArn();
        tenant = ACCOUNT + "_" + workspaceId;
        CortexSidecarManager.Ready ready = new CortexSidecarManager.Ready(CORTEX, 1);
        when(cortex.ready()).thenReturn(Optional.of(ready));
        when(cortex.require()).thenReturn(ready);
        when(cortex.isStarted()).thenReturn(true);
        when(cortex.writeRuntimeConfig(anyString())).thenReturn(true);
    }

    /** The definition Cortex was last handed for the tenant. */
    private String handed() {
        ArgumentCaptor<String> definition = ArgumentCaptor.forClass(String.class);
        verify(cortex, atLeastOnce())
                .putAlertManagerDefinition(eq(CORTEX), eq(tenant), definition.capture());
        return definition.getValue();
    }

    @Test
    void aDefinitionThatNotifiesPublishesWithAKeyMintedForItsWorkspace() {
        AlertManagerDefinition created = service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);

        assertEquals("ACTIVE", created.getStatus());
        assertEquals(List.of(workspaceArn + " " + ACCOUNT), keys.mintedFor);
        String definition = handed();
        assertTrue(definition.contains("access_key: " + keys.last().accessKeyId()), definition);
        assertTrue(definition.contains("secret_key: " + keys.last().secretAccessKey()), definition);
        assertFalse(definition.contains("access_key: " + ACCOUNT), definition);
        assertTrue(keys.retired.isEmpty());
        // AMP's API returns the definition as it was sent, never the file Cortex is handed.
        assertEquals(NOTIFYING, service.describeAlertManagerDefinition(REGION, workspaceId).getEncodedData());
    }

    /** A new definition publishes with a new key, and the one it replaces is retired once Cortex holds it. */
    @Test
    void aReplacedDefinitionRetiresTheKeyItReplacedOnceCortexHoldsTheNewOne() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        ApsPublishKeys.Key first = keys.last();

        service.putAlertManagerDefinition(REGION, workspaceId, NOTIFYING);

        assertEquals(2, keys.minted.size());
        assertEquals(List.of(first), keys.retired);
        assertTrue(handed().contains(keys.last().secretAccessKey()));
    }

    /** One Cortex refuses is never published with: its key is retired, and the one Cortex keeps stays. */
    @Test
    void aDefinitionCortexRefusesHasItsKeyRetiredAndTheHeldOneKept() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        ApsPublishKeys.Key held = keys.last();
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString())).thenReturn("bad route");

        assertThrows(AwsException.class, () -> service.putAlertManagerDefinition(REGION, workspaceId, NOTIFYING));

        assertEquals(List.of(keys.last()), keys.retired);
        assertFalse(keys.retired.contains(held));
    }

    /** A Cortex that fails part way may hold either; the new key is retired, and Cortex is handed it again later. */
    @Test
    void aDefinitionCortexFailsToTakeHasItsKeyRetired() {
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString()))
                .thenThrow(new IllegalStateException("Cortex went away"));

        assertThrows(IllegalStateException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING));

        assertEquals(keys.minted, keys.retired);
    }

    @Test
    void deletingTheDefinitionOrTheWorkspaceRetiresItsKey() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        service.deleteAlertManagerDefinition(REGION, workspaceId);
        assertEquals(List.of(keys.last()), keys.retired);

        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        service.deleteWorkspace(REGION, workspaceId);
        assertEquals(keys.minted, keys.retired);
    }

    /**
     * When Cortex is next used, every stored definition is handed to it again with a new key, so a key from before a
     * restart, which Floci holds nowhere, is never what a definition publishes with; the replaced key is retired.
     */
    @Test
    void cortexIsHandedEveryDefinitionAgainWithNewKeys() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        ApsPublishKeys.Key first = keys.last();
        // Another Cortex, as after a restart: it is handed everything stored.
        when(cortex.require()).thenReturn(new CortexSidecarManager.Ready(CORTEX, 2));

        assertEquals(CORTEX, service.syncedCortex());

        assertEquals(2, keys.minted.size());
        assertEquals(List.of(first), keys.retired);
        assertTrue(handed().contains(keys.last().secretAccessKey()));
    }

    /**
     * Cortex's reason for refusing a definition, or its failure, is answered and stored with the publish key's secret
     * masked, should Cortex quote the file it was handed.
     */
    @Test
    void cortexsReasonsNeverCarryThePublishSecret() {
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString())).thenAnswer(call -> {
            String handed = call.getArgument(2);
            return "line 9: field secret_key not expected near " + handed.substring(handed.indexOf("secret_key"));
        });
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING));
        assertFalse(refused.getMessage().contains(keys.last().secretAccessKey()), refused.getMessage());
        assertTrue(refused.getMessage().contains("<secret>"), refused.getMessage());
        assertInvalidField("data", refused);

        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString())).thenAnswer(call -> {
            String handed = call.getArgument(2);
            throw ApsRequestShapes.invalidField("data", "not expected: " + handed);
        });
        AwsException thrown = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING));
        assertFalse(thrown.getMessage().contains(keys.last().secretAccessKey()), thrown.getMessage());
        assertInvalidField("data", thrown);

        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString())).thenAnswer(call -> {
            String handed = call.getArgument(2);
            throw new AwsException("InternalServerException", "Cortex answered 500: " + handed, 500);
        });
        AwsException failed = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING));
        assertEquals("InternalServerException", failed.getErrorCode());
        assertFalse(failed.getMessage().contains(keys.last().secretAccessKey()), failed.getMessage());
    }

    /** A stored definition a new Cortex refuses is reported failed with a reason that holds no secret. */
    @Test
    void aStoredDefinitionsFailureReasonCarriesNoSecret() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        when(cortex.require()).thenReturn(new CortexSidecarManager.Ready(CORTEX, 2));
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString()))
                .thenAnswer(call -> "refused: " + call.getArgument(2));

        assertEquals(CORTEX, service.syncedCortex());

        AlertManagerDefinition stored = service.describeAlertManagerDefinition(REGION, workspaceId);
        assertEquals("CREATION_FAILED", stored.getStatus());
        assertFalse(stored.getStatusReason().contains(keys.last().secretAccessKey()), stored.getStatusReason());
        assertEquals(keys.minted, keys.retired);
    }

    /** When no Cortex holds the definitions any more, every key it was handed is retired. */
    @Test
    void aCortexThatIsGoneHasItsKeysRetired() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        when(cortex.ready()).thenReturn(Optional.empty());

        service.putAlertManagerDefinition(REGION, workspaceId, NOTIFYING);

        assertEquals(keys.minted, keys.retired);
    }

    /** Alertmanager's status holds the configuration; the key's secret is masked in it as Alertmanager masks one. */
    @Test
    void theStatusCortexGivesHasThePublishSecretMasked() {
        service.createAlertManagerDefinition(REGION, workspaceId, NOTIFYING);
        String secret = keys.last().secretAccessKey();
        byte[] status = ("{\"config\":{\"original\":\"sigv4:\\n  access_key: " + keys.last().accessKeyId()
                + "\\n  secret_key: " + secret + "\\n\"}}").getBytes(StandardCharsets.UTF_8);

        String redacted = new String(service.redactPublishKey(tenant, status), StandardCharsets.UTF_8);

        assertFalse(redacted.contains(secret), redacted);
        assertTrue(redacted.contains("secret_key: <secret>"), redacted);
        byte[] masked = "{\"config\":{\"original\":\"secret_key: <secret>\"}}".getBytes(StandardCharsets.UTF_8);
        assertEquals(new String(masked, StandardCharsets.UTF_8),
                new String(service.redactPublishKey(tenant, masked), StandardCharsets.UTF_8));
    }

    /**
     * Whatever enforcement is, a receiver other than Amazon SNS is refused where the first reading of the file does
     * not find it: here under a second list of receivers, of which Cortex could take the last. No key is minted.
     */
    @Test
    void aReceiverOtherThanSnsIsRefusedWithNoKeyMinted() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, HIDDEN_WEBHOOK));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        verify(cortex, never()).ready();
        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
        assertTrue(keys.minted.isEmpty());
    }

    /**
     * A definition that Cortex would read otherwise than it is read here, or that sends a receiver's requests
     * elsewhere, is refused before Cortex is asked or a key minted, and nothing is stored.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.aps.ApsAlertManagerDefinitionRulesTest#refusedDefinitions")
    void aDefinitionCortexWouldReadOtherwiseOrSendElsewhereIsRefused(String what, String definition, String reason) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, encoded(definition)));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
        verify(cortex, never()).ready();
        verify(cortex, never()).putAlertManagerDefinition(anyString(), anyString(), anyString());
        assertTrue(keys.minted.isEmpty());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAlertManagerDefinition(REGION, workspaceId)).getErrorCode());
    }

    /**
     * The service the application builds reads IAM enforcement from Floci's configuration, each time a key is minted:
     * off, a definition publishes as the workspace's account; on, with a service-call key IAM mints for
     * {@code aps.amazonaws.com}, the workspace and {@code sns:Publish} alone.
     */
    @Test
    void theServiceTheApplicationBuildsMintsAServiceCallKeyUnderEnforcement() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        CortexSidecarManager floci = mock(CortexSidecarManager.class);
        when(floci.flociEndpoint()).thenReturn("http://floci.test:4566");
        IamService iam = mock(IamService.class);
        when(iam.registerServiceCallKey(anyString(), anyString(), any(), anyString(), anyString()))
                .thenAnswer(call -> new ServiceCallKey("AKIAMINTEDBYIAM00001", "minted-secret",
                        call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                        call.getArgument(4)));
        ApsService wired = new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT), config,
                mock(TlsCertificateManager.class), cortex, floci, new ApsLoggingStore(storageFactory),
                mock(CloudWatchLogsService.class), new ApsScraperStore(storageFactory),
                new ApsAnomalyDetectorStore(storageFactory), iam);
        PrometheusWorkspace workspace = wired.createWorkspace(REGION, "wired", null, null);
        String wiredTenant = ACCOUNT + "_" + workspace.getWorkspaceId();

        wired.createAlertManagerDefinition(REGION, workspace.getWorkspaceId(), NOTIFYING);

        ArgumentCaptor<String> off = ArgumentCaptor.forClass(String.class);
        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(wiredTenant), off.capture());
        assertTrue(off.getValue().contains("access_key: \"" + ACCOUNT + "\"")
                || off.getValue().contains("access_key: '" + ACCOUNT + "'")
                || off.getValue().contains("access_key: " + ACCOUNT), off.getValue());
        verify(iam, never()).registerServiceCallKey(anyString(), anyString(), any(), anyString(), anyString());

        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        wired.putAlertManagerDefinition(REGION, workspace.getWorkspaceId(), NOTIFYING);

        verify(iam).registerServiceCallKey("aps", "sns", Set.of("sns:Publish"), workspace.getArn(), ACCOUNT);
        ArgumentCaptor<String> on = ArgumentCaptor.forClass(String.class);
        verify(cortex, times(2)).putAlertManagerDefinition(eq(CORTEX), eq(wiredTenant),
                on.capture());
        assertTrue(on.getValue().contains("access_key: AKIAMINTEDBYIAM00001"), on.getValue());
        assertTrue(on.getValue().contains("secret_key: minted-secret"), on.getValue());
    }

    private static String encoded(String file) {
        return Base64.getEncoder().encodeToString(file.getBytes(StandardCharsets.UTF_8));
    }
}
