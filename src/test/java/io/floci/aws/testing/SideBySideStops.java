package io.floci.aws.testing;

import org.mockito.Answers;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The answer of a mocked stop that returns only once the expected number of stops have begun, so stops that take turns
 * fail {@link #assertBegunTogether}, also where the code under test catches what a stop throws.
 */
public final class SideBySideStops implements Answer<Object> {

    private final CountDownLatch begun;
    private volatile boolean tookTurns;

    public SideBySideStops(int expected) {
        begun = new CountDownLatch(expected);
    }

    @Override
    public Object answer(InvocationOnMock invocation) throws Throwable {
        begun.countDown();
        if (!begun.await(5, TimeUnit.SECONDS)) {
            tookTurns = true;
            throw new IllegalStateException(begun.getCount() + " stop(s) waited for this one to end");
        }
        return Answers.RETURNS_DEFAULTS.answer(invocation);
    }

    public void assertBegunTogether() {
        assertEquals(0, begun.getCount(), "stops that never began");
        assertFalse(tookTurns, "a stop waited for another one to end");
    }
}
