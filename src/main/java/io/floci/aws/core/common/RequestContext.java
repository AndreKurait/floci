package io.floci.aws.core.common;

import io.floci.aws.services.iam.ForwardedEncryptionContexts;
import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Holds per-request derived values, account ID, region and partition, extracted from the
 * incoming AWS credential and Authorization header. Populated by
 * {@link AccountContextFilter} before any handler runs.
 */
@RequestScoped
public class RequestContext {

    private String accountId;
    private String region;
    private String partition;
    private String accessKeyId;
    private String signatureVerifiedAccessKeyId;
    private String sessionToken;
    /** Set only after the native SigV4 header verifier authenticates this request. */
    private VerifiedRequestCredential verifiedSession;
    private String verifiedSecret;
    private String verifiedToken;
    /** The account of the registered credential an identity lookup was signed with; only the signature filter sets it. */
    private String verifiedAccountId;
    /** The API key IAM decides this request for; null for a request made with none. */
    private PresentedApiKey apiKey;
    private String forwardedVia;
    private Set<String> servedScopes;
    private ForwardedEncryptionContexts.Given givenEncryptionContext;

    /**
     * The encryption context the request gives for its service's requests to AWS KMS, null without the setting, outside
     * a request and once it is answered.
     */
    public ForwardedEncryptionContexts.Given getGivenEncryptionContext() {
        return givenEncryptionContext;
    }

    void setGivenEncryptionContext(ForwardedEncryptionContexts.Given given) {
        givenEncryptionContext = given;
    }

    public String getVerifiedAccountId() {
        return verifiedAccountId;
    }

    void setVerifiedAccountId(String accountId) {
        verifiedAccountId = accountId;
    }

    private Boolean iamGovernanceBypass;
    private String s3VirtualHostBucket;
    private String s3AccessPointArn;
    private String s3AccessPointBucket;
    private String s3AccessPointBucketAccountId;
    private String s3AccessPointOperation;
    private String s3AccessPointRequestedName;
    /**
     * What this request's MFA members amounted to, or null until something asks. Held here because
     * the enforcement filter and the STS operation both read it and a code is spent when it
     * authenticates, so the two have to read one answer rather than each take their own.
     */
    private RequestMfaClaim mfaClaim;
    private AuthorizedValues authorizedValues;
    private final Map<Object, Object> answers = new HashMap<>();
    /** Dispatch must keep the service snapshot that passed this request's permission checks. */
    private AuthorizedRequestSnapshot authorizedSnapshot;

    /** Authentication provenance, distinct from an account-scoped internal request. */
    public boolean isSignatureVerifiedFor(String accessKey) {
        return accessKey != null && accessKey.equals(signatureVerifiedAccessKeyId);
    }

    /** Only the signature filter in this package records a successful verification. */
    void recordVerifiedSignature(String accessKey) {
        signatureVerifiedAccessKeyId = accessKey;
    }

    /**
     * An API key a request carries as its bearer token, read once: the {@code Authorization} header it came in, the ID
     * of the credential it stands for and the account it acts in.
     */
    public record PresentedApiKey(String authorization, String credentialId, String accountId) {
    }

    /**
     * The API key {@code authorization} carries, when it is this request's header and {@link IamEnforcementFilter}
     * decided the request for a key read from it, so what a handler checks next is checked for the same principal.
     */
    public Optional<PresentedApiKey> apiKey(String authorization) {
        return apiKey != null && apiKey.authorization().equals(authorization) ? Optional.of(apiKey) : Optional.empty();
    }

    /** Whether {@code credentialId} is the ID of the credential this request's own API key stands for. */
    boolean carriesApiKeyOf(String credentialId) {
        return apiKey != null && apiKey.credentialId().equals(credentialId);
    }

    /** Only the enforcement filter in this package records a key it found usable, in the request's own account. */
    void recordApiKey(String authorization, String credentialId) {
        apiKey = new PresentedApiKey(authorization, credentialId, accountId);
    }

    public VerifiedRequestCredential getVerifiedSession() {
        return verifiedSession != null && Objects.equals(verifiedSecret, verifiedSession.getSecretAccessKey())
                && Objects.equals(verifiedToken, verifiedSession.getSessionToken()) ? verifiedSession : null;
    }

