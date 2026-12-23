package io.floci.aws.core.common;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The order of a purge, and what a service that cannot purge the account leaves behind. */
class AccountPurgeTest {

    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";

    @TempDir
    Path directory;

    private StorageFactory storageFactory;
    private AccountAwareStorageBackend<String> records;

    @BeforeEach
    void storeARecordInEachAccount() {
        storageFactory = StorageFactories.open(directory, "memory", OPEN);
        records = storageFactory.create("svc", "svc-records.json", new TypeReference<>() {});
        records.putForAccount(CLOSED, "record", "of the closed account");
        records.putForAccount(OPEN, "record", "of the open account");
    }

    @Test
    void aServicePurgesTheAccountWhileItsRecordsAreStillThere() {
        List<String> seen = new ArrayList<>();

        accountPurge(account -> seen.add(records.getForAccount(account, "record").orElse("<deleted>"))).purge(CLOSED);

        assertEquals(List.of("of the closed account"), seen);
        assertEquals(Set.of(), records.keysIn(CLOSED));
        assertTrue(storageFactory.isPurged(CLOSED));
        assertEquals(Optional.of("of the open account"), records.getForAccount(OPEN, "record"));
    }

    @Test
    void aServiceThatFailsKeepsTheRecordsUntilALaterPurgeSucceeds() {
        IllegalStateException inUse = new IllegalStateException("file in use");
        AtomicBoolean failing = new AtomicBoolean(true);
        List<String> purgedByTheNextService = new ArrayList<>();
        AccountPurge purge = accountPurge(account -> {
            if (failing.get()) {
                throw inUse;
            }
        }, purgedByTheNextService::add);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> purge.purge(CLOSED));

        assertArrayEquals(new Throwable[] {inUse}, failure.getSuppressed());
        assertEquals(List.of(CLOSED), purgedByTheNextService);
        assertEquals(Set.of("record"), records.keysIn(CLOSED));
        assertFalse(storageFactory.isPurged(CLOSED));

        failing.set(false);
        purge.purge(CLOSED);

        assertEquals(Set.of(), records.keysIn(CLOSED));
        assertTrue(storageFactory.isPurged(CLOSED));
    }

    @Test
    void servicesPurgeInTheirOrderAndALaterOneFollowsAFailure() {
        List<String> purged = new ArrayList<>();

        assertThrows(IllegalStateException.class, () -> accountPurge(ordered(2, () -> purged.add("network")),
                ordered(1, () -> {
                    purged.add("instance");
                    throw new IllegalStateException("still running");
                }), account -> purged.add("load balancer")).purge(CLOSED));

        assertEquals(List.of("load balancer", "instance", "network"), purged);
    }

    @Test
    void ec2InstancesEndAfterTheOtherServicesAndTheirNetworksLast() {
        VpcNetworkManager networks = inItsOwnOrder(VpcNetworkManager.class);
        VpcRoutingManager routes = inItsOwnOrder(VpcRoutingManager.class);
        SecurityGroupFirewallManager firewalls = inItsOwnOrder(SecurityGroupFirewallManager.class);
        Ec2Service instances = inItsOwnOrder(Ec2Service.class);
        AccountPurgeable another = inItsOwnOrder(AccountPurgeable.class);

        accountPurge(networks, routes, firewalls, instances, another).purge(CLOSED);

        InOrder order = inOrder(another, instances, firewalls, routes, networks);
        order.verify(another).purgeAccount(CLOSED);
        order.verify(instances).purgeAccount(CLOSED);
        order.verify(firewalls).purgeAccount(CLOSED);
        order.verify(routes).purgeAccount(CLOSED);
        order.verify(networks).purgeAccount(CLOSED);
    }

    private static <T extends AccountPurgeable> T inItsOwnOrder(Class<T> type) {
        T service = mock(type);
        when(service.purgeOrder()).thenCallRealMethod();
        return service;
    }

    private static AccountPurgeable ordered(int order, Runnable purge) {
        return new AccountPurgeable() {
            @Override
            public void purgeAccount(String accountId) {
                purge.run();
            }

            @Override
            public int purgeOrder() {
                return order;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private AccountPurge accountPurge(AccountPurgeable... services) {
        Instance<AccountPurgeable> purgeables = mock(Instance.class);
        when(purgeables.iterator()).thenAnswer(invocation -> List.of(services).iterator());
        return new AccountPurge(purgeables, storageFactory);
    }
}
