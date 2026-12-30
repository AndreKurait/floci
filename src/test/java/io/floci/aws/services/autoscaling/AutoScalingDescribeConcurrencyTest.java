package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Forces a reconciler update into the middle of a public Query response. */
@Timeout(20)
class AutoScalingDescribeConcurrencyTest {
    private static final String REGION = "us-east-1";

    @Test
    void describeSerializesBeforeTheReconcilerChangesItsInstanceList() throws Exception {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "concurrent-description", null, "lt", null, "1", null,
                0, 3, 0, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AutoScalingGroup group = service.describeAutoScalingGroups(
                REGION, List.of("concurrent-description")).getFirst();
        CountDownLatch readingInstance = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch mutationStarted = new CountDownLatch(1);
        CountDownLatch mutationFinished = new CountDownLatch(1);
        AsgInstance first = new AsgInstance() {
            @Override
            public String getInstanceId() {
                readingInstance.countDown();
                try {
                    assertTrue(releaseReader.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                return super.getInstanceId();
            }
        };
        first.setInstanceId("i-before");
        first.setAvailabilityZone("us-east-1a");
        first.setLifecycleState("InService");
        first.setHealthStatus("Healthy");
        group.getInstances().add(first);
        AsgInstance second = new AsgInstance();
        second.setInstanceId("i-after");
        second.setAvailabilityZone("us-east-1a");
        second.setLifecycleState("InService");
        second.setHealthStatus("Healthy");
        AtomicReference<Response> response = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.add("AutoScalingGroupNames.member.1", "concurrent-description");
        Thread reader = Thread.ofPlatform().name("asg-description-reader").unstarted(() -> {
            try {
                response.set(handler.handle("DescribeAutoScalingGroups", parameters, REGION));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        Thread writer = Thread.ofPlatform().name("asg-description-writer").unstarted(() -> {
            mutationStarted.countDown();
            try {
                service.reconcileIfPresent(group, () -> group.getInstances().add(second));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            } finally {
                mutationFinished.countDown();
            }
        });
        try {
            reader.start();
            assertTrue(readingInstance.await(5, TimeUnit.SECONDS));
            writer.start();
            assertTrue(mutationStarted.await(5, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    mutationFinished.getCount() == 0 || writer.getState() == Thread.State.BLOCKED);
        } finally {
            releaseReader.countDown();
            reader.join(5_000);
            if (writer.getState() != Thread.State.NEW) {
                writer.join(5_000);
            }
        }
        assertFalse(reader.isAlive());
        assertFalse(writer.isAlive());
        assertNull(failure.get());
        try (Response described = response.get()) {
            assertEquals(200, described.getStatus(), described.getEntity().toString());
            String xml = described.getEntity().toString();
            assertTrue(xml.contains("<InstanceId>i-before</InstanceId>"), xml);
            assertFalse(xml.contains("<InstanceId>i-after</InstanceId>"), xml);
        }
        assertEquals(2, group.getInstances().size());
        try (Response after = handler.handle("DescribeAutoScalingGroups", parameters, REGION)) {
            assertEquals(200, after.getStatus());
            assertTrue(after.getEntity().toString().contains("<InstanceId>i-after</InstanceId>"));
        }
    }
}
