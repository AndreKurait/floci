package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4RequestValidator.SignedToken;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Who an IAM client of an MSK cluster is, and what it may do there. The client's signature is checked with the secret
 * of the key that made it, which has to belong to the cluster's account, and each action is decided as
 * {@link IamEnforcementFilter#signedCallerRefusal} decides one of a signed caller elsewhere. With IAM enforcement off
 * the signature is all that is needed, as at Floci's other IAM listeners. What cannot be read is refused.
 */
@ApplicationScoped
public class MskIamAccess {

    private static final Logger LOG = Logger.getLogger(MskIamAccess.class);
    private static final String CREDENTIAL = "X-Amz-Credential";
    /**
     * The client's address is not known, as its connection arrives from the broker's relay. IAM decides a policy
     * that asks for {@code aws:SourceIp} as one whose key is missing: neither an Allow nor a Deny for certain
     * addresses applies. Its connection is always a TLS one: {@link MskIamListener} reads nothing of a client's before
     * the TLS handshake, as MSK has its IAM clients connect with {@code SASL_SSL}:
     * https://docs.aws.amazon.com/msk/latest/developerguide/configure-clients-for-iam-access-control.html
     */
    private static final Map<String, List<String>> CONDITIONS = Map.of("aws:SecureTransport", List.of("true"));

    private final IamService iamService;
    private final IamEnforcementFilter iamEnforcement;
    private final SigV4RequestValidator signatures;
    private final ObjectMapper mapper;

    @Inject
    public MskIamAccess(IamService iamService, IamEnforcementFilter iamEnforcement, ObjectMapper mapper) {
        this.iamService = iamService;
        this.iamEnforcement = iamEnforcement;
        this.signatures = new SigV4RequestValidator(iamService);
        this.mapper = mapper;
    }

    /**
     * The permissions of the client that signs in with {@code message}, or empty when it does not: its signature is
     * not good for this cluster, or it may not connect.
     *
     * @param brokerNames the names of the cluster's brokers, in lower case
     */
    Optional<KafkaRequestGate.Permissions> signIn(String mechanism, ByteBuffer message, AwsArnUtils.Arn cluster,
                                                  Set<String> brokerNames) {
        Optional<SignedToken> signed = MskIamToken.read(mechanism, message, brokerNames, cluster.region(), mapper)
                .flatMap(presigned -> signatures.verifyFromAnyAccount(presigned.rawQuery(),
                        MskIamToken.expected(presigned.host()), "MSK IAM token"))
                .filter(token -> cluster.region().equals(token.region()));
        if (signed.isEmpty()) {
            LOG.debugv("A client of {0} did not sign in: its signature is not good for the cluster", cluster);
            return Optional.empty();
        }
        String accessKeyId = signed.get().accessKeyId();
        String authorization = IamEnforcementFilter.requestAuthorization(null,
                new MultivaluedHashMap<>(Map.of(CREDENTIAL, signed.get().credential())));
        KafkaRequestGate.Permissions permissions = (permission, name) ->
                allows(accessKeyId, authorization, cluster, permission, name);
        return permissions.allows(KafkaPermission.CONNECT) ? Optional.of(permissions) : Optional.empty();
    }

    /** Decided anew for every request, so a policy that changes and a key that goes count on open connections too. */
    private boolean allows(String accessKeyId, String authorization, AwsArnUtils.Arn cluster,
                           KafkaPermission permission, String name) {
        String resource = permission.resource(cluster, name);
        try {
            return RequestScopes.callAs(cluster.accountId(), cluster.region(), () -> {
                if (!SigV4RequestValidator.LEGACY_ACCESS_KEY_ID.equals(accessKeyId)
                        && !iamService.resolveAccountId(accessKeyId).equals(Optional.of(cluster.accountId()))) {
                    LOG.debugv("{0} refused on {1}: the key is not one of the cluster''s account, or no longer good",
                            permission.action(), SigV4RequestValidator.sanitizeForLog(resource));
                    return false;
                }
                Optional<IamEnforcementFilter.CallerRefusal> refusal = iamEnforcement.signedCallerRefusal(
                        authorization, permission.action(), resource, CONDITIONS);
                refusal.ifPresent(refused -> LOG.debugv("MSK refused an IAM client: {0}",
                        SigV4RequestValidator.sanitizeForLog(refused.message())));
                return refusal.isEmpty();
            });
        } catch (RuntimeException e) {
            LOG.warnv(e, "{0} on {1} could not be decided, so it is refused", permission.action(),
                    SigV4RequestValidator.sanitizeForLog(resource));
            return false;
        }
    }
}
