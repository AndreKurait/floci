package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class Ec2TransitGatewayRouteWriteRaceTest {
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private static final String TABLE = "rtb-0123456789abcdef0";
    private static final String ATTACHMENT = "tgw-attach-0123456789abcdef0";
    private static final String GATEWAY = "tgw-0123456789abcdef0";
    private static final String DESTINATION = "198.51.100.0/24";
    private static final String ORIGINAL_GATEWAY = "igw-original";

    private final PausingRouteTables tables = new PausingRouteTables();
    private final RecordingAttachments attachments = new RecordingAttachments();
    private Ec2Service service;

    @BeforeEach
    void initializeStoresBeforeStartingTheRace() {
        service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-route-tables.json", tables)
                .withStore("ec2-transit-gateway-vpc-attachments.json", attachments));
        service.describeRouteTables(REGION, List.of(), Map.of());

        TransitGatewayVpcAttachment attachment = new TransitGatewayVpcAttachment();
        attachment.setTransitGatewayAttachmentId(ATTACHMENT);
        attachment.setTransitGatewayId(GATEWAY);
        attachment.setVpcId("vpc-route-write-race");
        attachment.setVpcOwnerId(ACCOUNT);
        attachment.setTransitGatewayOwnerId(ACCOUNT);
        attachment.setRegion(REGION);
        attachment.setState("available");
        attachments.put(key(ATTACHMENT), attachment);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingTheAttachmentWaitsForAnAcceptedRouteWriteButNotItsListener(boolean replace) throws Exception {
        storeTable(replace);
        CountDownLatch listenerEntered = new CountDownLatch(1);
        CountDownLatch releaseListener = new CountDownLatch(1);
        service.addRouteTableListener((region, table) -> {
            if (TABLE.equals(table.getRouteTableId())) {
                listenerEntered.countDown();
                awaitRelease(releaseListener);
            }
        });
        tables.pauseWrites = true;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = executor.submit(() -> writeRoute(replace));
            assertTrue(tables.writeEntered.await(5, TimeUnit.SECONDS));

            CountDownLatch deletionStarted = new CountDownLatch(1);
            AtomicReference<Thread> deleting = new AtomicReference<>();
            Future<TransitGatewayVpcAttachment> deletion = executor.submit(() -> {
                deleting.set(Thread.currentThread());
                deletionStarted.countDown();
                return service.deleteTransitGatewayVpcAttachment(REGION, ATTACHMENT);
            });
            assertTrue(deletionStarted.await(5, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).until(() -> attachments.deletionStored.getCount() == 0
                    || deletion.isDone() || deleting.get().getState() == Thread.State.BLOCKED);
            assertEquals(1, attachments.deletionStored.getCount(),
                    "attachment deletion must wait until the accepted route is persisted");

            tables.releaseWrite.countDown();
            assertTrue(listenerEntered.await(5, TimeUnit.SECONDS));
            assertTrue(attachments.deletionStored.await(5, TimeUnit.SECONDS),
                    "the route listener must not retain the attachment topology lock");
            assertEquals("deleted", deletion.get(5, TimeUnit.SECONDS).getState());
            releaseListener.countDown();
            write.get(5, TimeUnit.SECONDS);

            Route route = described().getRoutes().getFirst();
            assertEquals(GATEWAY, route.getTransitGatewayId());
            assertEquals("blackhole", route.getState(), "the later attachment deletion leaves the route in place");
        } finally {
            tables.releaseWrite.countDown();
            releaseListener.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWriteAfterAttachmentDeletionFailsWithoutChangingTheTable(boolean replace) {
        storeTable(replace);
        service.deleteTransitGatewayVpcAttachment(REGION, ATTACHMENT);

        AwsException error = assertThrows(AwsException.class, () -> writeRoute(replace));

        assertEquals("InvalidTransitGatewayID.NotFound", error.getErrorCode());
        List<Route> routes = described().getRoutes();
        assertEquals(replace ? 1 : 0, routes.size());
        if (replace) {
            assertEquals(ORIGINAL_GATEWAY, routes.getFirst().getGatewayId());
        }
    }

    private void writeRoute(boolean replace) {
        if (replace) {
            service.replaceRoute(REGION, TABLE, DESTINATION, null, null, null, null, null,
                    null, null, GATEWAY, List.of(), false, false);
        } else {
            service.createRoute(REGION, TABLE, DESTINATION, null, null, null, null, null,
                    null, null, null, GATEWAY, List.of());
        }
    }

    private void storeTable(boolean existingRoute) {
        RouteTable table = new RouteTable();
        table.setRouteTableId(TABLE);
        table.setVpcId("vpc-route-write-race");
        table.setOwnerId(ACCOUNT);
        table.setRegion(REGION);
        table.setRoutes(existingRoute ? List.of(new Route(DESTINATION, ORIGINAL_GATEWAY, "CreateRoute")) : List.of());
        tables.put(key(TABLE), table);
    }

    private RouteTable described() {
        return service.describeRouteTables(REGION, List.of(TABLE), Map.of()).getFirst();
    }

    private static String key(String id) {
        return ACCOUNT + "/" + REGION + "::" + id;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS), "controlled operation was not released");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Controlled operation was interrupted", interrupted);
        }
    }

    private static final class PausingRouteTables extends InMemoryStorage<String, RouteTable> {
        private final CountDownLatch writeEntered = new CountDownLatch(1);
        private final CountDownLatch releaseWrite = new CountDownLatch(1);
        private volatile boolean pauseWrites;

        @Override
        public void put(String key, RouteTable table) {
            if (pauseWrites && TABLE.equals(table.getRouteTableId())) {
                writeEntered.countDown();
                awaitRelease(releaseWrite);
            }
            super.put(key, table);
        }
    }

    private static final class RecordingAttachments extends InMemoryStorage<String, TransitGatewayVpcAttachment> {
        private final CountDownLatch deletionStored = new CountDownLatch(1);

        @Override
        public void put(String key, TransitGatewayVpcAttachment attachment) {
            super.put(key, attachment);
            if ("deleted".equals(attachment.getState())) {
                deletionStored.countDown();
            }
        }
    }
}
