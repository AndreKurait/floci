package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A Floci that keeps its state in files knows its state directory's ID once it has started. */
@QuarkusTest
@TestProfile(StateDirectoryIdIntegrationTest.Profile.class)
class StateDirectoryIdIntegrationTest {

    private static final String DIRECTORY = "target/state-directory-id";

    @Inject
    EmulatorConfig config;

    @Test
    void whatFlociCreatesNamesTheIdInTheStateDirectory() throws IOException {
        String state = FlociOwnership.labels(config).get(ContainerStorageHelper.STATE_LABEL);

        assertTrue(state.matches("[0-9a-f]{32}"), state);
        assertTrue(Files.readString(Path.of(DIRECTORY, StateDirectoryId.FILE)).contains("\"id\":\"" + state + "\""));
        assertEquals(state, ContainerStorageHelper.ownedIdentityLabels(config, "eks", "c", "000000000000", "us-east-1")
                .get(ContainerStorageHelper.STATE_LABEL));
    }

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.storage.mode", "persistent", "floci.storage.persistent-path", DIRECTORY);
        }
    }
}
