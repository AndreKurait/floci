package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * Validates ElastiCache IAM auth tokens (SigV4 presigned URLs).
 * Extracted from ElastiCacheQueryHandler so it can be shared with the TCP auth proxy.
 * The SigV4 signature verification itself lives in {@link SigV4RequestValidator}, shared
 * with {@code RdsSigV4Validator}; this class only handles the ElastiCache-specific token
 * shape (cluster ID as the signed host, {@code User} for identity). Whether the token's signer may connect is
 * {@link #authorizes}, which {@link IamAuthTokenAuthorizer} decides.
 */
@ApplicationScoped
public class SigV4Validator {

    private static final Logger LOG = Logger.getLogger(SigV4Validator.class);

    private final SigV4RequestValidator requestValidator;
    private final IamAuthTokenAuthorizer authorizer;

    @Inject
    public SigV4Validator(IamService iamService, IamAuthTokenAuthorizer authorizer) {
        this.requestValidator = new SigV4RequestValidator(iamService);
        this.authorizer = authorizer;
    }

    /**
     * The cache or cluster a token signs in to: the service and the Region the token has to be signed for ("The
     * signature uses the service name elasticache, the AWS Region of the cache", and the {@code memorydb} service "in
     * the Region of the cluster"), the name it names as its host, or null to take any, and the account whose long-term
     * access keys may sign for it, or null for the calling request's.
     */
    public record Cache(String service, String region, String name, String ownerAccountId) {
    }

    /**
     * Validates the given IAM auth token against the cache and the username it signs in to.
     * The token is a presigned URL without the scheme, e.g.:
     * {@code clusterId/?Action=connect&User=...&X-Amz-Signature=...}
     *
     * @param token the presigned URL token
     * @param cache the cache it has to be signed for; one whose Region is not known takes none
     * @param expectedUsername the Redis username from the AUTH command;
     *                         must match the {@code User} in the token. May be null to skip.
     * @return true if the token is valid, identities match, and the token is not expired
     */
    public boolean validate(String token, Cache cache, String expectedUsername) {
        if (cache.region() == null) {
            LOG.debugv("Refusing an IAM token for a cache whose Region is not known");
            return false;
        }
        try {
            URI uri = URI.create("http://" + token);
            String clusterId = uri.getHost();
            String rawQuery = uri.getRawQuery();

            if (clusterId == null || rawQuery == null) {
                LOG.debugv("IAM token missing clusterId or query string");
                return false;
            }

            if (cache.name() != null && !cache.name().equalsIgnoreCase(clusterId)) {
                LOG.debugv("IAM token cluster mismatch: expected={0}, got={1}", cache.name(), clusterId);
                return false;
            }

            return requestValidator.validate(rawQuery,
                    new SigV4RequestValidator.PresignedRequest("GET", clusterId, "connect", cache.service(),
                            SigV4RequestValidator.TOKEN_LIFETIME),
                    cache.region(), "User", false, expectedUsername, "IAM token", cache.ownerAccountId(),
                    Duration.ZERO);
        } catch (Exception e) {
            // Only the class: a URI parser's message quotes the whole token, security token and signature included.
            LOG.debugv("IAM token validation error: {0}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Whether {@code token} signs in as {@code username} to {@code cache} from {@code sourceIp}: a valid token for
     * them, as {@link #validate} checks, whose signer may connect to each of {@code resources}, as {@link #authorizes}
     * checks.
     */
    public boolean admits(String token, Cache cache, String username, List<String> resources, String sourceIp) {
        return validate(token, cache, username) && authorizes(token, resources, sourceIp);
    }

    /**
     * Whether the caller who signed {@code token}, a token {@link #validate} has accepted, may connect to each of
     * {@code resources}, the cache or cluster it signs in to and the user it signs in as, from {@code sourceIp}, the
     * address the connection came from, or null where it names none.
     */
    public boolean authorizes(String token, List<String> resources, String sourceIp) {
        String rawQuery;
        try {
            rawQuery = URI.create("http://" + token).getRawQuery();
        } catch (IllegalArgumentException e) {
            return false;
        }
        return authorizer.allows(rawQuery, resources, sourceIp);
    }
}
