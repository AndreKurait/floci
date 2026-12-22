package io.floci.aws.services.lambda;

import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The asynchronous invocation destination router exists as soon as the application has started, before any
 * invocation reaches it. Its first use is on a Lambda retry thread, and creating it there for the first time fails
 * to resolve its {@code EmulatorConfig} once Quarkus has restarted the application in the same JVM.
 *
 * <p>{@link FreshApplication} is this class's own profile, so it always runs on an application Quarkus has just
 * started, after any other profile's, and nothing else has used the router yet.
 */
@QuarkusTest
@TestProfile(AsyncInvokeDestinationRouterStartupIntegrationTest.FreshApplication.class)
class AsyncInvokeDestinationRouterStartupIntegrationTest {

    public static class FreshApplication implements QuarkusTestProfile {
    }

    @Test
    void theRouterIsCreatedAtStartupRatherThanOnItsFirstRetryThread() {
        assertTrue(Arc.container().getActiveContext(ApplicationScoped.class).getState().getContextualInstances()
                        .keySet().stream().anyMatch(bean -> bean.getBeanClass() == AsyncInvokeDestinationRouter.class),
                "the router must already exist when the first asynchronous invocation needs it");
    }
}
