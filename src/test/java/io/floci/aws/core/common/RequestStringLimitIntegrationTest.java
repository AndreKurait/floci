package io.floci.aws.core.common;

import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** The mapper Quarkus reads requests with takes the string limit the running program is configured with. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class RequestStringLimitIntegrationTest {

    @Inject
    ObjectMapper mapper;

    @Test
    void theLimitIsReadByTheRunningProgram() {
        StreamReadConstraints limits = mapper.tokenStreamFactory().streamReadConstraints();
        assertInstanceOf(JacksonConfig.RunningReadConstraints.class, limits);
        assertEquals(IndependentServiceSettingsProfile.MAX_STRING_LENGTH, limits.getMaxStringLength());
        assertEquals(1000, limits.getMaxNestingDepth());
    }
}
