package io.floci.aws.testing;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.lifecycle.EmulatorInfoController;
import io.floci.aws.lifecycle.InfoContributor;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.inject.Instance;

import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Resets the state of a test's own services as {@code /_floci/state/reset} does, for a test without a running Floci. */
public final class StateResets {

    private StateResets() {
    }

    /** Runs a reset over {@code services}, which wipes {@code storage} before it has them clear their state. */
    public static void reset(StorageFactory storage, Resettable... services) {
        Instance<Resettable> resettables = mock();
        when(resettables.iterator()).thenAnswer(invocation -> List.of(services).iterator());
        Instance<ContainerTeardown> teardowns = mock();
        when(teardowns.iterator()).thenAnswer(invocation -> List.<ContainerTeardown>of().iterator());
        new EmulatorInfoController(null, null, storage, resettables, teardowns, null, null,
                (Instance<InfoContributor>) null, Set::of).reset();
    }
}
