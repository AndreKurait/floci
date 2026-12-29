package io.floci.aws.services.controltower;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.controltower.model.EnabledBaseline;
import io.floci.aws.services.controltower.model.EnabledControl;
import io.floci.aws.services.controltower.model.LandingZone;
import io.floci.aws.testing.RefusingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;

/**
 * Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags, on a
 * landing zone, an enabled control and an enabled baseline.
 */
class ControlTowerTagCommitTest {
    private static final String ACCOUNT = "000000000101";
    private static final String REGION = "us-east-1";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void aRefusedLandingZoneTagOrUntagLeavesTheStoredTags() throws Exception {
        RefusingStore<LandingZone> store = new RefusingStore<>();
        ControlTowerService service = new ControlTowerService(store, new InMemoryStorage<>(), null);
        String arn = service.createLandingZone(ACCOUNT, REGION, json("""
                {"version":"4.0","tags":{"owner":"platform","env":"prod"},
                 "manifest":{"governedRegions":["us-east-1"],"accessManagement":{"enabled":true}}}
                """)).arn();
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagLandingZone(ACCOUNT, REGION, arn, tags), keys -> service.untagLandingZone(ACCOUNT, REGION, arn, keys),
                () -> service.listLandingZoneTags(ACCOUNT, REGION, arn), () -> service.storedLandingZoneTags(ACCOUNT, REGION, arn));
    }

    @Test
    void aRefusedEnabledControlTagOrUntagLeavesTheStoredTags() throws Exception {
        RefusingStore<EnabledControl> store = new RefusingStore<>();
        ControlTowerControlService service = new ControlTowerControlService(store);
        String arn = service.enable(ACCOUNT, REGION, json("""
                {"controlIdentifier":"arn:aws:controlcatalog:::control/fixture",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-commit1",
                 "tags":{"owner":"platform","env":"prod"}}
                """)).arn();
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagResource(REGION, arn, tags), keys -> service.untagResource(REGION, arn, keys),
                () -> service.listTags(REGION, arn), () -> service.storedTags(ACCOUNT, REGION, arn));
    }

    @Test
    void aRefusedEnabledBaselineTagOrUntagLeavesTheStoredTags() throws Exception {
        RefusingStore<EnabledBaseline> store = new RefusingStore<>();
        ControlTowerService service = new ControlTowerService(new InMemoryStorage<>(), store,
                new ControlTowerControlService(new InMemoryStorage<>()));
        String arn = service.enableBaseline(ACCOUNT, REGION, json("""
                {"baselineIdentifier":"arn:aws:controltower:us-east-1::baseline/17BSJV3IGJ2QSGA2",
                 "baselineVersion":"5.0",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-commit1",
                 "tags":{"owner":"platform","env":"prod"}}
                """)).arn();
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagEnabledBaseline(ACCOUNT, REGION, arn, tags), keys -> service.untagEnabledBaseline(ACCOUNT, REGION, arn, keys),
                () -> service.listEnabledBaselineTags(ACCOUNT, REGION, arn), () -> service.storedEnabledBaselineTags(ACCOUNT, REGION, arn));
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }
}
