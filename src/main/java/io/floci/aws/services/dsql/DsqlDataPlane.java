package io.floci.aws.services.dsql;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Runs each cluster's database and serves it on the DSQL endpoint. A cluster's database starts in
 * the background, and the cluster becomes ACTIVE once it answers, as on AWS. With
 * {@code floci.services.dsql.mock} on, a cluster has none and is ready at once, which is enough
 * for the control plane and CloudFormation.
 */
@ApplicationScoped
public class DsqlDataPlane {

    private static final Logger LOG = Logger.getLogger(DsqlDataPlane.class);
    /**
     * How long Floci's shutdown waits for the starts and deletions still running: longer than a
     * start waits for its database to answer.
     */
    static final Duration WORK_AT_SHUTDOWN = Duration.ofMinutes(3);

    private final boolean mock;
    private final boolean memoryStorage;
    private final DsqlDatabases databases;
    private final DsqlEndpoint endpoint;
    private final Map<String, DsqlCluster> running = new ConcurrentHashMap<>();
    private final Set<String> wanted = ConcurrentHashMap.newKeySet();
    // The clusters whose database this process started and has not removed yet, whether it serves them or not.
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    // The clusters of foundAtStart, whose databases outlive this run.
    private final Set<String> seeded = ConcurrentHashMap.newKeySet();
    // The starts and deletions still running, which a shutdown and a reset wait for.
    private final Set<Thread> working = ConcurrentHashMap.newKeySet();
    // Whether a cluster is still wanted and its route are changed together, so a deletion during a
    // start never leaves the route of a database already gone.
    private final Object routes = new Object();
    // Set under routes once Floci stops, after which no start registers a route.
    private boolean stopping;

    @Inject
    public DsqlDataPlane(EmulatorConfig config, DsqlDatabases databases, DsqlEndpoint endpoint) {
        this.mock = config.services().dsql().mock();
        this.memoryStorage = "memory".equals(config.storage().mode());
        this.databases = databases;
        this.endpoint = endpoint;
    }

    /**
     * Takes a cluster that was on record when Floci started. To a Floci in memory a seed file gave it, and a Floci
     * started on that state directory again has the cluster. So whatever ends the cluster in this run leaves its data
     * and its roles.
     */
    void foundAtStart(DsqlCluster cluster) {
        if (memoryStorage) {
            seeded.add(cluster.getArn());
        }
    }

    /** Starts the cluster's database, then reports whether it is ready to serve. */
    public void provision(DsqlCluster cluster, Consumer<Boolean> onReady) {
        if (mock) {
            onReady.accept(true);
            return;
        }
        wanted.add(cluster.getArn());
        inBackground("dsql-start-" + cluster.getIdentifier(), () -> start(cluster, onReady));
    }

    /** Runs {@code work} on a thread of its own, which a shutdown and a reset wait for. */
    private void inBackground(String name, Runnable work) {
        Thread thread = Thread.ofVirtual().name(name).unstarted(() -> {
            try {
                work.run();
            } finally {
                working.remove(Thread.currentThread());
            }
        });
        working.add(thread);
        thread.start();
    }

    private void start(DsqlCluster cluster, Consumer<Boolean> onReady) {
        String arn = cluster.getArn();
        DsqlDatabases.Backend backend;
        try {
            backend = databases.start(cluster);
            held.add(arn);
        } catch (Exception e) {
            LOG.warnv(e, "The database of DSQL cluster {0} did not start", cluster.getIdentifier());
            onReady.accept(false);
            return;
        }
        boolean shutDown;
        boolean deleted;
        boolean ready = false;
        synchronized (routes) {
            shutDown = stopping;
            deleted = !wanted.contains(arn);
            if (!deleted && !shutDown) {
                try {
                    endpoint.register(cluster, backend);
                    running.put(arn, cluster);
                    ready = true;
                } catch (IOException e) {
                    LOG.warnv(e, "The DSQL endpoint cannot serve cluster {0}", cluster.getIdentifier());
                }
            }
        }
        if (shutDown) {
            // Floci stopped while it started: it goes as the running clusters went, and its status is
            // left as it was, so the next start of Floci starts it again.
            stopAtShutdown(cluster);
            return;
        }
        if (!ready) {
            // Deleted while it started, or unreachable: no database is left running for it.
            if (deleted) {
                drop(cluster);
            } else {
                stop(cluster, false);
            }
        }
        onReady.accept(ready);
    }

    /**
     * Stops the cluster's database and drops its data, then runs {@code onGone}. The roles the
     * deletion drops are set on the cluster and handed to {@code persistPendingRoles} to be saved
     * before anything is dropped, so a deletion finished later drops the same ones. When they cannot
     * be found or removed, the cluster stays as it is, and the next start of Floci finishes its
     * deletion; unless the cluster {@code failed} and its backend lets that deletion finish anyway,
     * as AWS deletes a FAILED cluster, with a warning naming what may remain on the server.
     */
    public void deprovision(DsqlCluster cluster, boolean failed, Consumer<List<String>> persistPendingRoles,
                            Runnable onGone) {
        if (mock) {
            onGone.run();
            return;
        }
        endService(cluster);
        inBackground("dsql-stop-" + cluster.getIdentifier(), () -> {
            if (remove(cluster, failed, persistPendingRoles)) {
                onGone.run();
            }
        });
    }

