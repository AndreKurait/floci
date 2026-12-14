package io.floci.aws.services.ec2.net;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A VPC route pass writes helpers at the security-group policy pass's configured width. */
class VpcRoutingWriteConcurrencyTest {

    private VpcRoutingManager manager(int width) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(width);
        return new VpcRoutingManager(config, mock(Ec2Service.class), mock(VpcNetworkManager.class),
                mock(DockerClient.class), mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                new ObjectMapper());
    }

    @Test
    void routePassesUseTheConfiguredPolicyWriteWidth() {
        assertEquals(16, manager(16).routeWriteConcurrency());
        assertEquals(4, manager(4).routeWriteConcurrency());
    }
}
