package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardowns;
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
     * holds its namespace. {@code flociEndpoint} is Floci's base URL as that namespace reaches it. The agent's reads
     * are authorized as the function {@code functionArn}'s execution role session {@code accessKeyId}.
     *
     * @return the relay, or {@code null} when it could not start: the function then runs without the agent
     */
    public Relay start(String functionContainerId, String namespaceOwner, String accountId, String region,
                       String functionArn, String accessKeyId, String flociEndpoint, String port) {
        String token = null;
        String relayId = null;
        try {
            URI endpoint = URI.create(flociEndpoint);
            int flociPort = endpoint.getPort() > 0 ? endpoint.getPort() : "https".equals(endpoint.getScheme()) ? 443 : 80;
            if ("https".equals(endpoint.getScheme()) && ContainerCaBundle.hostPath(config).isEmpty()) {
                // The relay verifies Floci's certificate against the CA bundle every workload is given; with none,
                // it would have nothing to verify against, so the function runs without the agent instead.
                throw new IllegalStateException("No Floci CA bundle to verify " + flociEndpoint + " with");
            }
            String image = config.network().securityGroupEnforcement().helperImage();
            LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, image, "floci/network-helper:local",
                    "/docker/network-helper.Dockerfile");
            token = registry.register(accountId, region, functionArn, accessKeyId);
            String script = forwardScript(token, endpoint.getHost(), flociPort, endpoint.getScheme(),
                    ContainerCaBundle.CONTAINER_PATH);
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
        ContainerTeardowns.stopContainers(List.copyOf(relays.values()), this::stop,
                "Could not stop every AppConfig agent relay");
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
     * What each accepted connection runs. The request line of each request, the first line after the connection opens
     * or after a request's blank line, is forwarded with the token in front of its path; every other line is forwarded
     * as it came. A keep-alive connection is rewritten request by request, and the reply flows back as it arrives. The
     * agent's API takes {@code GET} requests with no body. An {@code https} Floci is reached over TLS, its certificate
     * verified against {@code caFile}, the CA bundle every workload is given.
     *
     * <p>The rewritten request reaches the upstream {@code socat} through a FIFO, and the script ends as soon as that
     * {@code socat} does. A failed upstream leg (a refused connection or a certificate that does not verify) therefore
     * closes the function's connection at once rather than holding it open until the function closes it, and the
     * upstream {@code socat} logs why to the relay's own log.
     */
    static String forwardScript(String token, String host, int port, String scheme, String caFile) {
        String target = "https".equals(scheme) ? "OPENSSL:" + host + ":" + port + ",cafile=" + caFile + ",verify=1"
                : "TCP:" + host + ":" + port;
        return "cr=$(printf '\\r')\n"
                + "fifo=/tmp/relay-$$\n"
                + "mkfifo \"$fifo\"\n"
                + "exec 3<&0\n"
                + "(\n"
                + "  start=1\n"
                + "  while IFS= read -r line <&3; do\n"
                + "    if [ \"$start\" = 1 ] && [ -n \"$line\" ] && [ \"$line\" != \"$cr\" ]; then\n"
                + "      printf '%s\\n' \"${line%% *} /_floci/appconfig-agent/" + token + "${line#* }\"\n"
                + "      start=0\n"
                + "    else\n"
                + "      printf '%s\\n' \"$line\"\n"
                + "    fi\n"
                + "    if [ -z \"$line\" ] || [ \"$line\" = \"$cr\" ]; then start=1; fi\n"
                + "  done\n"
                + ") > \"$fifo\" &\n"
                + "rewriter=$!\n"
                + "socat -d -d - " + target + " < \"$fifo\"\n"
                + "kill \"$rewriter\" 2>/dev/null\n"
                + "rm -f \"$fifo\"\n";
    }
}
