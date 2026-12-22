package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.appconfig.AppConfigAgentRegistry;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Puts the AWS AppConfig agent where a function with its layer expects it, {@code localhost:2772}. The relay is a
 * small container in the function's own network namespace that listens on the loopback there and forwards each request
 * to Floci's agent API ({@code AppConfigAgentController}) with the function's token on the path, so Floci answers for
 * the account and region the function runs in. It is removed with the function's container.
 *
 * <p>Only a function that attaches the AWS AppConfig agent layer gets one, and a relay that cannot start leaves the
 * function running without the agent, which then refuses its connections as a function without the layer would.
 */
@ApplicationScoped
public class AppConfigAgentRelay implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(AppConfigAgentRelay.class);
    /** The port the agent listens on unless {@code AWS_APPCONFIG_EXTENSION_HTTP_PORT} says otherwise. */
    static final int DEFAULT_PORT = 2772;
    private static final String COMPONENT = "appconfig-agent-relay";

    /** A started relay: its container, and the token Floci serves it under. */
    public record Relay(String containerId, String token) {
    }

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final AppConfigAgentRegistry registry;
    private final EmulatorConfig config;
    private final Map<String, Relay> relays = new ConcurrentHashMap<>();

    @Inject
    public AppConfigAgentRelay(DockerClient dockerClient, ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager, AppConfigAgentRegistry registry,
                               EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.registry = registry;
        this.config = config;
    }

    /**
     * Starts the relay in the network namespace of {@code namespaceOwner}, the function's container or the helper that
     * holds its namespace. {@code flociEndpoint} is Floci's base URL as that namespace reaches it.
     *
     * @return the relay, or {@code null} when it could not start: the function then runs without the agent
     */
    public Relay start(String functionContainerId, String namespaceOwner, String accountId, String region,
                       String flociEndpoint, String port) {
        String token = null;
        String relayId = null;
        try {
            URI endpoint = URI.create(flociEndpoint);
            int flociPort = endpoint.getPort() > 0 ? endpoint.getPort() : "https".equals(endpoint.getScheme()) ? 443 : 80;
            String image = config.network().securityGroupEnforcement().helperImage();
            LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, image, "floci/network-helper:local",
                    "/docker/network-helper.Dockerfile");
            token = registry.register(accountId, region);
            String script = forwardScript(token, endpoint.getHost(), flociPort, endpoint.getScheme());
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
            int listenPort = parsePort(port);
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(ContainerStorageHelper.resourceName(config, COMPONENT, null, functionContainerId))
                    .withNetworkMode("container:" + namespaceOwner)
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of("echo " + encoded + " | base64 -d > /tmp/relay.sh && exec socat "
                            + SocatTcpRelay.listen(listenPort, "127.0.0.1") + " EXEC:'sh /tmp/relay.sh'"))
                    .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .build();
            relayId = lifecycleManager.createAndStart(spec).containerId();
            Relay relay = new Relay(relayId, token);
            relays.put(relayId, relay);
            return relay;
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not start the AppConfig agent relay for container {0}; the function runs without it",
                    functionContainerId);
            registry.unregister(token);
            if (relayId != null) {
                lifecycleManager.removeIfExists(relayId);
            }
            return null;
        }
    }

    /** Removes {@code relay} and stops serving its function. Safe to call twice. */
    public void stop(Relay relay) {
        if (relay == null) {
            return;
        }
        registry.unregister(relay.token());
        relays.remove(relay.containerId());
        try {
            lifecycleManager.removeIfExists(relay.containerId());
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not remove the AppConfig agent relay {0}", relay.containerId());
        }
    }

    @Override
    public void stopManagedContainers() {
        for (Relay relay : List.copyOf(relays.values())) {
            stop(relay);
        }
    }

    private static int parsePort(String port) {
        try {
            int parsed = Integer.parseInt(port == null ? "" : port.trim());
            return parsed >= 1 && parsed <= 65535 ? parsed : DEFAULT_PORT;
        } catch (NumberFormatException notANumber) {
            return DEFAULT_PORT;
        }
    }

    /**
     * What each accepted connection runs: every request line of the function's {@code GET} is forwarded with the
     * token in front of its path, so a keep-alive connection is rewritten request by request, and the reply flows back
     * as it arrives.
     */
    static String forwardScript(String token, String host, int port, String scheme) {
        String target = "https".equals(scheme) ? "OPENSSL:" + host + ":" + port + ",verify=0" : "TCP:" + host + ":" + port;
        return "while IFS= read -r line; do\n"
                + "  case \"$line\" in\n"
                + "    \"GET \"*) printf '%s\\n' \"GET /_floci/appconfig-agent/" + token + "${line#GET }\" ;;\n"
                + "    *) printf '%s\\n' \"$line\" ;;\n"
                + "  esac\n"
                + "done | socat - " + target + "\n";
    }
}
