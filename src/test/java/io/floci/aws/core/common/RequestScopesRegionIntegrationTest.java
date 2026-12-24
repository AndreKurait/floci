package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class RequestScopesRegionIntegrationTest {

    @Inject
    RegionResolver regionResolver;

    @Inject
    RequestContext requestContext;

    @Test
    void runAsWithRegionSetsTheRegionAndItsPartition() {
        AtomicReference<String> seen = new AtomicReference<>();
        runOffRequestThread(() -> RequestScopes.runAs("111122223333", "cn-north-1",
                () -> seen.set(regionResolver.getAccountId() + "|" + regionResolver.getRegion()
                        + "|" + regionResolver.getPartition())));
        assertEquals("111122223333|cn-north-1|aws-cn", seen.get());
    }

    @Test
    void accountOnlyRunAsLeavesTheDefaultRegion() {
        AtomicReference<String> seen = new AtomicReference<>();
        runOffRequestThread(() -> RequestScopes.runAs("111122223333",
                () -> seen.set(regionResolver.getRegion() + "|" + regionResolver.getPartition())));
        assertEquals(regionResolver.getDefaultRegion() + "|" + regionResolver.getDefaultPartition(), seen.get());
    }

    @Test
    void nestedScopeRestoresTheOuterAccountRegionAndPartition() {
        AtomicReference<String> inner = new AtomicReference<>();
        AtomicReference<String> outerAfter = new AtomicReference<>();
        runOffRequestThread(() -> RequestScopes.runAs("111122223333", "eu-west-1", () -> {
            RequestScopes.runAs("444455556666", "cn-north-1",
                    () -> inner.set(regionResolver.getAccountId() + "|" + regionResolver.getRegion()
                            + "|" + regionResolver.getPartition()));
            outerAfter.set(regionResolver.getAccountId() + "|" + regionResolver.getRegion()
                    + "|" + regionResolver.getPartition());
        }));
        assertEquals("444455556666|cn-north-1|aws-cn", inner.get());
        assertEquals("111122223333|eu-west-1|aws", outerAfter.get());
    }

    @Test
    void regionOutsideEveryPartitionFallsBackToTheDeploymentPartition() {
        AtomicReference<String> seen = new AtomicReference<>();
        runOffRequestThread(() -> RequestScopes.runAs(null, "xx-nowhere-9",
                () -> seen.set(regionResolver.getRegion() + "|" + regionResolver.getPartition())));
        assertEquals("xx-nowhere-9|" + regionResolver.getDefaultPartition(), seen.get());
    }

    @Test
    void callAsReturnsTheBodysValueInTheRegion() {
        AtomicReference<String> result = new AtomicReference<>();
        runOffRequestThread(() -> result.set(
                RequestScopes.callAs(null, "ap-southeast-2", regionResolver::getRegion)));
        assertEquals("ap-southeast-2", result.get());
        assertNotEquals("ap-southeast-2", regionResolver.getDefaultRegion());
    }

    /** An API request reads a KMS alias once, for its check and for what it does, so it has to stay one. */
    @Test
    void callInAccountKeepsAnApiRequestOfThatAccountAndLeavesOneOfAnother() {
        AtomicReference<String> own = new AtomicReference<>();
        AtomicReference<String> other = new AtomicReference<>();
        AtomicReference<String> after = new AtomicReference<>();
        Supplier<String> seen = () -> regionResolver.getAccountId() + "|" + requestContext.isApiRequest();
        runOffRequestThread(() -> RequestScopes.runAs("111122223333", () -> {
            requestContext.setApiRequest(true);
            own.set(RequestScopes.callInAccount("111122223333", "eu-west-1", seen));
            other.set(RequestScopes.callInAccount("444455556666", "eu-west-1", seen));
            after.set(seen.get());
        }));
        assertEquals("111122223333|true", own.get());
        assertEquals("444455556666|false", other.get());
        assertEquals("111122223333|true", after.get());
    }

    /** A check and its handler go by one answer; a stack's next call sees what the one before it changed. */
    @Test
    void onceKeepsAnAnswerInAnApiRequestAlone() {
        AtomicInteger state = new AtomicInteger();
        List<Integer> answers = new CopyOnWriteArrayList<>();
        Runnable ask = () -> answers.add(RequestScopes.once("held", state::incrementAndGet));
        runOffRequestThread(() -> RequestScopes.runAs("111122223333", () -> {
            ask.run();
            ask.run();
            requestContext.setApiRequest(true);
            ask.run();
            ask.run();
            RequestScopes.runAs("111122223333", ask);
        }));
        assertEquals(List.of(1, 2, 3, 3, 4), answers);
    }

    @Test
    void callAsServiceRunsWithoutTheCallersCredentialsAndRestoresThem() {
        AtomicReference<String> inside = new AtomicReference<>();
        AtomicReference<String> after = new AtomicReference<>();
        runOffRequestThread(() -> RequestScopes.runAs("111122223333", () -> {
            requestContext.setAccessKeyId("AKIACALLER");
            requestContext.setSessionToken("caller-token");
            RequestScopes.callAsService("444455556666", "eu-west-1", () -> {
                inside.set(requestContext.getAccessKeyId() + "|" + requestContext.getSessionToken()
                        + "|" + regionResolver.getAccountId() + "|" + regionResolver.getRegion());
                return null;
            });
            after.set(requestContext.getAccessKeyId() + "|" + requestContext.getSessionToken()
                    + "|" + regionResolver.getAccountId());
        }));
        assertEquals("null|null|444455556666|eu-west-1", inside.get());
        assertEquals("AKIACALLER|caller-token|111122223333", after.get());
    }

    @Test
    void runInScopeOpensAnEmptyScopeUnlessOneIsActive() {
        AtomicReference<String> own = new AtomicReference<>();
        AtomicReference<String> nested = new AtomicReference<>();
        runOffRequestThread(() -> {
            RequestScopes.runInScope(() -> {
                own.set(String.valueOf(requestContext.getAccountId()));
                requestContext.setAccountId("111122223333");
                RequestScopes.runInScope(() -> nested.set(requestContext.getAccountId()));
            });
            assertThrows(ContextNotActiveException.class, requestContext::getAccountId);
        });
        assertEquals("null", own.get());
        assertEquals("111122223333", nested.get());
    }

    /**
     * Background workers run on threads with no active request scope; reproduce that. Anything the
     * worker throws, including while a scope is restored after the body, fails the test.
     */
    private static void runOffRequestThread(Runnable body) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (failure.get() != null) {
            throw new AssertionError("background worker failed", failure.get());
        }
    }
}
