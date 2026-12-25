package io.floci.aws.testing;

import io.quarkus.test.junit.QuarkusMock;
import org.mockito.Mockito;

import java.util.Objects;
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
     * As {@link #install}, for a bean the test spies on with {@code @InjectSpy}. The spy behind the field is
     * live the whole time the test sets itself up, so stubbing it has the same race. Here a second spy is built
     * from the bean that {@code current} spies on, stubbed before anything else can see it, and installed for
     * the bean in the place of the first; the real methods still run on it. It copies the fields of that bean
     * when it is built, as the spy behind {@code @InjectSpy} did, so a field that a method replaces after that
     * is the new spy's own. Assign the result to the test field, which then verifies and calls the spy that is
     * live. Stub with {@code doReturn(...).when(spy)}, never {@code when(spy.call(...))}, which would run the
     * real method while the spy is stubbed.
     */
    @SuppressWarnings("unchecked")
    public static <T> T installSpy(Class<T> type, T current, Consumer<T> stubbing) {
        T bean = (T) Objects.requireNonNull(Mockito.mockingDetails(current).getMockCreationSettings()
                .getSpiedInstance(), "the field is not an @InjectSpy spy");
        T spy = Mockito.spy(bean);
        stubbing.accept(spy);
        QuarkusMock.installMockForType(spy, type);
        return spy;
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
