package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which account a workspace id names for a caller whose own account does not hold it: the one other account of the
 * Region that does, and none when no other account or more than one does, or when only another Region holds it.
 * Outside an API request the data plane serves the caller's own workspaces alone.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsWorkspaceSharingTest {

    private static final String DEFAULT = "000000000000";
    private static final String CALLER = DEFAULT;
    private static final String OWNER = "111111111111";
    private static final String OTHER = "333333333333";

    private final Map<String, StorageBackend<String, ?>> backends = new HashMap<>();
    private ApsService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation -> {
            StorageBackend<String, ?> backend = AccountAwareStorageBackend.inMemory(DEFAULT);
            backends.put(invocation.getArgument(1), backend);
            return backend;
        });
        service = new ApsService(storageFactory, new RegionResolver("us-east-1", CALLER),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), mock(TlsCertificateManager.class),
                mock(CortexAdminClient.class), () -> "http://floci.test:4566");
    }

    private void hold(String account, String region, String workspaceId) {
        hold(account, region, workspaceId, Map.of());
    }

    @SuppressWarnings("unchecked")
    private void hold(String account, String region, String workspaceId, Map<String, String> tags) {
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(workspaceId);
        workspace.setTags(tags);
        workspace.setArn("arn:aws:aps:" + region + ":" + account + ":workspace/" + workspaceId);
        AccountAwareStorageBackend.putInAccount((StorageBackend<String, PrometheusWorkspace>)
                backends.get("aps-workspaces.json"), account, region + "::" + workspaceId, workspace);
    }

    @Test
    void theOneOtherAccountOfTheRegionHoldingTheWorkspaceIsNamed() {
        hold(OWNER, "us-east-1", "ws-shared");

        assertEquals(Optional.of(OWNER), service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-shared"));
        // The holder's own account names no other.
        assertEquals(Optional.empty(), service.sharedWorkspaceHolder(OWNER, "us-east-1", "ws-shared"));
    }

    @Test
    void noAccountIsNamedForTheCallersOwnWorkspaceOrOneNoOtherAccountOrSeveralHold() {
        hold(CALLER, "us-east-1", "ws-own");
        hold(OWNER, "us-east-1", "ws-own");
        assertEquals(Optional.empty(), service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-own"));

        assertEquals(Optional.empty(), service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-nowhere"));

        hold(OWNER, "us-east-1", "ws-twice");
        hold(OTHER, "us-east-1", "ws-twice");
        assertEquals(Optional.empty(), service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-twice"));
    }

    @Test
    void aWorkspaceOfAnotherRegionIsNeverNamed() {
        hold(OWNER, "eu-west-1", "ws-elsewhere");

        assertEquals(Optional.empty(), service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-elsewhere"));
        assertEquals(Optional.of(OWNER), service.sharedWorkspaceHolder(CALLER, "eu-west-1", "ws-elsewhere"));
    }

    /**
     * A shared request is decided on the owner's ARN, so a condition on the workspace's tags reads the owner's
     * workspace: a Deny conditioned on them holds for the other account's caller. A namespace is never shared, so one
     * of another account names no tags.
     */
    @Test
    void aWorkspacesTagsAreReadInTheAccountItsArnNamesAndANamespacesInTheCallersAlone() {
        hold(OWNER, "us-east-1", "ws-prod", Map.of("env", "prod"));

        assertEquals(Map.of("env", "prod"),
                service.storedTags("arn:aws:aps:us-east-1:" + OWNER + ":workspace/ws-prod"));
        assertEquals(Map.of(), service.storedTags("arn:aws:aps:us-east-1:" + OTHER + ":workspace/ws-prod"));
        assertEquals(Map.of(), service.storedTags(
                "arn:aws:aps:us-east-1:" + OWNER + ":rulegroupsnamespace/ws-prod/rules"));
    }

    @Test
    void outsideAnApiRequestDecidedOnASharedWorkspaceOnlyTheCallersOwnIsServed() {
        hold(OWNER, "us-east-1", "ws-shared");
        hold(CALLER, "us-east-1", "ws-own");

        for (boolean shared : new boolean[] {true, false}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.servedWorkspace("us-east-1", "ws-shared", shared));
            assertEquals("ResourceNotFoundException", refused.getErrorCode());
        }
        assertEquals("arn:aws:aps:us-east-1:" + CALLER + ":workspace/ws-own",
                service.servedWorkspace("us-east-1", "ws-own", false).getArn());
    }
}
