package io.floci.aws.services.neptune.proxy;

import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * One client connection's IAM database authentication, for a cluster that has it on: the connection's first request
 * or sign-in must be signed by a caller of the cluster's account ({@link #admit}), who is then authorized for each
 * query ({@link #authorizeQuery}), or, on an engine before 1.2.0.0, for the connection. For a cluster without it every
 * check passes. Without a {@link NeptuneDataAccess} to check with, a cluster that has it on admits nothing.
 */
final class NeptuneConnectionGate {

    private static final Logger LOG = Logger.getLogger(NeptuneConnectionGate.class);

    private final String clusterId;
    private final NeptuneAccess access;
    private final NeptuneDataAccess dataAccess;
    private final String sourceIp;
    private volatile String authorization;

    NeptuneConnectionGate(String clusterId, NeptuneAccess access, NeptuneDataAccess dataAccess, String sourceIp) {
        this.clusterId = clusterId;
        this.access = access;
        this.dataAccess = dataAccess;
        this.sourceIp = sourceIp;
    }

    /** Whether the cluster's engine authorizes each query, from 1.2.0.0, rather than each connection. */
    boolean authorizesQueries() {
        return access.authorizesQueries();
    }

    /** Whether the cluster lets every client in, without a signature. */
    boolean open() {
        return !access.iamAuthentication();
    }

    /**
     * Why the connection's signed request, or sign-in, is not let in, or empty where it is: its signature, as
     * {@link NeptuneDataAccess#verify} checks it, and, on an engine that authorizes connections, the caller's
     * {@code neptune-db:connect}. The caller it names is the one later queries are authorized for.
     */
    Optional<String> admit(String method, String path, String rawQuery, List<String> headerLines, String payloadHash) {
        if (open()) {
            return Optional.empty();
        }
        if (dataAccess == null) {
            return Optional.of("IAM database authentication cannot be checked here");
        }
        NeptuneDataAccess.Verified verified = dataAccess.verify(new NeptuneDataAccess.SignedRequest(method, path,
                rawQuery, NeptuneDataAccess.headers(headerLines), payloadHash), access);
        if (verified instanceof NeptuneDataAccess.Refused refused) {
            LOG.infov("Neptune cluster {0} refused a connection: {1}", clusterId, refused.reason());
            return Optional.of(refused.reason());
        }
        String caller = ((NeptuneDataAccess.Caller) verified).authorization();
        Optional<String> refusal = authorized(caller, NeptuneDataAccess.connectionActions(access), null);
        if (refusal.isEmpty()) {
            authorization = caller;
        }
        return refusal;
    }

    /**
     * Why the admitted caller may not run a query that may perform {@code actions}, in {@code language}
     * ({@code Gremlin} or {@code OpenCypher}, as {@code neptune-db:QueryLanguage} names them), or empty where it may.
     * Only an engine that authorizes queries checks anything here.
     */
    Optional<String> authorizeQuery(Set<String> actions, String language) {
        if (open()) {
            return Optional.empty();
        }
        String caller = authorization;
        if (caller == null) {
            return Optional.of("Missing Authentication Token");
        }
        return authorized(caller, NeptuneDataAccess.queryActions(actions, access), language);
    }

    private Optional<String> authorized(String caller, Set<String> actions, String language) {
        if (actions.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> refusal = dataAccess.refusal(caller, actions, language, sourceIp, access);
        refusal.ifPresent(reason -> LOG.infov("Neptune cluster {0} refused a request: {1}", clusterId, reason));
        return refusal;
    }
}
