package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4HttpRequestAuthenticator;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.vertx.core.MultiMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Neptune's IAM database authentication, for a cluster that has it on: a client signs each WebSocket upgrade, HTTP
 * request and Bolt sign-in with SigV4 for {@code neptune-db} in the cluster's Region, and the caller it was signed by
 * must be allowed the data-access actions its queries may perform on the cluster.
 *
 * <p>The signature is checked by the authenticator Floci's other SigV4 endpoints share
 * ({@link SigV4HttpRequestAuthenticator}): the scope's service and Region, a fresh signing time, a signed {@code host},
 * a key Floci issued and its session token. Its {@code Host} must name the cluster, one of the names its endpoints
 * report on its proxy port, so a signature for one cluster opens no other, and its key must be of the cluster's account:
 * Neptune data access has no resource policy, so another account reaches it only by a role of this one. The local
 * {@code test} key, every account's root to Floci and stored in none, is taken as the cluster's. The caller is
 * then authorized as {@link IamEnforcementFilter#signedCallerRefusal} authorizes a signed caller elsewhere, as the
 * cluster's account, on {@code arn:<partition>:neptune-db:<region>:<account>:<cluster resource ID>/*}: the local
 * {@code test} key and an account's root key as for an RDS IAM token, and nothing evaluated with IAM enforcement off,
 * where a signature by a key Floci knows is all that is needed. No refusal repeats the credentials it was given.
 */
@ApplicationScoped
public class NeptuneDataAccess {

    static final String SERVICE = "neptune-db";
    static final String CONNECT = "neptune-db:connect";
    static final String READ = "neptune-db:ReadDataViaQuery";
    static final String WRITE = "neptune-db:WriteDataViaQuery";
    static final String DELETE = "neptune-db:DeleteDataViaQuery";
    /** The actions a query is authorized by from engine 1.2.0.0, which {@code neptune-db:QueryLanguage} is set for. */
    static final Set<String> QUERY_ACTIONS = Set.of(READ, WRITE, DELETE);
    static final String QUERY_LANGUAGE = "neptune-db:QueryLanguage";
    static final String EMPTY_PAYLOAD_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static final Logger LOG = Logger.getLogger(NeptuneDataAccess.class);

    private final IamService iamService;
    private final IamEnforcementFilter iamEnforcement;
    private final SigV4HttpRequestAuthenticator authenticator;

    @Inject
    public NeptuneDataAccess(IamService iamService, IamEnforcementFilter iamEnforcement) {
        this.iamService = iamService;
        this.iamEnforcement = iamEnforcement;
        this.authenticator = new SigV4HttpRequestAuthenticator(iamService);
    }

    /** A request as signed: its method, path and raw query as sent, its headers, and its payload's SHA-256 in hex. */
    record SignedRequest(String method, String path, String rawQuery, MultiMap headers, String payloadHash) {
    }

    /** What checking a signature made of a request. */
    sealed interface Verified permits Caller, Refused {
    }

    /** Signed by a caller of the cluster's account, named by its {@code Authorization} header from here on. */
    record Caller(String authorization) implements Verified {
    }

    /** Not let in, for {@code reason}, which names no credential. */
    record Refused(String reason) implements Verified {
    }

    /** Whether {@code request} is signed for {@code access}'s cluster by a key of its account. */
    Verified verify(SignedRequest request, NeptuneAccess access) {
        String authorization = request.headers().get("Authorization");
        if (authorization == null || authorization.isBlank()) {
            return new Refused("Missing Authentication Token");
        }
        List<String> hosts = request.headers().getAll("Host");
        if (hosts.size() != 1 || !namesCluster(hosts.get(0), access)) {
            return new Refused("The request's Host is not this cluster's endpoint and port");
        }
        String accessKeyId;
        try {
            accessKeyId = authenticator.authenticate(new SigV4HttpRequestAuthenticator.Request(request.method(),
                    request.path(), request.rawQuery(), request.headers(), parameters(request.rawQuery()),
                    request.payloadHash()), SERVICE, access.region());
        } catch (RuntimeException e) {
            LOG.debugv("A Neptune signature could not be checked: {0}", e.getClass().getSimpleName());
            return new Refused("The request signature could not be checked");
        }
        if (accessKeyId == null) {
            return new Refused("The request signature we calculated does not match the signature you provided, or"
                    + " it is not for neptune-db in this cluster's Region, or no longer current");
        }
        if (!SigV4RequestValidator.LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            Optional<String> account = iamService.resolveAccountId(accessKeyId);
            if (account.isEmpty() || !account.get().equals(access.accountId())) {
                return new Refused("The request is signed by a key of another account");
            }
        }
        return new Caller(authorization);
    }

    /**
     * Why the caller named by {@code authorization} may not perform each of {@code actions} on the cluster, from
     * {@code sourceIp}, in {@code queryLanguage} where the actions are query actions; empty when it may. A failure
     * inside Floci is thrown rather than taken for a refusal.
     */
    Optional<String> refusal(String authorization, Set<String> actions, String queryLanguage, String sourceIp,
                             NeptuneAccess access) {
        String resource = access.resourceArn();
        return RequestScopes.callAs(access.accountId(), access.region(), () -> {
            for (String action : new TreeSet<>(actions)) {
                Map<String, List<String>> conditions = new HashMap<>();
                // What the connection is: the proxy listens in plain TCP, where Neptune itself takes only TLS
                // (https://docs.aws.amazon.com/neptune/latest/userguide/security-ssl.html).
                conditions.put("aws:SecureTransport", List.of("false"));
                if (sourceIp != null) {
                    conditions.put("aws:SourceIp", List.of(sourceIp));
                }
                if (queryLanguage != null && QUERY_ACTIONS.contains(action)) {
                    conditions.put(QUERY_LANGUAGE, List.of(queryLanguage));
                }
                try {
                    Optional<IamEnforcementFilter.CallerRefusal> refused =
                            iamEnforcement.signedCallerRefusal(authorization, action, resource, conditions);
                    if (refused.isPresent()) {
                        return Optional.of(refused.get().message());
                    }
                } catch (AwsException e) {
                    if (e.getHttpStatus() >= 500) {
                        throw e;
                    }
                    return Optional.of(e.getMessage());
                }
            }
            return Optional.<String>empty();
        });
    }

    /**
     * The actions to authorize a connection by, on a cluster whose engine authorizes connections rather than queries,
     * or none where queries are authorized one by one.
     */
    static Set<String> connectionActions(NeptuneAccess access) {
        return access.authorizesQueries() ? Set.of() : Set.of(CONNECT);
    }

    /** {@code actions} of a query, the ones the cluster's engine authorizes it by. */
    static Set<String> queryActions(Set<String> actions, NeptuneAccess access) {
        return access.authorizesQueries() ? actions : Set.of();
    }

    /** Whether a {@code Host} header names one of the cluster's endpoints on its proxy port. */
    static boolean namesCluster(String host, NeptuneAccess access) {
        int colon = host.lastIndexOf(':');
        if (colon <= 0 || host.endsWith("]")) {
            return false;
        }
        String name = host.substring(0, colon).toLowerCase(Locale.ROOT);
        return access.hosts().stream().anyMatch(name::equalsIgnoreCase)
                && host.substring(colon + 1).equals(String.valueOf(access.port()));
    }

    /** The hex SHA-256 of a payload, as SigV4 signs it. */
    static String payloadHash(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A request's headers, by name whatever its case, from its head's lines after the request line. */
    static MultiMap headers(List<String> lines) {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.add(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        return headers;
    }

    /** The JSON body of a refusal, as Neptune words one: the code, the request's identifier and why. */
    static byte[] accessDeniedBody(String reason) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("requestId", UUID.randomUUID().toString());
        body.put("code", "AccessDeniedException");
        body.put("detailedMessage", reason);
        return JacksonConfig.jsonMapper().writeValueAsBytes(body);
    }

    private static MultiMap parameters(String rawQuery) {
        MultiMap parameters = MultiMap.caseInsensitiveMultiMap();
        if (rawQuery != null) {
            new QueryStringDecoder(rawQuery, false).parameters()
                    .forEach((name, values) -> values.forEach(value -> parameters.add(name, value)));
        }
        return parameters;
    }
}
