package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.core.common.VerifiedRequestCredential;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SessionCredential implements VerifiedRequestCredential {

    /** In-process provenance only; restored credentials are never admitted by the management verifier. */
    @JsonIgnore
    private boolean assumeRoleIssued;
    /** As above, for a role that a service other than Lambda assumed for a workload, which has it while it runs. */
    @JsonIgnore
    private boolean assumedForWorkload;
    @JsonIgnore
    private boolean managedSessionPolicyPresent;
    @JsonIgnore
    private LambdaExecutionBinding lambdaExecution;
    @JsonIgnore
    private SessionCredential lambdaParentSession;

    public LambdaExecutionBinding getLambdaExecution() { return lambdaExecution; }
    public void setLambdaExecution(LambdaExecutionBinding value) { lambdaExecution = value; }
    public SessionCredential getLambdaParentSession() { return lambdaParentSession; }
    public void setLambdaParentSession(SessionCredential value) { lambdaParentSession = value; }

    private String accessKeyId;
    private String secretAccessKey;
    private String sessionToken;
    private String roleArn;
    private String roleSessionName;
    private String assumedRoleId;
    private String sourceIdentity;
    private Instant expiration;
    /**
     * When the credentials were issued, the request's {@code aws:TokenIssueTime}. Null for a
     * session stored before Floci recorded it.
     */
    private Instant issuedAt;
    /** True only for credentials issued by GetSessionToken, never inferred from their key or token. */
    private boolean sessionTokenCredential;
    private Boolean multiFactorAuthPresent;
    /** Inline session policy passed to AssumeRole/GetFederationToken — further restricts role policies. */
    private String sessionPolicyDocument;
    /**
     * What the verified token a session was opened with says of its identity, for the condition keys of the session's
     * requests ({@link VerifiedIdentityContext}): an Amazon Cognito identity's claims by their own names, {@code sub},
     * and those of another issuer's token by the keys they are read as, {@code <issuer>:sub}.
     */
    private Map<String, List<String>> cognitoIdentityClaims = Map.of();
    private List<String> managedSessionPolicyArns = List.of();
    /**
     * The unique IDs those policies had when the session was made, so one created again under the same ARN is not it.
     * Null for a session stored before Floci recorded them and for a function's, whose policies are known by ARN alone.
     */
    private List<String> managedSessionPolicyIds;
    /**
     * Account of the caller that minted this session, captured at mint time. Used to route
     * temporary credentials that carry no role ARN (e.g. GetSessionToken) back to the caller. A
     * delegated session holds the customer's account here instead of the partner's that redeemed
     * the token, that being the account the credentials act in.
     */
    private String originAccountId;
    /** True when this session belongs to a Floci-launched Lambda container. */
    private boolean lambdaExecutionRole;
    private String ec2InstanceId;
    /** Exact launching instance; only live IMDS issuance establishes this identity. */
    @JsonIgnore
    private String ec2InstanceArn;
    private String ec2RoleId;
    /**
     * Exact ARN of the workload this session was minted for and is served to at the container
     * credentials endpoint: an ECS task's, for a task-role session, or a CodeBuild build's, for a
     * build's service-role session.
     */
    private String ecsTaskArn;
    /**
     * True when that workload's containers can run on while Floci restarts, as an Amazon MWAA environment's can: the
     * session then stays good until it expires, for the clients that hold it.
     */
    private boolean workloadOutlivesFloci;
    /** Exact object action and ARN for an internally generated S3 presigned URL. */
    private String presignedAction;
    private String presignedResourceArn;
    /** Exact object ARN or UUID-scoped prefix permitted for an internal S3 transfer. */
    private String scratchResourceArn;
    /**
     * Whether only S3's own signature checks may verify the session: Floci minted it for one of its backends' S3 calls,
     * so no other service takes it for its holder's identity.
     */
    private boolean s3VerificationOnly;
    /**
     * The access key of the caller a forward access session acts for: the principal whose request a service completes
     * with it, an account's 12-digit id standing for its root. Null for every other session.
     */
    private String forwardedAccessKeyId;
    /** The service principal a forward access session's requests come through, such as athena.amazonaws.com. */
    private String forwardedVia;
    /** The S3 paths, each {@code bucket/key-prefix}, a forward access session may read. */
    private List<String> forwardedReadPaths = List.of();
    /** The S3 paths, each {@code bucket/key-prefix}, a forward access session may also write. */
    private List<String> forwardedWritePaths = List.of();
    /**
     * The S3 paths, each {@code bucket/key-prefix}, a forward access session reads as a role rather than as its caller,
     * with the access key of the session of that role.
     */
    private Map<String, String> forwardedRoleReads = Map.of();
    /**
     * The long-term identity whose key minted this session through GetSessionToken or
     * GetFederationToken: an IAM user's ARN, or the account root's. Null for every other session.
     */
    private String issuerArn;
    /** The unique ID of the IAM user named by {@link #issuerArn}, so a same-named replacement is not it. */
    private String issuerUserId;
    /**
     * The identity that approved the delegation request these credentials were exchanged for, which
     * AcceptDelegationRequest records as the one "that gets mapped to the delegated credential" and
     * GetDelegatedAccessToken reports as its {@code AssumedPrincipal}. Null for every other
     * session. It is held apart from {@link #roleArn} because it is whatever identity approved the
     * request, an IAM user or the account root as much as a role, and reading it as a role would
     * resolve it by name.
     */
    private String delegatedApproverArn;
    /**
     * The permissions boundaries the delegation request restricts a role to, which is the
     * long-term half of temporary delegation: a role created with this session carries one.
     */
    private List<String> delegatedRoleBoundaryArns = new ArrayList<>();
    /**
     * When the identity behind these credentials last authenticated with an MFA device, which is
     * what {@code aws:MultiFactorAuthAge} counts from and what makes
     * {@code aws:MultiFactorAuthPresent} true. Null for a session minted without MFA, which is a
     * different thing from a long-term key: that session publishes the key as false, where a
     * long-term key publishes no key at all. A session assumed from an MFA session keeps the
     * instant the device was used rather than the instant of the assume, so the age keeps
     * counting from the authentication itself.
     */
    private Instant mfaAuthenticatedAt;
    /**
     * The session tags this session was minted with, which its requests publish as
     * {@code aws:PrincipalTag/<key>} beside the tags of the user or role it acts as. They are the
     * session's own: "session tags are valid only for the current session", and a session carries
     * them whether they came as a request member, as a SAML assertion's attributes or as a web
     * identity token's claims. Empty for a session minted with none and for one stored before
     * Floci recorded them.
     */
    private Map<String, String> sessionTags = new LinkedHashMap<>();
    /**
     * The keys among those session tags the session was asked to set as transitive, in the order
     * the request named them: "if you set a tag key as transitive, the corresponding key and value
     * passes to subsequent sessions in a role chain". A session assumed from this one inherits
     * those tags and keeps their keys transitive, so a chain carries them all the way down. Empty
     * for a session that named none, which is AWS's default: "if you choose not to specify a
     * transitive tag key, then no tags are passed from this session to any subsequent sessions".
     */
    private List<String> transitiveTagKeys = new ArrayList<>();

    @JsonProperty(value = "transitiveSessionTags", access = JsonProperty.Access.WRITE_ONLY)
    public void setTransitiveSessionTags(Map<String, String> tags) {
        transitiveTagKeys = tags == null ? new ArrayList<>() : new ArrayList<>(tags.keySet());
        if (tags != null) {
            sessionTags.putAll(tags);
        }
    }

    public Map<String, String> getTransitiveSessionTags() {
        Map<String, String> tags = new LinkedHashMap<>();
        sessionTags.forEach((key, value) -> {
            if (transitiveTagKeys.stream().anyMatch(selected -> selected.equalsIgnoreCase(key))) {
                tags.put(key, value);
            }
        });
        return Collections.unmodifiableMap(tags);
    }
    /**
     * The global keys this session's requests carry a value it was minted with as, each with the value: a session
     * minted with a source identity carries it as {@code aws:SourceIdentity}, the key the generated
     * {@code iam-authorized-actions.json} gives the value its operation set. "After a source identity is set, the
     * aws:SourceIdentity key is present in all subsequent requests made during the role session", and the value
     * "persists when a role is used to assume another role", so a session assumed from this one carries it too. A
     * session whose role was assumed with a web identity token carries the token's provider as
     * {@code aws:FederatedProvider}, and passes it to no other session. A key whose value Floci does not know, such as
     * the {@code aws:SourceIdentity} of a session of IAM Roles Anywhere, is the value of {@code floci:UnknownKeys};
     * several are the value of {@code floci:UnknownKeys/listed}, separated by commas, beside one name there that
     * covers them. Empty for a session minted with none and for one stored before Floci recorded them.
     */
    private Map<String, String> carriedKeys = new LinkedHashMap<>();
    /**
     * The identity provider a web identity session was opened through, as CloudTrail names it in
     * {@code webIdFederationData.federatedProvider}: the IAM OIDC identity provider's ARN when the
     * role's account has one for the token's issuer, and the issuer's name otherwise. Null for every
     * other session, and for one stored before Floci recorded it.
     */
    private String webIdentityProvider;
    /**
     * Whether the caller that assumed this role session authenticated with an MFA device, by
     * presenting one to {@code AssumeRole} or by signing with a session opened with one. CloudTrail
     * records it, while the session's own requests do not publish it as the MFA condition keys
     * ({@link #mfaAuthenticatedAt}): "If the IAM user assumes an IAM role, CloudTrail will also log
     * mfaAuthenticated: true in the sessionContext attributes for actions performed using the assumed
     * role. However, CloudTrail logging is separate from what IAM requires when API calls are made
     * with the assumed role's credentials."
     */
    private boolean assumedWithMfa;
    /**
     * The version of the instance metadata service that delivered an EC2 instance's role
     * credentials, {@code 1.0} for IMDSv1 and {@code 2.0} for IMDSv2, as CloudTrail records it in
     * {@code ec2RoleDelivery}. Null for every other session.
     */
    private String ec2RoleDelivery;

    public SessionCredential() {}

    public SessionCredential(String accessKeyId, String roleArn, Instant expiration) {
        this.accessKeyId = accessKeyId;
        this.roleArn = roleArn;
        this.expiration = expiration;
    }

    public SessionCredential(String accessKeyId, String roleArn, Instant expiration, String sessionPolicyDocument) {
        this.accessKeyId = accessKeyId;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String roleArn, Instant expiration,
                              String sessionPolicyDocument) {
        this(accessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument);
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String sessionToken, String roleArn,
                              Instant expiration, String sessionPolicyDocument) {
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.sessionToken = sessionToken;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String roleArn, Instant expiration,
                              String sessionPolicyDocument, String originAccountId) {
        this(accessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument, originAccountId);
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String sessionToken, String roleArn,
                              Instant expiration, String sessionPolicyDocument, String originAccountId) {
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.sessionToken = sessionToken;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
        this.originAccountId = originAccountId;
    }

    public boolean isAssumeRoleIssued() { return assumeRoleIssued; }
    public void setAssumeRoleIssued(boolean value) { assumeRoleIssued = value; }
    public boolean isAssumedForWorkload() { return assumedForWorkload; }
    public void setAssumedForWorkload(boolean value) { assumedForWorkload = value; }

    public boolean isManagedSessionPolicyPresent() { return managedSessionPolicyPresent; }
    public void setManagedSessionPolicyPresent(boolean value) { managedSessionPolicyPresent = value; }

    public String getAccessKeyId() { return accessKeyId; }
    public void setAccessKeyId(String accessKeyId) { this.accessKeyId = accessKeyId; }

    public String getSecretAccessKey() { return secretAccessKey; }
    public void setSecretAccessKey(String secretAccessKey) { this.secretAccessKey = secretAccessKey; }

    public String getSessionToken() { return sessionToken; }
    public void setSessionToken(String sessionToken) { this.sessionToken = sessionToken; }

    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }

    public String getRoleSessionName() { return roleSessionName; }
    public void setRoleSessionName(String roleSessionName) { this.roleSessionName = roleSessionName; }

    public String getSourceIdentity() { return sourceIdentity; }
    public void setSourceIdentity(String value) { sourceIdentity = value; }

    public String getAssumedRoleId() { return assumedRoleId; }
    public void setAssumedRoleId(String assumedRoleId) { this.assumedRoleId = assumedRoleId; }

    public Instant getIssuedAt() { return issuedAt; }
    public void setIssuedAt(Instant issuedAt) { this.issuedAt = issuedAt; }

    public boolean isSessionTokenCredential() { return sessionTokenCredential; }
    public void setSessionTokenCredential(boolean value) { sessionTokenCredential = value; }

    public Boolean getMultiFactorAuthPresent() {
        return multiFactorAuthPresent;
    }
    public void setMultiFactorAuthPresent(Boolean multiFactorAuthPresent) {
        this.multiFactorAuthPresent = multiFactorAuthPresent;
        if (!Boolean.TRUE.equals(multiFactorAuthPresent)) {
            mfaAuthenticatedAt = null;
        }
    }

    public Instant getMultiFactorAuthenticatedAt() { return mfaAuthenticatedAt; }

    @JsonProperty(value = "multiFactorAuthenticatedAt", access = JsonProperty.Access.WRITE_ONLY)
    public void setMultiFactorAuthenticatedAt(Instant authenticatedAt) {
        mfaAuthenticatedAt = authenticatedAt;
    }

    public Instant getExpiration() { return expiration; }
    public void setExpiration(Instant expiration) { this.expiration = expiration; }

    public List<String> getManagedSessionPolicyArns() { return managedSessionPolicyArns; }
    public void setManagedSessionPolicyArns(List<String> arns) {
        managedSessionPolicyArns = arns == null ? List.of() : List.copyOf(arns);
    }

    public List<String> getManagedSessionPolicyIds() { return managedSessionPolicyIds; }
    public void setManagedSessionPolicyIds(List<String> ids) {
        managedSessionPolicyIds = ids == null ? null : List.copyOf(ids);
    }

    public String getSessionPolicyDocument() { return sessionPolicyDocument; }
    public void setSessionPolicyDocument(String sessionPolicyDocument) { this.sessionPolicyDocument = sessionPolicyDocument; }

    public String getOriginAccountId() { return originAccountId; }
    public void setOriginAccountId(String originAccountId) { this.originAccountId = originAccountId; }

    public String getEc2RoleId() { return ec2RoleId; }
    public void setEc2RoleId(String ec2RoleId) { this.ec2RoleId = ec2RoleId; }

    public String getEc2InstanceId() { return ec2InstanceId; }
    public void setEc2InstanceId(String ec2InstanceId) { this.ec2InstanceId = ec2InstanceId; }
    public String getEc2InstanceArn() { return ec2InstanceArn; }
    public void setEc2InstanceArn(String ec2InstanceArn) { this.ec2InstanceArn = ec2InstanceArn; }

    public String getEcsTaskArn() { return ecsTaskArn; }
    public void setEcsTaskArn(String ecsTaskArn) { this.ecsTaskArn = ecsTaskArn; }

    public boolean isWorkloadOutlivesFloci() { return workloadOutlivesFloci; }
    public void setWorkloadOutlivesFloci(boolean workloadOutlivesFloci) { this.workloadOutlivesFloci = workloadOutlivesFloci; }

    public String getPresignedAction() { return presignedAction; }
    public void setPresignedAction(String presignedAction) { this.presignedAction = presignedAction; }

    public String getPresignedResourceArn() { return presignedResourceArn; }
    public void setPresignedResourceArn(String presignedResourceArn) { this.presignedResourceArn = presignedResourceArn; }

    public boolean isS3VerificationOnly() { return s3VerificationOnly; }
    public void setS3VerificationOnly(boolean s3VerificationOnly) { this.s3VerificationOnly = s3VerificationOnly; }

    public String getScratchResourceArn() { return scratchResourceArn; }
    public void setScratchResourceArn(String scratchResourceArn) {
        this.scratchResourceArn = scratchResourceArn;
    }

    public String getForwardedAccessKeyId() { return forwardedAccessKeyId; }
    public void setForwardedAccessKeyId(String forwardedAccessKeyId) {
        this.forwardedAccessKeyId = forwardedAccessKeyId;
    }

    public String getForwardedVia() { return forwardedVia; }
    public void setForwardedVia(String forwardedVia) { this.forwardedVia = forwardedVia; }

    public List<String> getForwardedReadPaths() { return forwardedReadPaths; }
    public void setForwardedReadPaths(List<String> paths) {
        this.forwardedReadPaths = paths == null ? List.of() : List.copyOf(paths);
    }

    public Map<String, String> getForwardedRoleReads() { return forwardedRoleReads; }
    public void setForwardedRoleReads(Map<String, String> reads) {
        this.forwardedRoleReads = reads == null ? Map.of() : Map.copyOf(reads);
    }

    public List<String> getForwardedWritePaths() { return forwardedWritePaths; }
    public void setForwardedWritePaths(List<String> paths) {
        this.forwardedWritePaths = paths == null ? List.of() : List.copyOf(paths);
    }

    public boolean isLambdaExecutionRole() { return lambdaExecutionRole; }
    public void setLambdaExecutionRole(boolean lambdaExecutionRole) { this.lambdaExecutionRole = lambdaExecutionRole; }

    public String getIssuerArn() { return issuerArn; }
    public void setIssuerArn(String issuerArn) { this.issuerArn = issuerArn; }

    public String getIssuerUserId() { return issuerUserId; }
    public void setIssuerUserId(String issuerUserId) { this.issuerUserId = issuerUserId; }

    public String getDelegatedApproverArn() { return delegatedApproverArn; }

    public List<String> getDelegatedRoleBoundaryArns() { return delegatedRoleBoundaryArns; }

    public void setDelegatedRoleBoundaryArns(List<String> delegatedRoleBoundaryArns) {
        this.delegatedRoleBoundaryArns = delegatedRoleBoundaryArns == null
                ? new ArrayList<>() : new ArrayList<>(delegatedRoleBoundaryArns);
    }
    public void setDelegatedApproverArn(String arn) { this.delegatedApproverArn = arn; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Instant getMfaAuthenticatedAt() {
        return Boolean.TRUE.equals(multiFactorAuthPresent) ? mfaAuthenticatedAt : null;
    }

    public void setMfaAuthenticatedAt(Instant mfaAuthenticatedAt) {
        this.mfaAuthenticatedAt = mfaAuthenticatedAt;
        this.multiFactorAuthPresent = mfaAuthenticatedAt != null;
    }

    public Map<String, String> getSessionTags() {
        return Collections.unmodifiableMap(sessionTags);
    }

    public void setSessionTags(Map<String, String> sessionTags) {
        this.sessionTags = sessionTags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(sessionTags);
    }

    public List<String> getTransitiveTagKeys() {
        return transitiveTagKeys;
    }

    public void setTransitiveTagKeys(List<String> transitiveTagKeys) {
        this.transitiveTagKeys = transitiveTagKeys == null
                ? new ArrayList<>() : new ArrayList<>(transitiveTagKeys);
    }

    public Map<String, List<String>> getCognitoIdentityClaims() {
        return cognitoIdentityClaims;
    }

    public void setCognitoIdentityClaims(Map<String, List<String>> claims) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        if (claims != null) {
            claims.forEach((key, value) -> copy.put(key, List.copyOf(value)));
        }
        this.cognitoIdentityClaims = Map.copyOf(copy);
    }

    public String getWebIdentityProvider() {
        return webIdentityProvider;
    }

    public void setWebIdentityProvider(String webIdentityProvider) {
        this.webIdentityProvider = webIdentityProvider;
    }

    public Map<String, String> getCarriedKeys() {
        return carriedKeys;
    }

    public void setCarriedKeys(Map<String, String> carriedKeys) {
        this.carriedKeys = carriedKeys == null ? new LinkedHashMap<>() : new LinkedHashMap<>(carriedKeys);
    }

    public boolean isAssumedWithMfa() {
        return assumedWithMfa;
    }

    public void setAssumedWithMfa(boolean assumedWithMfa) {
        this.assumedWithMfa = assumedWithMfa;
    }

    public String getEc2RoleDelivery() {
        return ec2RoleDelivery;
    }

    public void setEc2RoleDelivery(String ec2RoleDelivery) {
        this.ec2RoleDelivery = ec2RoleDelivery;
    }
}
