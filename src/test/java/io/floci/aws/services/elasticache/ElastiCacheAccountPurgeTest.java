package io.floci.aws.services.elasticache;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the purge of a permanently closed account stops, over the fixture's mocked containers and proxies. */
class ElastiCacheAccountPurgeTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "111111111111";

    private final ElastiCacheServiceFixture fixture = new ElastiCacheServiceFixture();
    private final ElastiCacheService service = fixture.service;
    private AccountAwareStorageBackend<ReplicationGroup> groups;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        groups = (AccountAwareStorageBackend<ReplicationGroup>) fixture.backendsByFile.get("elasticache-groups.json");
    }

    @Test
    void purgingAnAccountStopsItsCachesAndFreesTheirPorts() {
        int port = create("sessions").getProxyPort();
        when(fixture.containerManager.runs("sessions", "container-sessions")).thenReturn(true);
        assertNotEquals(port, create("second").getProxyPort());

        service.purgeAccount(ACCOUNT);

        verify(fixture.proxyManager).stopProxy("sessions");
        verify(fixture.containerManager).stopConfirmed("sessions");
        assertEquals(ReplicationGroupStatus.DELETING, status("sessions"));
        assertEquals(port, create("next").getProxyPort());
    }

    @Test
    void aCacheOfAnotherAccountUnderTheSameIdKeepsRunning() {
        create("sessions");
        when(fixture.containerManager.runs("sessions", "container-sessions")).thenReturn(true);
        ReplicationGroup closed = new ReplicationGroup();
        closed.setReplicationGroupId("sessions");
        closed.setContainerId("container-that-is-gone");
        groups.putForAccount(OTHER, "sessions", closed);

        service.purgeAccount(OTHER);

        verify(fixture.proxyManager, never()).stopProxy(anyString());
        verify(fixture.containerManager, never()).stopConfirmed(anyString());
        assertEquals(ReplicationGroupStatus.AVAILABLE, status("sessions"));
    }

    @Test
    void aContainerThatDoesNotStopHoldsUpOnlyItselfAndIsTriedAgain() {
        int port = create("stuck").getProxyPort();
        create("sessions");
        when(fixture.containerManager.runs("stuck", "container-stuck")).thenReturn(true);
        when(fixture.containerManager.runs("sessions", "container-sessions")).thenReturn(true);
        doThrow(new IllegalStateException("Docker did not answer")).doNothing()
                .when(fixture.containerManager).stopConfirmed("stuck");

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));
        verify(fixture.containerManager).stopConfirmed("sessions");
        assertNotEquals(port, create("meanwhile").getProxyPort());

        service.purgeAccount(ACCOUNT);
        assertEquals(port, create("next").getProxyPort());
    }

    private ReplicationGroupStatus status(String id) {
        return groups.getForAccount(ACCOUNT, id).orElseThrow().getStatus();
    }

    private ReplicationGroup create(String id) {
        return service.createReplicationGroup(id, "group " + id, AuthMode.NO_AUTH, null, "us-east-1");
    }
}
