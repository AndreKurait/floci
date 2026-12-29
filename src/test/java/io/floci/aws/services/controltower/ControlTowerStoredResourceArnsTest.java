package io.floci.aws.services.controltower;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.controltower.model.EnabledBaseline;
import io.floci.aws.services.controltower.model.LandingZone;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlTowerStoredResourceArnsTest {

    private static final String ACCOUNT = "000000000101";
    private static final String REGION = "us-east-1";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, LandingZone> rawLandingZones = new InMemoryStorage<>();
    private final ControlTowerControlService controls =
            new ControlTowerControlService(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final ControlTowerService landingZones = new ControlTowerService(
            new AccountAwareStorageBackend<>(rawLandingZones, null, ACCOUNT),
            AccountAwareStorageBackend.inMemory(ACCOUNT), controls);
    private final ControlTowerStoredResourceArns stored =
            new ControlTowerStoredResourceArns(landingZones, controls);

    /**
     * IAM's lookup reads the tags of the landing zone, the enabled baseline or the enabled control the ARN names, as
     * the tag calls leave them, and nothing for another account's, another Region's or an unknown one or another
     * service.
     */
    @Test
    void storedTagsAreTheTagsOfTheResourceTheArnNames() throws Exception {
        String landingZone = landingZone("web");
        landingZones.tagLandingZone(ACCOUNT, REGION, landingZone, Map.of("team", "data"));
        String control = controls.enable(ACCOUNT, REGION, json("""
                {"controlIdentifier":"arn:aws:controlcatalog:::control/fixture",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-stored1",
                 "tags":{"team":"web","env":"dev"}}
                """)).arn();
        controls.untagResource(REGION, control, List.of("env"));
        String baseline = landingZones.enableBaseline(ACCOUNT, REGION, json("""
                {"baselineIdentifier":"arn:aws:controltower:us-east-1::baseline/17BSJV3IGJ2QSGA2",
                 "baselineVersion":"5.0",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-stored1",
                 "tags":{"team":"ops"}}
                """)).arn();
        assertEquals(Map.of("team", "ops"), stored.storedTags(baseline));
        landingZones.tagEnabledBaseline(ACCOUNT, REGION, baseline, Map.of("env", "dev"));
        landingZones.untagEnabledBaseline(ACCOUNT, REGION, baseline, List.of("team"));

        assertEquals("controltower", stored.namespace());
        assertEquals(Map.of("team", "data"), stored.storedTags(landingZone));
        assertEquals(Map.of("team", "web"), stored.storedTags(control));
        assertEquals(Map.of("env", "dev"), stored.storedTags(baseline));
        assertTrue(stored.storedTags(baseline.replace(ACCOUNT, "111122223333")).isEmpty());
        assertTrue(stored.storedTags(baseline.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(stored.storedTags(landingZone.replace(ACCOUNT, "111122223333")).isEmpty());
        assertTrue(stored.storedTags(control.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(stored.storedTags(control + "0").isEmpty());
        assertTrue(stored.storedTags("arn:aws:controltower:us-east-1:000000000101:enabledbaseline/ABC").isEmpty());
        assertTrue(stored.storedTags("arn:aws:guardduty:us-east-1:000000000101:detector/abc").isEmpty());
    }

    /**
     * What a landing zone governed goes with it, so nothing of it comes back with the next one, the tags of the Identity
     * Center baseline whose ARN is always the same least of all. Another Region's stays.
     */
    @Test
    void aDecommissionedLandingZoneLeavesNoTagsBehind() throws Exception {
        String landingZone = landingZone("web");
        String identityCenter = "arn:aws:controltower:us-east-1:000000000101:enabledbaseline/FLOCIIDCBASELINE1";
        landingZones.tagEnabledBaseline(ACCOUNT, REGION, identityCenter, Map.of("team", "web"));
        String baseline = landingZones.enableBaseline(ACCOUNT, REGION, baseline(REGION)).arn();
        String control = controls.enable(ACCOUNT, REGION, control()).arn();
        String otherBaseline = landingZones.enableBaseline(ACCOUNT, "us-west-2", baseline("us-west-2")).arn();
        String otherControl = controls.enable(ACCOUNT, "us-west-2", control()).arn();
        assertEquals(Map.of("team", "web"), stored.storedTags(identityCenter));

        landingZones.deleteLandingZone(ACCOUNT, REGION,
                json("{\"landingZoneIdentifier\":\"" + landingZone + "\"}"));
        landingZone("next");

        assertEquals(List.of(identityCenter), landingZones.listEnabledBaselines(ACCOUNT, REGION).stream()
                .map(EnabledBaseline::getArn).toList());
        assertEquals(List.of(), controls.list(REGION, json("{}")).controls());
        for (String gone : List.of(identityCenter, baseline, control)) {
            assertEquals(Map.of(), stored.storedTags(gone), gone);
        }
        assertEquals(Map.of("team", "ops"), stored.storedTags(otherBaseline));
        assertEquals(Map.of("team", "ops"), stored.storedTags(otherControl));
    }

    private JsonNode baseline(String region) throws Exception {
        return json("""
                {"baselineIdentifier":"arn:aws:controltower:%s::baseline/17BSJV3IGJ2QSGA2","baselineVersion":"5.0",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-stored1","tags":{"team":"ops"}}
                """.formatted(region));
    }

    private JsonNode control() throws Exception {
        return json("""
                {"controlIdentifier":"arn:aws:controlcatalog:::control/fixture",
                 "targetIdentifier":"arn:aws:organizations::000000000101:ou/o-test/ou-stored1","tags":{"team":"ops"}}
                """);
    }

    /** A landing zone stored before storage was account-aware is read in place: the lookup migrates nothing. */
    @Test
    void storedTagsReadAPreAccountAwareLandingZoneInPlace() throws Exception {
        String landingZone = landingZone("data");
        rawLandingZones.put(REGION, rawLandingZones.get(ACCOUNT + "/" + REGION).orElseThrow());
        rawLandingZones.delete(ACCOUNT + "/" + REGION);

        assertEquals(Map.of("team", "data"), stored.storedTags(landingZone));
        assertEquals(Set.of(REGION), rawLandingZones.keys());
    }

    /** The ARN of the landing zone created for the account in the Region, tagged with the team. */
    private String landingZone(String team) throws Exception {
        return landingZones.createLandingZone(ACCOUNT, REGION, json("""
                {"version":"4.0","tags":{"team":"%s"},
                 "manifest":{"governedRegions":["us-east-1"],"accessManagement":{"enabled":true}}}
                """.formatted(team))).arn();
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }
}
