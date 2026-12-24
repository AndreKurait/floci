package io.floci.aws.services.memorydb.proxy;

import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Registry of all active MemoryDB auth proxies. One proxy instance per cluster.
 */
@ApplicationScoped
public class MemoryDbProxyManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(MemoryDbProxyManager.class);

    private static final HostListenerAddresses.Listener LISTENER = HostListenerAddresses.Listener.of("MemoryDB proxy");

    private final ConcurrentHashMap<String, MemoryDbAuthProxy> proxies = new ConcurrentHashMap<>();
    private final HostListenerAddresses listenerAddresses;

    /** A manager outside CDI, as in tests, whose proxies listen on loopback. */
    public MemoryDbProxyManager() {
        this(HostListenerAddresses.fixed(HostListenerAddresses.LOOPBACK));
    }

    @Inject
    public MemoryDbProxyManager(HostListenerAddresses listenerAddresses) {
        this.listenerAddresses = listenerAddresses;
    }

    public void startProxy(String clusterName, boolean authRequired, int proxyPort,
                           String backendHost, int backendPort,
                           MemoryDbAuthProxy.AuthValidator authValidator) {
        MemoryDbAuthProxy proxy = new MemoryDbAuthProxy(
                clusterName, authRequired, backendHost, backendPort, authValidator);
        try {
            proxy.start(proxyPort, listenerAddresses.resolveInet(Optional.empty(), LISTENER),
                    listenerAddresses.forVpc(authValidator::vpc));
            proxies.put(clusterName, proxy);
        } catch (IOException | RuntimeException e) {
            throw new RuntimeException("Failed to start proxy for cluster " + clusterName
                    + " on port " + proxyPort, e);
        }
    }

    /** As {@link MemoryDbAuthProxy#aclChanged}, for a cluster that has a proxy. */
    public void aclChanged(String clusterName, boolean authRequired, Predicate<String> ended) {
        MemoryDbAuthProxy proxy = proxies.get(clusterName);
        if (proxy != null) {
            proxy.aclChanged(authRequired, ended);
        }
    }

    /** As {@link MemoryDbAuthProxy#refreshUser}, for a cluster that has a proxy. */
    public void refreshUser(String clusterName, String username) {
        MemoryDbAuthProxy proxy = proxies.get(clusterName);
        if (proxy != null) {
            proxy.refreshUser(username);
        }
    }

    public void stopProxy(String clusterName) {
        MemoryDbAuthProxy proxy = proxies.remove(clusterName);
        if (proxy != null) {
            proxy.stop();
            LOG.infov("Stopped proxy for cluster {0}", clusterName);
        }
    }

    @Override
    public String shutdownHookName() {
        return "MemoryDB proxy";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_PROXIES + 30;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAll() {
        proxies.values().forEach(MemoryDbAuthProxy::stop);
        proxies.clear();
        LOG.info("Stopped all MemoryDB proxies");
    }
}
