package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.appconfig.AppConfigAgent;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Puts the AWS AppConfig agent where a function with its layer expects it, {@code localhost:2772}. The relay is a
 * small container in the function's own network namespace that listens on the loopback there and relays each
 * connection to the function's Runtime API server, which answers for the agent. Every function has that way to Floci,
 * also in a VPC that lets nothing else through. The relay is removed with the function's container.
 *
 * <p>Only a function that attaches the AWS AppConfig agent layer gets one, and a relay that cannot start leaves the
 * function running without the agent, which then refuses its connections as a function without the layer would.
 */
@ApplicationScoped
public class AppConfigAgentRelay implements ContainerTeardown, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(AppConfigAgentRelay.class);
    /** The port the agent listens on unless {@code AWS_APPCONFIG_EXTENSION_HTTP_PORT} says otherwise. */
    static final int DEFAULT_PORT = 2772;
    private static final String COMPONENT = "appconfig-agent-relay";

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final AppConfigAgent agent;
    private final EmulatorConfig config;
    /** The relays that are not removed yet, with the account each one's function runs in. */
    private final Map<String, String> relays = new ConcurrentHashMap<>();

    @Inject
    public AppConfigAgentRelay(DockerClient dockerClient, ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager, AppConfigAgent agent, EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.agent = agent;
        this.config = config;
    }

    /**
     * Has {@code runtimeApi} answer for {@code function}'s agent, and starts the relay to it in the network namespace
     * of {@code namespaceOwner}, the function's container or the helper that holds its namespace, which reaches
     * {@code runtimeApi} at {@code runtimeHost}.
     *
     * @return the relay's container, or {@code null} when it could not start: the function then runs without the agent
     */
    public String start(AppConfigAgent.Scope function, String functionContainerId, String namespaceOwner,
                        RuntimeApiServer runtimeApi, String runtimeHost, String port) {
        try {
            runtimeApi.serveAppConfigAgent(agent, function);
            String image = config.network().securityGroupEnforcement().helperImage();
            LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, image, "floci/network-helper:local",
                    "/docker/network-helper.Dockerfile");
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(ContainerStorageHelper.resourceName(config, COMPONENT, null, functionContainerId))
                    .withNetworkMode("container:" + namespaceOwner)
                    .withEntrypoint(List.of("socat"))
                    .withCmd(List.of(SocatTcpRelay.listen(parsePort(port), "127.0.0.1"),
                            SocatTcpRelay.connect(runtimeHost, runtimeApi.getPort())))
                    .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .build();
            String relay = lifecycleManager.createAndStart(spec).containerId();
            relays.put(relay, function.accountId());
            return relay;
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not start the AppConfig agent relay for container {0}; the function runs without it",
                    functionContainerId);
            return null;
        }
    }

    /** Removes {@code relay}, or nothing when it is null. One that stays is tried again later. Safe to call twice. */
    public void stop(String relay) {
        if (relay == null) {
            return;
        }
        try {
            remove(relay);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not remove the AppConfig agent relay {0}", relay);
        }
    }

    @Override
    public void stopManagedContainers() {
        ContainerTeardowns.stopContainers(List.copyOf(relays.keySet()), this::stop,
                "Could not stop every AppConfig agent relay");
    }

    /** Removes the relays of the account's functions, and fails while one stays. */
    @Override
    public void purgeAccount(String accountId) {
        AccountPurgeable.purgeEach(relays.entrySet().stream().filter(relay -> accountId.equals(relay.getValue()))
                .map(Map.Entry::getKey).toList(), this::remove);
    }

    private void remove(String relay) {
        lifecycleManager.removeIfExistsStrict(relay);
        relays.remove(relay);
    }

    private static int parsePort(String port) {
        try {
            int parsed = Integer.parseInt(port == null ? "" : port.trim());
            return parsed >= 1 && parsed <= 65535 ? parsed : DEFAULT_PORT;
        } catch (NumberFormatException notANumber) {
            return DEFAULT_PORT;
        }
    }
}