    /**
     * As {@link #deprovision}, on the calling thread: returns once the cluster's database, its data and its roles are
     * gone, or {@code false} when they could not be removed.
     */
    boolean deprovisionNow(DsqlCluster cluster, boolean failed, Consumer<List<String>> persistPendingRoles) {
        if (mock) {
            return true;
        }
        endService(cluster);
        return remove(cluster, failed, persistPendingRoles);
    }

    /**
     * As {@link #deprovisionNow}, for a reset, which goes on without a database this process does not hold while its
     * backend has nothing that could say whether it is there.
     */
    boolean deprovisionForReset(DsqlCluster cluster, boolean failed, Consumer<List<String>> persistPendingRoles) {
        if (mock) {
            return true;
        }
        endService(cluster);
        return databases.givesUpForReset(cluster, held.contains(cluster.getArn()))
                || remove(cluster, failed, persistPendingRoles);
    }

    private void endService(DsqlCluster cluster) {
        synchronized (routes) {
            wanted.remove(cluster.getArn());
            running.remove(cluster.getArn());
            endpoint.unregister(cluster);
        }
    }

    private boolean remove(DsqlCluster cluster, boolean failed, Consumer<List<String>> persistPendingRoles) {
        List<String> roles;
        try {
            roles = rolesToDrop(cluster);
        } catch (SQLException | RuntimeException e) {
            LOG.warnv(e, "The roles of DSQL cluster {0} could not be listed", cluster.getIdentifier());
            return failed && finishesAnyway(cluster);
        }
        if (!roles.isEmpty()) {
            cluster.setPendingBackendRoles(roles);
            persistPendingRoles.accept(roles);
        }
        return stop(cluster, true) || (failed && finishesAnyway(cluster));
    }

    /** Whether a FAILED cluster's deletion finishes although its server was not cleaned up. */
    private boolean finishesAnyway(DsqlCluster cluster) {
        return databases.leftoversOfFailed(cluster).map(leftovers -> {
            LOG.warnv("DSQL cluster {0} failed and its server could not be cleaned up; it is deleted anyway,"
                    + " and its {1} may remain on the server", cluster.getIdentifier(), leftovers);
            return true;
        }).orElse(false);
    }

    /**
     * Drops the cluster's database and roles, best effort, for a cluster that goes without a deletion
     * of its own: one deleted while it started, or one of in-memory storage when Floci stops. With
     * its roles unlisted, the backend drops the ones it always knows.
     */
    private void drop(DsqlCluster cluster) {
        try {
            List<String> roles = rolesToDrop(cluster);
            if (!roles.isEmpty()) {
                cluster.setPendingBackendRoles(roles);
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warnv(e, "The roles of DSQL cluster {0} could not be listed", cluster.getIdentifier());
        }
        stop(cluster, true);
    }

    private List<String> rolesToDrop(DsqlCluster cluster) throws SQLException {
        return seeded.contains(cluster.getArn()) ? List.of() : databases.rolesToDrop(cluster);
    }

    private boolean stop(DsqlCluster cluster, boolean dropData) {
        boolean kept = dropData && seeded.contains(cluster.getArn());
        try {
            databases.stop(cluster, dropData && !kept);
            if (kept) {
                LOG.infov("Kept the database of DSQL cluster {0}: a Floci started on the state directory that this one"
                        + " read its records from uses it again", cluster.getIdentifier());
            }
            held.remove(cluster.getArn());
            return true;
        } catch (RuntimeException e) {
            LOG.warnv(e, "The database of DSQL cluster {0} could not be removed", cluster.getIdentifier());
            return false;
        }
    }

    /**
     * Stops every database when Floci stops. Their data stays for the next start, unless storage is
     * in memory, where the clusters themselves do not survive. A cluster still starting is never
     * served once the endpoint has stopped; its start is waited for, and its database then goes as
     * the others do.
     */
    void onStop(@Observes ShutdownEvent ignored) {
        if (mock) {
            return;
        }
        synchronized (routes) {
            stopping = true;
        }
        endpoint.stop();
        for (DsqlCluster cluster : running.values()) {
            stopAtShutdown(cluster);
        }
        running.clear();
        for (Thread thread : awaitWork(WORK_AT_SHUTDOWN)) {
            LOG.warnv("{0} did not finish before Floci stopped; the database of its DSQL cluster may remain",
                    thread.getName());
        }
    }

    private void stopAtShutdown(DsqlCluster cluster) {
        if (memoryStorage) {
            drop(cluster);
        } else {
            stop(cluster, false);
        }
    }

    /** Waits for the starts and deletions under way, and returns the threads of those that did not end in time. */
    List<Thread> awaitWork(Duration limit) {
        Instant deadline = Instant.now().plus(limit);
        List<Thread> unfinished = new ArrayList<>();
        for (Thread thread : List.copyOf(working)) {
            Duration left = Duration.between(Instant.now(), deadline);
            try {
                if (left.isNegative() || !thread.join(left)) {
                    unfinished.add(thread);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                unfinished.add(thread);
            }
        }
        return unfinished;
    }
}
