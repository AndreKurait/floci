package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A container definition's {@code ulimits}, read where RegisterTaskDefinition keeps them, become Docker ulimits. */
class EcsUlimitsTest {

    @Test
    void everyEntryBecomesADockerUlimitAndMinusOneIsUnlimited() {
        ContainerSpec spec = build(List.of(
                Map.of("name", "memlock", "softLimit", -1, "hardLimit", -1),
                Map.of("name", "nofile", "softLimit", 65536, "hardLimit", 65536)));

        assertEquals(Map.of(
                "memlock", new ContainerSpec.ResourceLimit(-1, -1),
                "nofile", new ContainerSpec.ResourceLimit(65536, 65536)), spec.ulimits());
    }

    @Test
    void unknownNamesAndIncompleteEntriesAreSkipped() {
        Map<String, Object> noHard = new HashMap<>();
        noHard.put("name", "nproc");
        noHard.put("softLimit", 10);
        ContainerSpec spec = build(List.of(
                Map.of("name", "bogus", "softLimit", 1, "hardLimit", 1),
                noHard,
                Map.of("name", "core", "softLimit", 0, "hardLimit", 0)));

        assertEquals(Map.of("core", new ContainerSpec.ResourceLimit(0, 0)), spec.ulimits());
    }

    @Test
    void aDefinitionWithoutUlimitsKeepsTheDaemonDefaults() {
        ContainerDefinition def = new ContainerDefinition();
        ContainerBuilder.Builder builder = new ContainerBuilder(null, null, null).newContainer("busybox:stable");
        EcsUlimits.apply(builder, def);

        assertTrue(builder.build().ulimits().isEmpty());
    }

    private static ContainerSpec build(List<Map<String, Object>> ulimits) {
        ContainerDefinition def = new ContainerDefinition();
        def.setUnparsed(Map.of("ulimits", ulimits));
        ContainerBuilder.Builder spec = new ContainerBuilder(null, null, null).newContainer("busybox:stable");
        EcsUlimits.apply(spec, def);
        return spec.build();
    }
}
