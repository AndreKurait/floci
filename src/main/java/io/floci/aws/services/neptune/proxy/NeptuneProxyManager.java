package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.neptune.model.NeptuneDbType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Registry of all active Neptune Gremlin proxies. One proxy per DB cluster.
 */
@ApplicationScoped
public class NeptuneProxyManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(NeptuneProxyManager.class);

    private static final HostListenerAddresses.Listener LISTENER =
            HostListenerAddresses.Listener.of("Neptune Gremlin proxy");

    private final ConcurrentHashMap<String, NeptuneGremlinProxy> proxies = new ConcurrentHashMap<>();
    private final HostListenerAddresses listenerAddresses;
    private final NeptuneDataAccess dataAccess;

    /**
     * A manager outside CDI, as in tests, whose proxies listen on loopback, and check no IAM database
     * authentication: a cluster that has it on admits no one through them.
     */
    public NeptuneProxyManager() {
        this(HostListenerAddresses.fixed(HostListenerAddresses.LOOPBACK), null);
    }

    @Inject
    public NeptuneProxyManager(HostListenerAddresses listenerAddresses, NeptuneDataAccess dataAccess) {
        this.listenerAddresses = listenerAddresses;
        this.dataAccess = dataAccess;
    }

    /**
     * Starts the cluster's proxy: for a Neo4j cluster one that relays Bolt as it comes, for any other one that passes
     * on only the Gremlin requests {@link GremlinRequestGuard} admits. Each connection is let in as {@code access}
     * says as it opens, which is {@code null} once the cluster is gone; with IAM database authentication on, only
     * when it is signed and allowed. The proxy admits the workloads {@code vpc} says the cluster's VPC does.
     */
    public void startProxy(String clusterId, int proxyPort, String backendHost, int backendPort,
                           NeptuneDbType dbType, Supplier<NeptuneAccess> access, Supplier<VpcResource> vpc) {
        NeptuneGremlinProxy proxy = new NeptuneGremlinProxy(clusterId, backendHost, backendPort,
                dbType != NeptuneDbType.NEO4J, access, dataAccess);
        try {
            proxy.start(proxyPort, listenerAddresses.resolveInet(Optional.empty(), LISTENER),
                    listenerAddresses.forVpc(vpc));
            proxies.put(clusterId, proxy);
        } catch (IOException | RuntimeException e) {
            throw new RuntimeException("Failed to start Gremlin proxy for cluster " + clusterId
                    + " on port " + proxyPort, e);
        }
    }

    public void stopProxy(String clusterId) {
        NeptuneGremlinProxy proxy = proxies.remove(clusterId);
        if (proxy != null) {
            proxy.stop();
            LOG.infov("Stopped Gremlin proxy for cluster {0}", clusterId);
        }
    }

    @Override
    public String shutdownHookName() {
        return "Neptune proxy";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_PROXIES + 40;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAll() {
        proxies.values().forEach(NeptuneGremlinProxy::stop);
        proxies.clear();
        LOG.info("Stopped all Neptune Gremlin proxies");
    }
}
