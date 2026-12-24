package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StorageCheckedFlushTest {
    @TempDir
    Path directory;

    @Test
    void memoryModeAcknowledgesItsNonPersistentContract() {
        InMemoryStorage<String, String> store = new InMemoryStorage<>();
        store.put("key", "value");
        assertDoesNotThrow(store::flushOrThrow);
        assertEquals("value", store.get("key").orElseThrow());
    }

    @Test
    void unsupportedBackendCannotSilentlyAcknowledgePersistence() {
        StorageBackend<?, ?> store = mock(StorageBackend.class, CALLS_REAL_METHODS);
        assertThrows(UnsupportedOperationException.class, store::flushOrThrow);
    }

    @Test
    void regionViewDelegatesCheckedPersistenceFailure() {
        StorageBackend<String, String> delegate = mock(StorageBackend.class);
        RegionScopedStorage<String> view = RegionScopedStorage.versioned(delegate, mock(RegionResolver.class));
        UncheckedIOException failure = new UncheckedIOException(new IOException("disk unavailable"));
        doThrow(failure).when(delegate).flushOrThrow();
        assertSame(failure, assertThrows(UncheckedIOException.class, view::flushOrThrow));
        verify(delegate).flushOrThrow();
        verify(delegate, never()).flush();
    }
}
