package io.floci.aws.testing;

import io.quarkus.test.junit.QuarkusMock;
import org.mockito.Mockito;

import java.util.function.Consumer;

/**
 * Replaces a bean with a mock that is already stubbed when it goes live.
 *
 * <p>Stubbing a mock that is already installed is racy: Mockito keeps the call being stubbed on the mock, not on
 * the thread, so a background thread that calls the live mock between {@code when(mock.call(...))} and
 * {@code .thenAnswer(...)} takes the stubbing and the test's own call then answers {@code null}. Here the mock is
 * built and stubbed first and only then handed to the container, so no other thread can reach it half-stubbed.
 * The mock lasts for the current test.
 *
 * <p>A test field that is also marked {@code @InjectMock} keeps a bare mock behind the bean from the start of the
 * test until the stubbed one replaces it, so nothing reaches the real bean while the test sets itself up.
 */
public final class StubbedMocks {

    private StubbedMocks() {
    }

    /**
     * Mocks {@code type}, runs {@code stubbing} on the mock before anything else can see it, installs it for
     * the bean of that type and returns it, for the test's own {@code verify(...)} calls. Call it again in a
     * test to replace the stubbing with a fresh mock.
     */
    public static <T> T install(Class<T> type, Consumer<T> stubbing) {
        T mock = Mockito.mock(type);
        stubbing.accept(mock);
        QuarkusMock.installMockForType(mock, type);
        return mock;
    }

    /**
     * As {@link #install}, for a mock whose stubbed methods declare a checked exception, such as
     * {@code RedshiftDataConnectionFactory.open(...)}.
     */
    public static <T> T installThrowing(Class<T> type, ThrowingStubbing<T> stubbing) throws Exception {
        T mock = Mockito.mock(type);
        stubbing.stub(mock);
        QuarkusMock.installMockForType(mock, type);
        return mock;
    }

    /** Stubbing that may throw the checked exception a stubbed method declares. */
    @FunctionalInterface
    public interface ThrowingStubbing<T> {
        void stub(T mock) throws Exception;
    }
}
