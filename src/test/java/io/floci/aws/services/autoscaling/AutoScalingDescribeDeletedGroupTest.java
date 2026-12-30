package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Listing every Auto Scaling group while one is deleted: AWS leaves the deleted group out of the
 * answer; the list never fails because an element disappeared while it was written.
 */
@Timeout(60)
class AutoScalingDescribeDeletedGroupTest {
    private static final String REGION = "us-east-1";

    private static AutoScalingService newService() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        return service;
    }

    private static void createGroup(AutoScalingService service, String name) {
        service.createAutoScalingGroup(REGION, name, null, "lt", null, "1", null,
                0, 3, 0, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
    }

    @Test
    void groupDeletedAfterThePageWasReadIsLeftOut() throws Exception {
        AutoScalingService service = newService();
        createGroup(service, "a-kept");
        createGroup(service, "b-deleted");
        AutoScalingGroup kept = service.describeAutoScalingGroups(REGION, List.of("a-kept")).getFirst();
        CountDownLatch writingFirstGroup = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        // The listing is inside the first group's description, with the page already read.
        AsgInstance blocking = new AsgInstance() {
            @Override
            public String getInstanceId() {
                writingFirstGroup.countDown();
                try {
                    assertTrue(releaseReader.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                return "i-kept";
            }
        };
        blocking.setAvailabilityZone("us-east-1a");
        blocking.setLifecycleState("InService");
        blocking.setHealthStatus("Healthy");
        kept.getInstances().add(blocking);

        AtomicReference<Response> response = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        Thread reader = Thread.ofPlatform().name("asg-list-reader").unstarted(() -> {
            try {
                response.set(handler.handle("DescribeAutoScalingGroups", new MultivaluedHashMap<>(), REGION));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        try {
            reader.start();
            assertTrue(writingFirstGroup.await(5, TimeUnit.SECONDS));
            service.deleteAutoScalingGroup(REGION, "b-deleted", false);
        } finally {
            releaseReader.countDown();
            reader.join(10_000);
        }
        assertFalse(reader.isAlive());
        assertNull(failure.get());
        try (Response listed = response.get()) {
            assertEquals(200, listed.getStatus(), listed.getEntity().toString());
            String xml = listed.getEntity().toString();
            assertTrue(xml.contains("<AutoScalingGroupName>a-kept</AutoScalingGroupName>"), xml);
            assertFalse(xml.contains("b-deleted"), xml);
        }
    }

    @Test
    void listingNeverFailsWhileGroupsAreCreatedAndDeleted() throws Exception {
        AutoScalingService service = newService();
        createGroup(service, "stays");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread churn = Thread.ofPlatform().name("asg-churn").unstarted(() -> {
            try {
                for (int i = 0; i < 300 && failure.get() == null; i++) {
                    String name = "churn-" + i;
                    createGroup(service, name);
                    service.deleteAutoScalingGroup(REGION, name, false);
                }
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            } finally {
                done.set(true);
            }
        });
        Thread lister = Thread.ofPlatform().name("asg-lister").unstarted(() -> {
            try {
                while (!done.get() && failure.get() == null) {
                    try (Response listed = handler.handle(
                            "DescribeAutoScalingGroups", new MultivaluedHashMap<>(), REGION)) {
                        assertEquals(200, listed.getStatus(), listed.getEntity().toString());
                    }
                }
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        lister.start();
        churn.start();
        churn.join(50_000);
        lister.join(10_000);
        assertNull(failure.get());
        assertFalse(churn.isAlive());
        assertFalse(lister.isAlive());
    }
}
