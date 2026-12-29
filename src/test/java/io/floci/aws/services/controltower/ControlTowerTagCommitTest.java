package io.floci.aws.services.controltower;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.controltower.model.EnabledControl;
import io.floci.aws.services.controltower.model.LandingZone;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags, on a
 * landing zone, an enabled control and an enabled baseline.
 */
class ControlTowerTagCommitTest {
    private static final String ACCOUNT = "000000000101";
    private static final String REGION = "us-east-1";
    private static final Map<String, String> TAGS = Map.of("team", "data", "env", "prod");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final AtomicBoolean refuse = new AtomicBoolean();

    private <T> InMemoryStorage<String, T> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, T value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @Test
    void aRefusedLandingZoneTagOrUntagLeavesTheStoredTags() throws Exception {
        InMemoryStorage<String, LandingZone> store = refusingStore();
        ControlTowerService service = new ControlTowerService(store, new InMemoryStorage<>(), null);
        String arn = service.createLandingZone(ACCOUNT, REGION, json("""
                {"version":"4.0","tags":{"team":"data","env":"prod"},
                 "manifest":{"governedRegions":["us-east-1"],"accessManagement":{"enabled":true}}}
                """)).arn();
        assertEquals(TAGS, service.listLandingZoneTags(ACCOUNT, REGION, arn));
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagLandingZone(ACCOUNT, REGION, arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(TAGS, service.listLandingZoneTags(ACCOUNT, REGION, arn));
        assertEquals(TAGS, service.storedLandingZoneTags(ACCOUNT, REGION, arn));
        assertThrows(IllegalStateException.class,
                () -> service.untagLandingZone(ACCOUNT, REGION, arn, List.of("team", "env")));
        assertEquals(TAGS, service.listLandingZoneTags(ACCOUNT, REGION, arn));

        refuse.set(false);
        service.untagLandingZone(ACCOUNT, REGION, arn, List.of("team"));
        assertEquals(Map.of("env", "prod"), service.listLandingZoneTags(ACCOUNT, REGION, arn));
    }

    @Test
    void aRefusedEnabledControlTagOrUntagLeavesTheStoredTags() throws Exception {
        InMemoryStorage<String, EnabledControl> store = refusingStore();
        ControlTowerControlService service = new ControlTowerControlService(store);
        String arn = service.enable(ACCOUNT, REGION, json("""
                {"controlIdentifier":"arn:aws:controlcatalog:::control/fixture",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-commit1",
                 "tags":{"team":"data","env":"prod"}}
                """)).arn();
        assertEquals(TAGS, service.listTags(REGION, arn));
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(TAGS, service.listTags(REGION, arn));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(REGION, arn, List.of("team", "env")));
        assertEquals(TAGS, service.listTags(REGION, arn));

        refuse.set(false);
        service.untagResource(REGION, arn, List.of("team"));
        assertEquals(Map.of("env", "prod"), service.listTags(REGION, arn));
    }

    @Test
    void aRefusedEnabledBaselineTagOrUntagLeavesTheStoredTags() throws Exception {
        ControlTowerService service = new ControlTowerService(new InMemoryStorage<>(), refusingStore(),
                new ControlTowerControlService(new InMemoryStorage<>()));
        String arn = service.enableBaseline(ACCOUNT, REGION, json("""
                {"baselineIdentifier":"arn:aws:controltower:us-east-1::baseline/17BSJV3IGJ2QSGA2",
                 "baselineVersion":"5.0",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-commit1",
                 "tags":{"team":"data","env":"prod"}}
                """)).arn();
        assertEquals(TAGS, service.listEnabledBaselineTags(ACCOUNT, REGION, arn));
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagEnabledBaseline(ACCOUNT, REGION, arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(TAGS, service.listEnabledBaselineTags(ACCOUNT, REGION, arn));
        assertEquals(TAGS, service.storedEnabledBaselineTags(ACCOUNT, REGION, arn));
        assertThrows(IllegalStateException.class,
                () -> service.untagEnabledBaseline(ACCOUNT, REGION, arn, List.of("team", "env")));
        assertEquals(TAGS, service.listEnabledBaselineTags(ACCOUNT, REGION, arn));

        refuse.set(false);
        service.untagEnabledBaseline(ACCOUNT, REGION, arn, List.of("team"));
        assertEquals(Map.of("env", "prod"), service.listEnabledBaselineTags(ACCOUNT, REGION, arn));
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }
}
