package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false));
    }

    // Catches: a workload left without Floci's endpoint although the AWS names resolve to AWS itself.
    @Test
    void routingOfThePublicAwsApiAloneDoesNotAnswerTheAwsNames() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);

        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", () -> null, () -> null));
    }

    @Test
    void withoutSpoofingTheEndpointStaysInPlace() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
    }

    @Test
    void theVariablesAreRemovedOnlyWithFlocisResolverAndNoHostCredentials() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", () -> null,
                () -> null));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test",
                () -> WorkloadEndpointEnvironment.noResolverOn(Optional.of("floci-net")), () -> null));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", () -> null,
                () -> WorkloadEndpointEnvironment.HOST_CREDENTIALS));
        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test", () -> null,
                () -> WorkloadEndpointEnvironment.MOUNTED_AWS_CONFIG));
    }

    @Test
    void withoutAwsNamesToAnswerNeitherTheResolverNorTheCredentialsAreAsked() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertFalse(WorkloadEndpointEnvironment.removesEndpointVariables(config, "Test",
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
                WorkloadEndpointEnvironment.removesEndpointVariables(config, "OnceTest",
                        () -> WorkloadEndpointEnvironment.noResolverOn(Optional.empty()), () -> null);
                WorkloadEndpointEnvironment.removesEndpointVariables(config, "OnceTest", () -> null,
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

    // Catches: a call that times out with nothing in the log that says why, or a warning on every launch.
    @Test
    void anEndpointThatVpcRoutingCutsOffIsWarnedOfOncePerLauncher() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(true);

        List<LogRecord> logged = LogCapture.captureFromThisThread(WorkloadEndpointEnvironment.class, () -> {
            for (int launch = 0; launch < 3; launch++) {
                WorkloadEndpointEnvironment.warnIfUnreachable(config, "UnreachableTest");
            }
        });

        assertEquals(3, logged.size());
        List<String> warnings = LogCapture.warnings(logged);
        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.startsWith("UnreachableTest workloads in a VPC cannot reach the AWS_ENDPOINT_URL"), warning);
        assertTrue(warning.contains("Floci's own address"), warning);
        assertTrue(warning.contains("FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true"), warning);
        assertTrue(warning.contains("FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true"), warning);
    }

    @ParameterizedTest
    @CsvSource({
            "true, false, false, true",
            "true, true, false, true",
            "true, false, true, true",
            "true, true, true, false",
            "false, false, false, false",
            "false, true, false, false"
    })
    void theEndpointIsWarnedOfUnlessBothSettingsOrNoRoutingAreOn(boolean routed, boolean publicApi, boolean spoofed,
                                                                 boolean warned) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(routed);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(publicApi);
        when(config.dns().spoofAwsEndpoints()).thenReturn(spoofed);

        assertEquals(warned ? 1 : 0, LogCapture.captureFromThisThread(WorkloadEndpointEnvironment.class,
                () -> WorkloadEndpointEnvironment.warnIfUnreachable(config, "SettingsTest")).size());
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
