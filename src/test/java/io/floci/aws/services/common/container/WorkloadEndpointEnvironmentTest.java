package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkloadEndpointEnvironmentTest {

    @Test
    void spoofingMakesEveryWorkloadReachAwsByName() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, false));
        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
    }

    @Test
    void routingOfThePublicAwsApiReachesOnlyWorkloadsInAVpc() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);

        assertTrue(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false));
    }

    @Test
    void neitherSettingLeavesTheEndpointInPlace() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, true));
        assertFalse(WorkloadEndpointEnvironment.reachesAwsByName(config, false));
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
