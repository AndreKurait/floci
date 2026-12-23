package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A route write holds the attachment topology lock whatever its target, as the VPC's block association does while it
 * checks the blocks against the routes: a block can't be associated between the check of a route against the VPC's
 * blocks and the route being stored.
 */
@Timeout(30)
class Ec2RouteWriteTopologyLockTest {
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private static final String DESTINATION = "198.51.100.0/24";
    private static final String NEW_BLOCK = "10.2.0.0/16";
    private static final String BLOCK_OF_A_ROUTE = "10.1.0.0/16";

    private final PausingRouteTables tables = new PausingRouteTables();
    private Ec2Service service;
    private String vpcId;
    private String tableId;
    private String gatewayId;
    private String otherGatewayId;

    @BeforeEach
    void createVpcWithATable() {
        service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-route-tables.json", tables));
        vpcId = service.createVpc(REGION, "10.0.0.0/16", false).getVpcId();
        tableId = service.createRouteTable(REGION, vpcId).getRouteTableId();
        gatewayId = service.createInternetGateway(REGION).getInternetGatewayId();
        otherGatewayId = service.createInternetGateway(REGION).getInternetGatewayId();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBlockAssociationWaitsForARouteWriteToAnyTarget(boolean replace) throws Exception {
        if (replace) {
            service.createRoute(REGION, tableId, DESTINATION, null, null, gatewayId, null, null, null);
        }
        tables.pauseWrites = true;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = executor.submit(() -> writeRoute(replace));
            assertTrue(tables.writeEntered.await(5, TimeUnit.SECONDS));
            int blocks = blockCount();

            Future<VpcCidrBlockAssociation> association = startAssociationAndWaitForItToBlock(executor, NEW_BLOCK);

            assertEquals(blocks, blockCount(), "the association must wait until the route is stored");
            tables.releaseWrite.countDown();
            write.get(5, TimeUnit.SECONDS);
            assertEquals(NEW_BLOCK, association.get(5, TimeUnit.SECONDS).getCidrBlock());
            assertEquals(blocks + 1, blockCount());
        } finally {
            tables.releaseWrite.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aBlockEqualToARouteBeingCreatedIsRefusedOnceTheRouteIsStored() throws Exception {
        tables.pauseWrites = true;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = executor.submit(() -> service.createRoute(REGION, tableId, BLOCK_OF_A_ROUTE, null, null,
                    gatewayId, null, null, null));
            assertTrue(tables.writeEntered.await(5, TimeUnit.SECONDS));
            int blocks = blockCount();

            Future<VpcCidrBlockAssociation> association = startAssociationAndWaitForItToBlock(executor, BLOCK_OF_A_ROUTE);

            tables.releaseWrite.countDown();
            write.get(5, TimeUnit.SECONDS);
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> association.get(5, TimeUnit.SECONDS));
            assertEquals("InvalidVpc.Range", assertInstanceOf(AwsException.class, refused.getCause()).getErrorCode());
            assertEquals(blocks, blockCount());
            assertEquals(1, routesTo(BLOCK_OF_A_ROUTE), "the table holds the one route, not a local route besides");
        } finally {
            tables.releaseWrite.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void writeRoute(boolean replace) {
        if (replace) {
            service.replaceRoute(REGION, tableId, DESTINATION, null, null, otherGatewayId, null, null);
        } else {
            service.createRoute(REGION, tableId, DESTINATION, null, null, gatewayId, null, null, null);
        }
    }

    private Future<VpcCidrBlockAssociation> startAssociationAndWaitForItToBlock(ExecutorService executor,
                                                                                 String block)
            throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Thread> associating = new AtomicReference<>();
        Future<VpcCidrBlockAssociation> association = executor.submit(() -> {
            associating.set(Thread.currentThread());
            started.countDown();
            return service.associateVpcCidrBlock(REGION, vpcId, block);
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        await().atMost(5, TimeUnit.SECONDS).until(() -> association.isDone()
                || associating.get().getState() == Thread.State.BLOCKED);
        return association;
    }

    private int blockCount() {
        return service.describeVpcs(REGION, List.of(vpcId), Map.of()).getFirst().getCidrBlockAssociationSet().size();
    }

    private long routesTo(String destination) {
        return service.describeRouteTables(REGION, List.of(tableId), Map.of()).getFirst().getRoutes().stream()
                .filter(route -> destination.equals(route.getDestinationCidrBlock()))
                .count();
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
            if (pauseWrites) {
                writeEntered.countDown();
                awaitRelease(releaseWrite);
            }
            super.put(key, table);
        }
    }
}
