package io.floci.aws.services.memorydb.proxy;

import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.elasticache.proxy.AbstractRedisAuthProxy;
import io.floci.aws.services.elasticache.proxy.ElastiCacheBackendAcl;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.Socket;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * TCP auth proxy for a single MemoryDB cluster.
 * Delegates credential validation to an {@link AuthValidator}, which resolves the supplied
 * user against the cluster's ACL (password or IAM). See {@link AbstractRedisAuthProxy} for
 * the shared AUTH-handling and relay logic, reused here because MemoryDB speaks the same
 * Redis wire protocol as ElastiCache.
 *
 * <p>Whether authentication is required at all is decided from the cluster's ACL when the
 * proxy starts and when the ACL changes ({@link #aclChanged}): a cluster bound to
 * {@code open-access} (or an ACL whose users all require no password) has
 * {@code requireAuth = false}, in which case a client need not sign in, and an
 * {@code open-access} cluster is a straight relay.
 *
 * <p>A cluster bound to an ACL of its own runs each connection as a private backend ACL user
 * that carries the signed-in user's access string, as an ElastiCache cache with user groups does,
 * so the backend answers a command the user may not run with {@code NOPERM}.
 */
public class MemoryDbAuthProxy extends AbstractRedisAuthProxy {

    private static final Logger LOG = Logger.getLogger(MemoryDbAuthProxy.class);
    /** The access string of an open-access cluster's sessions, before the restricted commands come off it. */
    private static final String ALL_PERMISSIONS = "on ~* &* +@all";

    private volatile boolean requireAuth;
    private final AuthValidator authValidator;
    private final ElastiCacheBackendAcl backendAcl = new ElastiCacheBackendAcl();

    public MemoryDbAuthProxy(String clusterName, boolean authRequired,
                             String backendHost, int backendPort,
                             AuthValidator authValidator) {
        super(LOG, "MemoryDB", "memorydb", clusterName, backendHost, backendPort);
        this.requireAuth = authRequired;
        this.authValidator = authValidator;
    }

    /**
     * Follows the cluster's ACL once a change to it, or to which one it is, is stored: a new connection is checked
     * against it, and the open ones of the users {@code ended} names are closed.
     */
    public void aclChanged(boolean authRequired, Predicate<String> ended) {
        requireAuth = authRequired;
        closeConnections(ended);
    }

    /**
     * Has the open sessions of {@code username} run with its access string of now. They are closed when the backend
     * does not take it, so none goes on with rights the user has lost.
     */
    public void refreshUser(String username) {
        try {
            backendAcl.reapply(backendHost(), backendPort(), username, accessString(username));
        } catch (IOException e) {
            LOG.warnv(e, "Could not apply the new access string of user {0} to its open sessions: closing them",
                    username);
            closeConnections(username::equals);
        }
    }

    @Override
    protected boolean authRequired() {
        return requireAuth;
    }

    @Override
    protected boolean authenticate(String username, String password, String sourceIp) {
        return authValidator.authenticate(username, password, sourceIp);
    }

    /**
     * Every session runs as a private backend user, which carries AWS's restricted commands: an open-access cluster's
     * too, with every permission but those, whose sessions would otherwise run as the backend's unrestricted default
     * user and could, for one, have it replicate from or migrate keys into another cluster's backend.
     */
    @Override
    protected void initializeBackend(Socket backend, String username) throws IOException {
        String name = userOrDefault(username);
        backendAcl.authenticate(backend, name, accessString(name));
    }

    private Supplier<String> accessString(String name) {
        return () -> authValidator.enforcesAccessStrings() ? authValidator.accessString(name) : ALL_PERMISSIONS;
    }

    @Override
    protected boolean checksCredentials() {
        return requireAuth || authValidator.enforcesAccessStrings();
    }

    @Override
    protected boolean signsInWithIam(String username) {
        return authValidator.signsInWithIam(username);
    }

    @Override
    protected List<String> backendCredentials(String username) throws IOException {
        String name = userOrDefault(username);
        return backendAcl.credentials(backendHost(), backendPort(), name, accessString(name));
    }

    @Override
    protected void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // Normal when the peer has already closed the connection
        }
    }

    /**
     * Callback interface for credential validation, provided by MemoryDbService.
     * Resolves the supplied {@code username}/{@code secret} against the cluster's ACL,
     * handling both password and IAM users. A {@code null} username corresponds to the
     * single-argument {@code AUTH <password>} form (the {@code default} user).
     */
    @FunctionalInterface
    public interface AuthValidator {
        boolean authenticate(String username, String secret);

        /** As above, for a client connected from {@code sourceIp}, or null where its connection names none. */
        default boolean authenticate(String username, String secret, String sourceIp) {
            return authenticate(username, secret);
        }

        /** Where the cluster is in its VPC, read per connection; null when any VPC reaches it. */
        default VpcResource vpc() {
            return VpcResource.UNKNOWN;
        }

        /** Whether sessions run with their user's access string, false for the open-access ACL. */
        default boolean enforcesAccessStrings() {
            return false;
        }

        /** The access string of {@code username} in the cluster's ACL, or null when the ACL does not hold it. */
        default String accessString(String username) {
            return null;
        }

        /** Whether {@code username}, null for the {@code default} user, is an IAM user of the cluster's ACL. */
        default boolean signsInWithIam(String username) {
            return false;
        }
    }
}
