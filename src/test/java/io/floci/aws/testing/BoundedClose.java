package io.floci.aws.testing;

import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.jboss.logging.Logger;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Closes a database driver without waiting for it forever. The Neo4j driver's {@code close()} and Gremlin's
 * {@code Cluster.close()} wait on the future of their {@code closeAsync()} in a loop that an interrupt does not leave
 * (Neo4j retries {@code get()} after every interrupt, Gremlin calls {@code join()}), so JUnit's {@code @Timeout}
 * cannot free a close that never completes: on 2026-12-22 one such close held a nightly job for 55 minutes until its
 * limit cancelled it. A close that outlasts {@link #LIMIT} is logged and left behind: the test already has its answer,
 * and its container goes with the cluster the test deletes.
 */
public final class BoundedClose {

    /** Long enough for Netty's graceful shutdown (a 2 second quiet period, 15 seconds at most), which Gremlin awaits. */
    public static final Duration LIMIT = Duration.ofSeconds(30);

    private static final Logger LOG = Logger.getLogger(BoundedClose.class);

    private BoundedClose() {
    }

    /** A Bolt driver whose {@code close()} gives up after {@link #LIMIT}; everything else is the real driver's. */
    public static Driver driver(String uri, AuthToken token) {
        return bounded(GraphDatabase.driver(uri, token), uri, LIMIT);
    }

    static Driver bounded(Driver driver, String uri, Duration limit) {
        return (Driver) Proxy.newProxyInstance(Driver.class.getClassLoader(), new Class<?>[] {Driver.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("close") && method.getParameterCount() == 0) {
                        await("Neo4j driver " + uri, driver.closeAsync(), limit);
                        return null;
                    }
                    try {
                        return method.invoke(driver, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** Closes a Gremlin cluster, waiting at most {@link #LIMIT}. */
    public static void close(Cluster cluster) {
        await("Gremlin cluster", cluster.closeAsync(), LIMIT);
    }

    /**
     * Waits up to {@code limit} for {@code closing}. Returns whether it completed: a close that is still running when
     * the limit passes, or when the thread is interrupted, is logged and abandoned. A close that failed rethrows its
     * cause, as the blocking {@code close()} does.
     */
    static boolean await(String what, CompletionStage<?> closing, Duration limit) {
        try {
            closing.toCompletableFuture().get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            LOG.warnv("{0} did not close within {1}; leaving it open", what, limit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnv("{0} was still closing when its thread was interrupted; leaving it open", what);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException(what + " failed to close", e.getCause());
        }
        return false;
    }
}
