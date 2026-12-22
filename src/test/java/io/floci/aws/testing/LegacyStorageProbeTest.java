package io.floci.aws.testing;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyStorageProbeTest {
    private static final String ACCOUNT = "123456789012";

    @Test
    void sharedCoreMemoryDelegateIsObservedWithoutAForkBackendCast() throws Exception {
        // The core and AWS memory implementations share the same class name.
        io.floci.core.storage.InMemoryStorage<String, Object> delegate =
                new io.floci.core.storage.InMemoryStorage<>();
        AccountAwareStorageBackend<Object> scoped = new AccountAwareStorageBackend<>(delegate, null, ACCOUNT);
        LegacyStorageProbe<Object> probe = LegacyStorageProbe.of(scoped);
        Object value = new Object();

        probe.put("legacy", value);

        assertSame(value, delegate.get("legacy").orElseThrow());
        assertSame(value, probe.get("legacy").orElseThrow());
        assertEquals(Set.of("legacy"), probe.keys());
        assertTrue(delegate.get(ACCOUNT + "/legacy").isEmpty());
    }

    @Test
    void observingLegacyRowsLeavesTheirRawKeysAndIdentityUnchanged() throws Exception {
        InMemoryStorage<String, Object> delegate = new InMemoryStorage<>();
        AccountAwareStorageBackend<Object> scoped = new AccountAwareStorageBackend<>(delegate, null, ACCOUNT);
        LegacyStorageProbe<Object> probe = LegacyStorageProbe.of(scoped);
        Object value = new Object();

        probe.put("legacy", value);

        assertSame(value, delegate.get("legacy").orElseThrow());
        assertSame(value, probe.get("legacy").orElseThrow());
        assertEquals(Set.of("legacy"), probe.keys());
        assertTrue(delegate.get(ACCOUNT + "/legacy").isEmpty());
    }

    @Test
    void anAuthorizedScopedReadMigratesTheSameActualDelegate() throws Exception {
        InMemoryStorage<String, Object> delegate = new InMemoryStorage<>();
        AccountAwareStorageBackend<Object> scoped = new AccountAwareStorageBackend<>(delegate, null, ACCOUNT);
        LegacyStorageProbe<Object> probe = LegacyStorageProbe.of(scoped);
        Object value = new Object();
        probe.put("legacy", value);

        assertSame(value, scoped.get("legacy").orElseThrow());

        assertTrue(probe.get("legacy").isEmpty());
        assertSame(value, probe.get(ACCOUNT + "/legacy").orElseThrow());
        probe.delete(ACCOUNT + "/legacy");
        assertTrue(delegate.isEmpty());
    }

    @Test
    void scopedWritesStayVisibleUnderTheirOriginalAccountKeys() throws Exception {
        InMemoryStorage<String, Object> delegate = new InMemoryStorage<>();
        AccountAwareStorageBackend<Object> scoped = new AccountAwareStorageBackend<>(delegate, null, ACCOUNT);
        LegacyStorageProbe<Object> probe = LegacyStorageProbe.of(scoped);
        Object value = new Object();

        scoped.put("owned", value);

        assertSame(value, probe.get(ACCOUNT + "/owned").orElseThrow());
        assertTrue(probe.get("owned").isEmpty());
        assertEquals(Set.of(ACCOUNT + "/owned"), probe.keys());
    }
}