    public void setVerifiedSession(VerifiedRequestCredential session, String secret, String token) {
        verifiedSession = session;
        verifiedSecret = secret;
        verifiedToken = token;
    }
    private boolean apiRequest;
    /** The keys a call made for this request with forward access sessions carries, null until set. */
    private Map<String, List<String>> forwardedConnectionKeys;
    /** Whether the request's own resources were decided, so its other checks leave those keys as they are. */
    private boolean forwardedConnectionKeysSettled;

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    /**
     * What {@code work} gives run as a request of {@code accountId}, whose stores it reads, the request's own account
     * restored after it, whatever it throws: a browser POST names its caller only in its form.
     */
    public <T> T asAccount(String accountId, Supplier<T> work) {
        String own = this.accountId;
        this.accountId = accountId;
        try {
            return work.get();
        } finally {
            this.accountId = own;
        }
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    /**
     * Sets the Region the request runs in together with that Region's partition, as {@code regionResolver} scopes
     * it ({@link RegionResolver#partitionForRegion}). A request names its partition only through its Region, so
     * this is the way to set one: a request routed to the owner of an API or a function URL takes the owner's
     * partition with the owner's Region, and what is minted afterwards ({@link RegionResolver#buildGlobalArn}) is
     * in it. {@link #setRegion} alone leaves the partition of whatever Region was there before.
     */
    public void applyRegion(String region, RegionResolver regionResolver) {
        this.region = region;
        this.partition = regionResolver.partitionForRegion(region);
    }

    /**
     * The partition the request's signing region belongs to ({@code aws}, {@code aws-cn}, ...),
     * or null when nothing set it, in which case {@link RegionResolver#getPartition()} answers
     * with the deployment's partition.
     */
    public String getPartition() {
        return partition;
    }

    public void setPartition(String partition) {
        this.partition = partition;
    }

    public String getAccessKeyId() {
        return accessKeyId;
    }

    public void setAccessKeyId(String accessKeyId) {
        this.accessKeyId = accessKeyId;
    }

    public String getSessionToken() {
        return sessionToken;
    }

    public void setSessionToken(String sessionToken) {
        this.sessionToken = sessionToken;
    }

    /**
     * IAM's decision on an S3 delete or retention change that sends
     * {@code x-amz-bypass-governance-retention}: true when it overrides a governance lock and the caller
     * may bypass it, false when it overrides none, so no bypass permission was checked, and null when
     * IAM did not decide. S3Controller lets the operation bypass a lock only as far as this allows.
     */
    /**
     * Whether the scope is serving the API request the server received, which {@link AccountContextFilter} marks
     * it as: one operation, checked and then acted on. False in work {@link RequestScopes} runs, a background worker
     * or one service calling another on a customer's behalf, which can go on long after a check, as a Step
     * Functions execution does.
     */
    public boolean isApiRequest() {
        return apiRequest;
    }

    public void setApiRequest(boolean apiRequest) {
        this.apiRequest = apiRequest;
    }

    /**
     * The keys of this request's connection that a call a service makes for it with forward access sessions carries
     * the same value of ({@link IamConditionContextResolver#forwardedConnectionKeys}), as IAM decided the request on
     * them; none until it did.
     */
    public Map<String, List<String>> getForwardedConnectionKeys() {
        return forwardedConnectionKeys == null ? Map.of() : forwardedConnectionKeys;
    }

    /**
     * Takes {@code keys} as the ones IAM decided the request on for one of its resources: a key keeps its value only
     * while each resource was decided with that same value, so one the request carried for some resources and not
     * others is carried by none of its forwarded calls. Nothing once they are settled
     * ({@link #settleForwardedConnectionKeys}).
     */
    public void decidedOnForwardedConnectionKeys(Map<String, List<String>> keys) {
        if (forwardedConnectionKeysSettled) {
            return;
        }
        if (forwardedConnectionKeys == null) {
            forwardedConnectionKeys = Map.copyOf(keys);
            return;
        }
        Map<String, List<String>> agreed = new HashMap<>(forwardedConnectionKeys);
        agreed.entrySet().removeIf(kept -> !kept.getValue().equals(keys.get(kept.getKey())));
        forwardedConnectionKeys = Map.copyOf(agreed);
    }

    /**
     * Keeps the keys as the request's own resources were decided on them, those of the initial request a forwarded
     * call follows ("subsequent FAS requests use the same aws:SourceIP condition key value"): the checks made after
     * them, of what else the request needs (a routed resource in another Region, a companion, the tagging action),
     * leave them as they are, so a forwarded call the filter decides and one asked after the request was answered
     * carry the same values.
     */
    public void settleForwardedConnectionKeys() {
        forwardedConnectionKeysSettled = true;
    }

    /**
     * Runs {@code body} with {@code keys} as the ones a forwarded call carries ({@link #getForwardedConnectionKeys}),
     * restoring what this scope held afterwards: a check asked after its request was answered, in another scope.
     */
    public <T> T callWithForwardedConnectionKeys(Map<String, List<String>> keys, Supplier<T> body) {
        Map<String, List<String>> previous = forwardedConnectionKeys;
        forwardedConnectionKeys = keys;
        try {
            return body.get();
        } finally {
            forwardedConnectionKeys = previous;
        }
    }

    /**
     * Runs {@code body} as a check of a request made to {@code servedScopes} ({@link #getServedScopes}) that the
     * service {@code forwardedVia} sent for its caller, null for the caller's own ({@link #getForwardedVia}), restoring
     * what this scope held afterwards: a check asked after its request was answered, in another scope.
     */
    public <T> T callServing(Set<String> servedScopes, String forwardedVia, Supplier<T> body) {
        Set<String> previousScopes = this.servedScopes;
        String previousVia = this.forwardedVia;
        this.servedScopes = servedScopes;
        this.forwardedVia = forwardedVia;
        try {
            return body.get();
        } finally {
            this.servedScopes = previousScopes;
            this.forwardedVia = previousVia;
        }
    }

    /**
     * The values IAM allows the caller of the ones the request's operation takes one or more of, or null when it has
     * none or IAM did not decide.
     */
    public AuthorizedValues getAuthorizedValues() {
        return authorizedValues;
    }

    public void setAuthorizedValues(AuthorizedValues authorizedValues) {
        this.authorizedValues = authorizedValues;
    }

    public RequestMfaClaim getMfaClaim() {
        return mfaClaim;
    }

    public void setMfaClaim(RequestMfaClaim mfaClaim) {
        this.mfaClaim = mfaClaim;
    }

    public Boolean getIamGovernanceBypass() {
        return iamGovernanceBypass;
    }

    public void setIamGovernanceBypass(Boolean iamGovernanceBypass) {
        this.iamGovernanceBypass = iamGovernanceBypass;
    }

    public AuthorizedRequestSnapshot getAuthorizedSnapshot() {
        return authorizedSnapshot;
    }

    public void setAuthorizedSnapshot(AuthorizedRequestSnapshot snapshot) {
        authorizedSnapshot = snapshot;
    }

    /**
     * The bucket S3VirtualHostFilter routed this request to, or null for a path-style request.
     * Held here because the controller derives response URLs from the routing decision, which
     * can come from an existing-bucket lookup that is not reproducible from the host alone.
     */
    public String getS3VirtualHostBucket() {
        return s3VirtualHostBucket;
    }

    public void setS3VirtualHostBucket(String s3VirtualHostBucket) {
        this.s3VirtualHostBucket = s3VirtualHostBucket;
    }

    /**
     * The service principal this request comes through when it is signed with a forward access session, which
     * {@code IamEnforcementFilter} sets once it has checked the session's reach, or null for any other request. A
     * service the request then asks, as S3 asks KMS for an object's key, sees it in {@code aws:CalledVia}.
     */
    public String getForwardedVia() {
        return forwardedVia;
    }

    public void setForwardedVia(String forwardedVia) {
        this.forwardedVia = forwardedVia;
    }

    /**
     * The services this request is made to, which {@code IamEnforcementFilter} records as the first thing it decides:
     * its route's, then the one its credential resolves to. A check it makes for an action of another service
     * travels through no VPC endpoint of that service. Null where the filter did not run, such as work Floci does
     * off a request, where a check travels through no VPC endpoint at all.
     */
    public Set<String> getServedScopes() {
        return servedScopes;
    }

    public void setServedScopes(Set<String> servedScopes) {
        this.servedScopes = servedScopes == null ? null : Set.copyOf(servedScopes);
    }

    /** What {@code lookup} gives, looked up once for {@code question} in this request ({@link RequestScopes#once}). */
    @SuppressWarnings("unchecked")
    <T> T once(Object question, Supplier<T> lookup) {
        if (!answers.containsKey(question)) {
            answers.put(question, lookup.get());
        }
        return (T) answers.get(question);
    }

    /**
     * The S3 access point ARN that {@code S3VirtualHostFilter} routed this data-plane request
     * through, or null when the request targeted a bucket directly.
     */
    public String getS3AccessPointArn() {
        return s3AccessPointArn;
    }

    public void setS3AccessPointArn(String s3AccessPointArn) {
        this.s3AccessPointArn = s3AccessPointArn;
    }

    /**
     * The backing bucket name for the S3 access point route, or null when the request did not
     * arrive through an access point.
     */
    public String getS3AccessPointBucket() {
        return s3AccessPointBucket;
    }

    /**
     * The AWS account ID that owns the backing bucket for the S3 access point route, or null when
     * the request did not arrive through an access point.
     */
    public String getS3AccessPointBucketAccountId() {
        return s3AccessPointBucketAccountId;
    }

    /**
     * The operation a request routed through an S3 access point was matched to, as {@code <namespace>:<Operation>},
     * which says what it is checked on through the access point; null before it is matched, or for a request through
     * none.
     */
    public String getS3AccessPointOperation() {
        return s3AccessPointOperation;
    }

    public void setS3AccessPointOperation(String s3AccessPointOperation) {
        this.s3AccessPointOperation = s3AccessPointOperation;
    }

    /**
     * The name a request routed through an S3 access point gave it in place of a bucket's: its alias, or its ARN for a
     * request naming it by ARN or by name on its own host; null for a request through none.
     */
    public String getS3AccessPointRequestedName() {
        return s3AccessPointRequestedName;
    }

    public void setS3AccessPointRequestedName(String s3AccessPointRequestedName) {
        this.s3AccessPointRequestedName = s3AccessPointRequestedName;
    }

    public void setS3AccessPointRoute(String accessPointArn, String bucket, String bucketAccountId) {
        this.s3AccessPointArn = accessPointArn;
        this.s3AccessPointBucket = bucket;
        this.s3AccessPointBucketAccountId = bucketAccountId;
    }
}
