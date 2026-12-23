package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkloadEndpointEnvironmentTest {

    @Test
    void spoofingReachesAwsByNameOnlyThroughFlocisResolver() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, false, true));
        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, true, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false, false));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true, false));
    }

    @Test
    void routingOfThePublicAwsApiReachesOnlyAWorkloadInAVpcThroughFlocisResolver() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, true, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true, false));
    }

    @Test
    void neitherSettingLeavesTheEndpointInPlace() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false, true));
    }

    @Test
    void theVariablesAreRemovedOnlyWithFlocisResolverAndNoHostCredentials() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", false, () -> null,
                () -> null));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", false,
                () -> WorkloadEndpointEnvironment.noResolverOn(Optional.of("floci-net")), () -> null));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", false, () -> null,
                () -> WorkloadEndpointEnvironment.HOST_CREDENTIALS));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", false, () -> null,
                () -> WorkloadEndpointEnvironment.MOUNTED_AWS_CONFIG));
    }

    @Test
    void withoutAwsNamesToAnswerNeitherTheResolverNorTheCredentialsAreAsked() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", true,
                () -> fail("asked for the resolver"), () -> fail("asked for the credentials")));
    }

    @Test
    void aWorkloadThatKeepsTheVariablesSaysWhyOnceAtInfoPerLauncherAndReason() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(true);
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(WorkloadEndpointEnvironment.class.getName());
        Level level = logger.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getLevel() + " " + record.getMessage() + " " + Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            for (int launch = 0; launch < 3; launch++) {
                WorkloadEndpointEnvironment.removesEndpointVariables(config, "OnceTest", false,
                        () -> WorkloadEndpointEnvironment.noResolverOn(Optional.empty()), () -> null);
                WorkloadEndpointEnvironment.removesEndpointVariables(config, "OnceTest", false, () -> null,
                        () -> WorkloadEndpointEnvironment.HOST_CREDENTIALS);
            }
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }

        for (String reason : List.of("no Floci resolver on the default bridge network",
                WorkloadEndpointEnvironment.HOST_CREDENTIALS)) {
            List<String> lines = logged.stream().filter(line -> line.contains("OnceTest") && line.contains(reason))
                    .toList();
            assertEquals(3, lines.size(), logged.toString());
            assertEquals(1, lines.stream().filter(line -> line.startsWith("INFO")).count(), logged.toString());
        }
    }

    @Test
    void stripRemovesOnlyFlociEndpointVariables() {
        List<String> environment = new ArrayList<>(List.of("AWS_REGION=eu-west-1", "AWS_ENDPOINT_URL=http://floci:4566",
                "AWS_ENDPOINT_URL_S3=http://floci:4566", "FLOCI_ENDPOINT=http://floci:4566", "FLOCI_HOSTNAME=floci",
                "AWS_ENDPOINT_URLS=keep", "APP=1"));

        WorkloadEndpointEnvironment.strip(environment);

        assertEquals(List.of("AWS_REGION=eu-west-1", "AWS_ENDPOINT_URLS=keep", "APP=1"), environment);
    }
}
