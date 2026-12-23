package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.appconfig.AppConfigAgent;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AppConfigAgentRelayTest {

    /** The relay leads from the agent's port on the function's loopback to its Runtime API server, which answers for it. */
    @ParameterizedTest
    @CsvSource({", 2772", "3000, 3000", "not-a-port, 2772"})
    void theAgentsPortLeadsToTheFunctionsRuntimeApi(String configuredPort, int port) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("relay-1", Map.of(), Map.of()));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("helper:1");
        AppConfigAgent agent = mock(AppConfigAgent.class);
        AppConfigAgentRelay relays = new AppConfigAgentRelay(mock(DockerClient.class),
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)), lifecycle,
                agent, config);
        RuntimeApiServer runtimeApi = mock(RuntimeApiServer.class);
        when(runtimeApi.getPort()).thenReturn(9000);
        AppConfigAgent.Scope function = new AppConfigAgent.Scope("111122223333", "us-east-1",
                "arn:aws:lambda:us-east-1:111122223333:function:f", "ASIAEXAMPLE");

        assertEquals("relay-1", relays.start(function, "fn-1", "namespace-1", runtimeApi, "floci", configuredPort));

        verify(runtimeApi).serveAppConfigAgent(agent, function);
        ArgumentCaptor<ContainerSpec> started = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).createAndStart(started.capture());
        assertEquals("container:namespace-1", started.getValue().networkMode());
        assertEquals(List.of("socat"), started.getValue().entrypoint());
        assertTrue(started.getValue().cmd().getFirst().startsWith("TCP-LISTEN:" + port + ",bind=127.0.0.1,fork"),
                started.getValue().cmd().toString());
        assertEquals("TCP:floci:9000,nodelay", started.getValue().cmd().getLast());

        relays.stop("relay-1");
        verify(lifecycle).removeIfExistsStrict("relay-1");
    }

    // Catches: a relay of a closed account that stays and is forgotten, and another account's going with it.
    @Test
    void aPurgeRemovesTheAccountsRelaysAndTriesOneThatStayedAgain() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("relay-1", Map.of(), Map.of()),
                        new ContainerLifecycleManager.ContainerInfo("relay-2", Map.of(), Map.of()));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("helper:1");
        AppConfigAgentRelay relays = new AppConfigAgentRelay(mock(DockerClient.class),
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)), lifecycle,
                mock(AppConfigAgent.class), config);
        for (String account : List.of("111122223333", "444455556666")) {
            relays.start(new AppConfigAgent.Scope(account, "us-east-1",
                    "arn:aws:lambda:us-east-1:" + account + ":function:f", null), "fn-" + account, "namespace",
                    mock(RuntimeApiServer.class), "floci", null);
        }
        doThrow(new IllegalStateException("Docker is busy")).doNothing()
                .when(lifecycle).removeIfExistsStrict("relay-1");

        relays.stop("relay-1");
        relays.purgeAccount("111122223333");
        relays.purgeAccount("111122223333");

        verify(lifecycle, times(2)).removeIfExistsStrict("relay-1");
        verify(lifecycle, never()).removeIfExistsStrict("relay-2");
    }
}
