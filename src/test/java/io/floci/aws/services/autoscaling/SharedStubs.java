package io.floci.aws.services.autoscaling;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import static org.mockito.Mockito.mockingDetails;

/** Deep stubs for tests in which several threads read one configuration. */
final class SharedStubs {
    private SharedStubs() {
    }

    /**
     * {@code stub} and the deep stubs it hands out, asked by one thread at a time: Mockito cannot make up the answer to
     * a first call while another thread asks the same mock. Stub everything that a test needs before.
     */
    static <T> T among(Class<T> type, T stub) {
        InvocationHandler oneAtATime = (self, method, arguments) -> {
            Object answer;
            synchronized (stub) {
                answer = method.invoke(stub, arguments);
            }
            return method.getReturnType().isInterface() && mockingDetails(answer).isMock()
                    ? amongUnchecked(method.getReturnType(), answer) : answer;
        };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, oneAtATime));
    }

    private static <T> T amongUnchecked(Class<T> type, Object stub) {
        return among(type, type.cast(stub));
    }
}
