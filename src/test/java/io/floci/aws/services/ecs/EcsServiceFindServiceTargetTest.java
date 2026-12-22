package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request names a service's cluster and the service by name or by ARN, and the cluster may be left out for the
 * {@code default} one. {@code findServiceTarget} settles which service that is, so that a caller checks its access to
 * the service ECS finds and no other.
 */
class EcsServiceFindServiceTargetTest {

    private EcsService ecs;
    private EcsCluster main;
    private EcsCluster standard;
    private EcsServiceModel web;
    private EcsServiceModel api;

    @BeforeEach
    void setUp() {
        ecs = EcsServiceFixtures.mockModeService();
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        ecs.registerTaskDefinition("web", List.of(app), null, null, null, null, null, List.of(), REGION);
        main = ecs.createCluster("main", REGION);
        standard = ecs.createCluster("default", REGION);
        web = ecs.createService("main", "web", "web", 0, LaunchType.FARGATE, List.of(), null, REGION);
        api = ecs.createService("default", "api", "web", 0, LaunchType.FARGATE, List.of(), null, REGION);
    }

    @Test
    void aClusterAndServiceNamedByTheirNamesAreFound() {
        assertTarget(ecs.findServiceTarget("main", "web", REGION), main, web);
    }

    @Test
    void aClusterAndServiceNamedByTheirArnsAreFoundAsTheSameServiceAsTheirNames() {
        assertEquals(ecs.findServiceTarget("main", "web", REGION),
                ecs.findServiceTarget(main.getClusterArn(), web.getServiceArn(), REGION));
        assertEquals(ecs.findServiceTarget("main", "web", REGION),
                ecs.findServiceTarget("main", web.getServiceArn(), REGION));
        assertEquals(ecs.findServiceTarget("main", "web", REGION),
                ecs.findServiceTarget(main.getClusterArn(), "web", REGION));
    }

    @Test
    void aBlankOrMissingClusterIsTheDefaultCluster() {
        assertTarget(ecs.findServiceTarget(null, "api", REGION), standard, api);
        assertTarget(ecs.findServiceTarget("", "api", REGION), standard, api);
        assertTarget(ecs.findServiceTarget(" ", "api", REGION), standard, api);
        assertTrue(ecs.findServiceTarget(null, "web", REGION).isEmpty());
    }

    @Test
    void aServiceOfAnotherClusterIsNotFound() {
        assertTrue(ecs.findServiceTarget("default", "web", REGION).isEmpty());
        assertTrue(ecs.findServiceTarget(standard.getClusterArn(), web.getServiceArn(), REGION).isEmpty());
        assertTrue(ecs.findServiceTarget("main", api.getServiceArn(), REGION).isEmpty());
    }

    @Test
    void anUnknownClusterOrServiceIsNotFound() {
        assertTrue(ecs.findServiceTarget("missing", "web", REGION).isEmpty());
        assertTrue(ecs.findServiceTarget("main", "missing", REGION).isEmpty());
        assertTrue(ecs.findServiceTarget("main", null, REGION).isEmpty());
    }

    @Test
    void lookingForAServiceCreatesNothing() {
        assertTrue(ecs.findServiceTarget("fresh", "web", REGION).isEmpty());
        assertTrue(ecs.findServiceTarget(null, "missing", REGION).isEmpty());

        assertEquals(2, ecs.listClusters(REGION).size());
    }

    private static void assertTarget(Optional<EcsService.ServiceTarget> found, EcsCluster cluster,
                                     EcsServiceModel service) {
        assertEquals(Optional.of(new EcsService.ServiceTarget(cluster.getClusterName(), cluster.getClusterArn(),
                service.getServiceName(), service.getServiceArn())), found);
    }
}
