package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Role resolution and S3 authorization shared by {@code COPY}, {@code UNLOAD}, and Redshift
 * Spectrum: validates an {@code IAM_ROLE} ARN against the cluster and Redshift's trust policy,
 * mints a short-lived session, and evaluates the role's identity policy for one S3 action.
 *
 * <p>Extracted from {@link S3CopySimulator} so the Spectrum package shares one implementation.
 */
public final class RedshiftRoleAccess {

    private static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";
    private static final String SQLSTATE_INTERNAL = "XX000";
    /** What Amazon Redshift's guides say a comma-separated {@code IAM_ROLE} value has to be. */
    private static final IamAuthorizedActions.RoleChain CHAIN = IamAuthorizedActions.roleChain("redshift");

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARACTERS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    /** COPY/UNLOAD is synchronous end-to-end; this only needs to outlive one statement. */
    private static final Duration ROLE_SESSION_TTL = Duration.ofMinutes(5);
    /** Spectrum streams rows lazily and authorizes each object as it is read, so one query can outlive a COPY. */
    public static final Duration STREAMING_ROLE_SESSION_TTL = Duration.ofMinutes(30);

    // S3Service's signed-request authorization only checks the bucket's resource policy: for a
    // genuine HTTP request the identity-policy gate already happened upstream in
    // IamEnforcementFilter before the request ever reached S3Service. This in-process call never
    // goes through that filter, so the role's identity policy is evaluated here explicitly. What the bucket's
    // policy says, S3 decides with the evaluator that knows the members of the service principals it names.
    // Stateless (only needs an ObjectMapper), so a local instance avoids threading a new
    // dependency through the whole proxy chain for this one check.
    private static final IamPolicyEvaluator ROLE_POLICY_EVALUATOR = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private static final AssumeRolePolicyEvaluator ROLE_TRUST_POLICY_EVALUATOR =
            new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), ROLE_POLICY_EVALUATOR);

    private RedshiftRoleAccess() {
    }

    public record RoleSession(String accessKeyId, String secretAccessKey, String sessionToken,
                              String terminalRoleArn) {
        public RoleSession(String accessKeyId, String secretAccessKey, String sessionToken) {
            this(accessKeyId, secretAccessKey, sessionToken, null);
        }

        // Do not print secret and token to logs via the default toString
        @Override
        public String toString() {
            return "RoleSession[accessKeyId=" + accessKeyId + "]";
        }
    }

    /**
     * Parses a comma-separated sequence of IAM role ARNs with no whitespace and no length limit.
     *
     * @throws IllegalArgumentException when {@code raw} is blank or any segment is not a valid IAM role ARN
     */
    public static List<String> parseRoleArns(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "IAM Role '" + raw + "' could not be assumed: malformed ARN");
        }
        String[] segments = raw.split(",", -1);
        List<String> roles = new ArrayList<>(segments.length);
        for (String segment : segments) {
            if (segment.isEmpty() || !segment.equals(segment.trim())) {
                throw new IllegalArgumentException(
                        "IAM Role '" + raw + "' could not be assumed: malformed ARN");
            }
            AwsArnUtils.Arn parsed;
            try {
                parsed = AwsArnUtils.parse(segment);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "IAM Role '" + segment + "' could not be assumed: malformed ARN", e);
            }
            if (!AwsArnShapes.isIamRole(parsed)) {
                throw new IllegalArgumentException(
                        "IAM Role '" + segment + "' could not be assumed: not an IAM role ARN");
            }
            roles.add(segment);
        }
        return List.copyOf(roles);
    }

    /**
     * Parsed sequence of the IAM role ARNs of a chain, separated by commas with no whitespace, no more than Amazon
     * Redshift takes.
     */
    public record RoleChain(List<String> roleArns) {
        public RoleChain {
            if (roleArns == null || roleArns.isEmpty() || roleArns.size() > CHAIN.maximum()) {
                throw new IllegalArgumentException(
                        "Role chain must contain between 1 and " + CHAIN.maximum() + " roles");
            }
            roleArns = List.copyOf(roleArns);
        }

        public static RoleChain parse(String raw) {
            List<String> roles;
            try {
                roles = parseRoleArns(raw);
            } catch (IllegalArgumentException e) {
                throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                        e.getMessage(), e.getCause());
            }
            if (roles.size() > CHAIN.maximum()) {
                throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                        "IAM Role chain exceeds maximum of " + CHAIN.maximum() + " roles", null);
            }
            return new RoleChain(roles);
        }

        public String first() {
            return roleArns.get(0);
        }

        public String terminal() {
            return roleArns.get(roleArns.size() - 1);
        }

        public int size() {
            return roleArns.size();
        }

        public boolean isChained() {
            return roleArns.size() > 1;
        }

        /** Returns the last ARN in a comma-separated chain, or {@code raw} itself when not chained. */
        public static String terminalRoleArn(String raw) {
            if (raw == null) {
                return null;
            }
            String[] segments = segments(raw);
            return segments[segments.length - 1];
        }

        private static String[] segments(String raw) {
            return raw.split(",", -1);
        }
    }

    /**
     * Validates the role ARN (or comma-separated role chain), its account and trust policies hop by hop,
     * then mints a short-lived session for the terminal role.
     */
    public static RoleSession resolveRoleSession(String iamRoleArn, IamService iamService,
                                          String clusterAccountId, List<String> associatedRoleArns) {
        return resolveRoleSession(iamRoleArn, iamService, new RedshiftRoleCaller(clusterAccountId, associatedRoleArns));
    }

    public static RoleSession resolveRoleSession(String iamRoleArn, IamService iamService, RedshiftRoleCaller caller) {
        return resolveRoleSession(iamRoleArn, iamService, caller, ROLE_SESSION_TTL);
    }

    /** As above, with a session lasting {@code sessionTtl}. */
    public static RoleSession resolveRoleSession(String iamRoleArn, IamService iamService, RedshiftRoleCaller caller,
                                                 Duration sessionTtl) {
        RoleChain chain = RoleChain.parse(iamRoleArn);
        // The proxy knows no Region the assumptions are called in, so their requests have no aws:RequestedRegion.
        verifyChain(chain, iamService, caller, null);

        String terminalRoleArn = chain.terminal();
        AwsArnUtils.Arn terminalParsed = AwsArnUtils.parse(terminalRoleArn);
        String accessKeyId = "ASIA" + randomString(UPPER_ALPHANUMERIC, 16);
        // A session token is required: IamService.findSecretKey(accessKeyId, sessionToken) treats a
        // null token on either side as a non-match, so a tokenless session can never be recognised
        // as a known access key and every signed authorization call would fail closed.
        String sessionToken = randomString(SECRET_CHARACTERS, 200);
        String secretAccessKey = randomString(SECRET_CHARACTERS, 40);
        iamService.registerSessionForAccount(terminalParsed.accountId(), accessKeyId,
                secretAccessKey, sessionToken, terminalRoleArn,
                Instant.now().plus(sessionTtl), null);
        return new RoleSession(accessKeyId, secretAccessKey, sessionToken, terminalRoleArn);
    }

    /**
     * Why Redshift may not use the comma-separated chain {@code iamRoleArn} for {@code caller}, as it checks one
     * before assuming it ({@link #verifyChain}), or nothing when it may: the chain parses as one Redshift takes, its
     * first role is attached to the cluster and trusts the caller's service, and each role may assume the next, in
     * {@code region}.
     */
    public static Optional<String> chainRefusal(String iamRoleArn, IamService iamService, RedshiftRoleCaller caller,
                                                String region) {
        try {
            verifyChain(RoleChain.parse(iamRoleArn), iamService, caller, region);
            return Optional.empty();
        } catch (S3CopySimulator.S3TransferException e) {
            return Optional.of(e.getMessage());
        }
    }

    /**
     * Checks {@code chain} as Redshift does before assuming it for {@code caller}: the first role is of the cluster's
     * account where the guides say it has to be ({@code CHAIN}), attached to the cluster, existing and trusting the
     * caller's service, and each role may assume the next ({@link #hopRefusal}).
     *
     * @param region the one the assumptions are called in, null when it is not known
     * @throws S3CopySimulator.S3TransferException naming the role Redshift could not assume, and why
     */
    private static void verifyChain(RoleChain chain, IamService iamService, RedshiftRoleCaller caller, String region) {
        String clusterAccountId = caller.accountId();
        List<String> associatedRoleArns = caller.associatedRoleArns();
        String firstRoleArn = chain.first();
        AwsArnUtils.Arn firstParsed = AwsArnUtils.parse(firstRoleArn);
        if (CHAIN.attachedInAccount() && clusterAccountId != null
                && !clusterAccountId.equals(firstParsed.accountId())) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn
                            + "' could not be assumed: cross-account role ARNs must be chained from a cluster "
                            + "account role", null);
        }
        if (clusterAccountId != null && associatedRoleArns != null && !associatedRoleArns.contains(firstRoleArn)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn
                            + "' could not be assumed: role is not associated with the Redshift cluster", null);
        }
        // The path counts, as STS AssumeRole takes it: an ARN naming the role under another path names no role,
        // so the iam:PassRole check on the ARN the cluster was given covers the role assumed here.
        Optional<IamRole> firstRole = findRole(firstRoleArn, iamService);
        if (firstRole.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn + "' could not be assumed: role does not exist", null);
        }
        if (clusterAccountId != null && !ROLE_TRUST_POLICY_EVALUATOR.allowsService(firstRole.get(), caller.service())) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + firstRoleArn + "' could not be assumed: trust policy does not allow "
                            + caller.service().description(),
                    null);
        }

        Optional<String> refusedHop = chainRefusal(chain.roleArns(),
                new RoleAssumptionAuthorizer(iamService, ROLE_POLICY_EVALUATOR, ROLE_TRUST_POLICY_EVALUATOR), region);
        if (refusedHop.isPresent()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE, refusedHop.get(), null);
        }
    }

    /**
     * Returns why one of {@code roleArns}, a chain, may not assume the next, or nothing when each may, as a single role
     * may. The role the cluster itself assumes, the first, is the caller's to check. {@code region} is the one the
     * assumptions are called in, null when it is not known.
     */
    public static Optional<String> chainRefusal(List<String> roleArns, RoleAssumptionAuthorizer assumptions,
                                                String region) {
        for (int i = 0; i < roleArns.size() - 1; i++) {
            Optional<String> refusal = hopRefusal(roleArns.get(i), roleArns.get(i + 1), assumptions, region);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /** Has IAM decide the source role assuming the target one, as it decides any role a service has assume another. */
    private static Optional<String> hopRefusal(String sourceRoleArn, String targetRoleArn,
                                               RoleAssumptionAuthorizer assumptions, String region) {
        String refused = "IAM Role '" + targetRoleArn + "' could not be assumed by '" + sourceRoleArn + "': ";
        if (CHAIN.assumedInPartition()
                && !AwsArnUtils.parse(sourceRoleArn).partition().equals(AwsArnUtils.parse(targetRoleArn).partition())) {
            return Optional.of(refused + "cannot assume role across partitions");
        }
        try {
            return assumptions.refusal(sourceRoleArn, CHAIN.action(), targetRoleArn, region, Map.of())
                    .map(reason -> refused + reason);
        } catch (AwsException e) {
            return Optional.of(refused + e.getMessage());
        }
    }

    /**
     * As {@link #resolveRoleSession(String, IamService, String, List)}, for a session Floci's own backends use for S3
     * alone: floci-duck's reads and writes and the transfer's own checks. It is restricted to S3's own signature checks
     * ({@link IamService#restrictToS3Verification}), so no other verifier takes it for the role. Credentials a
     * {@code COPY} statement carries to the cluster are not of this kind.
     */
    public static RoleSession resolveBackendRoleSession(String iamRoleArn, IamService iamService,
                                                        String clusterAccountId, List<String> associatedRoleArns) {
        return resolveBackendRoleSession(iamRoleArn, iamService,
                new RedshiftRoleCaller(clusterAccountId, associatedRoleArns));
    }

    /** As {@link #resolveBackendRoleSession(String, IamService, String, List)}, for the caller given. */
    public static RoleSession resolveBackendRoleSession(String iamRoleArn, IamService iamService,
                                                        RedshiftRoleCaller caller) {
        return resolveBackendRoleSession(iamRoleArn, iamService, caller, ROLE_SESSION_TTL);
    }

    /** As {@link #resolveBackendRoleSession(String, IamService, RedshiftRoleCaller)}, living {@code sessionTtl}. */
    public static RoleSession resolveBackendRoleSession(String iamRoleArn, IamService iamService,
                                                        RedshiftRoleCaller caller, Duration sessionTtl) {
        RoleSession session = resolveRoleSession(iamRoleArn, iamService, caller, sessionTtl);
        iamService.restrictToS3Verification(session.accessKeyId());
        return session;
    }

    /**
     * Mints an ephemeral session owned by {@code accountId} for an internal DuckDB staging transfer.
     * Using a dedicated session per transfer lets IAM user keys work when auth is enforced and keeps
     * concurrent transfers from overwriting each other's scratch prefix.
     */
    static RoleSession mintStagingSession(IamService iamService, String accountId, String partition) {
        String accessKeyId = "ASIA" + randomString(UPPER_ALPHANUMERIC, 16);
        String sessionToken = randomString(SECRET_CHARACTERS, 200);
        String secretAccessKey = randomString(SECRET_CHARACTERS, 40);
        String stagingRoleArn = AwsArnUtils.Arn.global(
                partition, "iam", accountId, IamResourceType.ROLE.prefix() + "floci-internal-redshift-staging")
                .toString();
        iamService.registerSessionForAccount(accountId, accessKeyId, secretAccessKey, sessionToken,
                stagingRoleArn, Instant.now().plus(ROLE_SESSION_TTL), null);
        // floci-duck's staging writes are S3 calls alone, so no other verifier takes the session.
        iamService.restrictToS3Verification(accessKeyId);
        return new RoleSession(accessKeyId, secretAccessKey, sessionToken);
    }

    /**
     * Looks up the role {@code iamRoleArn} names, honouring its path through {@link IamService#roleArnMatches}.
     */
    public static Optional<IamRole> findRole(String iamRoleArn, IamService iamService) {
        if (iamRoleArn == null || !AwsArnUtils.isArn(iamRoleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(iamRoleArn);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith(IamResourceType.ROLE.prefix())) {
            return Optional.empty();
        }
        String roleName = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        return iamService.findRole(parsed.accountId(), roleName)
                .filter(found -> IamService.roleArnMatches(iamRoleArn, found));
    }

    /** Returns whether {@code iamRoleArn} names a role IAM knows. */
    public static boolean roleExists(String iamRoleArn, IamService iamService) {
        return findRole(iamRoleArn, iamService).isPresent();
    }

    /**
     * Accepts the keys a {@code COPY} names only when IAM knows them: the secret must match and a
     * temporary key must come with its issued token, so an expired or invented key fails here
     * instead of reading S3 anonymously. The session is not registered, so there is nothing to release.
     */
    public static RoleSession resolveKeySession(CopyStatementParser.AccessKeys keys, IamService iamService) {
        Optional<String> secret = iamService.findSecretKey(keys.accessKeyId(), keys.sessionToken());
        if (secret.isEmpty()) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3ServiceException: The AWS Access Key Id you provided does not exist in our records, "
                            + "or the session has expired", null);
        }
        boolean secretMatches = MessageDigest.isEqual(
                secret.get().getBytes(StandardCharsets.UTF_8), keys.secretAccessKey().getBytes(StandardCharsets.UTF_8));
        if (!secretMatches) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3ServiceException: The request signature we calculated does not match the signature "
                            + "you provided", null);
        }
        return new RoleSession(keys.accessKeyId(), keys.secretAccessKey(), keys.sessionToken());
    }

    /**
     * Evaluates the identity policy of whoever {@code session} belongs to: the role when COPY named
     * one, otherwise the principal behind the access key.
     */
    public static void authorizeSessionAction(S3Service s3, IamService iamService, RoleSession session,
                                              String roleArn, String action, String resourceArn) {
        authorizeSessionAction(s3, iamService, session, roleArn, action, resourceArn, Map.of());
    }

    /**
     * @param conditionContext the condition keys the request itself offers, such as {@code s3:prefix}; for an
     *                         access key the keys that say who is calling are added, so a policy that matches
     *                         on {@code aws:PrincipalArn} sees the same principal as on a signed request
     */
    public static void authorizeSessionAction(S3Service s3, IamService iamService, RoleSession session,
                                              String roleArn, String action, String resourceArn,
                                              Map<String, List<String>> conditionContext) {
        if (roleArn != null) {
            authorizeRoleAction(s3, iamService, roleArn, action, resourceArn, conditionContext);
            return;
        }
        if (!s3.checksAccess()) {
            return;
        }
        CallerContext caller = iamService.resolveCallerContext(session.accessKeyId());
        if (caller == null) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for access key '" + session.accessKeyId() + "': " + action + " on "
                            + resourceArn, null);
        }
        Map<String, List<String>> context = new HashMap<>(conditionContext);
        context.putAll(s3.principalRequestContext(action, resourceArn));
        Optional<CallerArns> callerArns = iamService.resolveCallerArns(session.accessKeyId());
        callerArns.ifPresent(arns -> arns.putPrincipalKeys(context));
        String accountId = iamService.findAccountForAccessKeyId(session.accessKeyId()).orElse(null);
        if (!allowedUnderOrganizationPolicies(s3, iamService, caller, RequestPrincipal.caller(callerArns.orElse(null)),
                accountId, action, resourceArn, context)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for access key '" + session.accessKeyId() + "': " + action + " on "
                            + resourceArn, null);
        }
    }

    /**
     * Makes {@code request}, an S3 request {@code session} was found to be allowed, in {@code account} as that
     * session, anonymously when it is null: whatever S3 asks for its caller while it serves the request, such as AWS
     * KMS for the key of an encrypted object, it then asks for the session.
     */
    public static <T> T asSession(RoleSession session, String account, Supplier<T> request) {
        return session == null ? RequestScopes.callAs(account, request)
                : RequestScopes.callAsCaller(account, null, session.accessKeyId(), session.sessionToken(), request);
    }

    public static void releaseRoleSession(RoleSession roleSession, String iamRoleArn, IamService iamService) {
        if (roleSession == null || (iamRoleArn == null && roleSession.terminalRoleArn() == null)) {
            return;
        }
        String effectiveRoleArn = roleSession.terminalRoleArn() != null
                ? roleSession.terminalRoleArn() : RoleChain.terminalRoleArn(iamRoleArn);
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(effectiveRoleArn);
        iamService.unregisterSession(parsed.accountId(), roleSession.accessKeyId());
    }

    /**
     * Evaluates the role's identity-based policy for one S3 action, skipped entirely when neither
     * {@code FLOCI_SERVICES_S3_ENFORCE_AUTH} nor IAM enforcement is on (matching the anonymous path's behavior).
     */
    public static void authorizeRoleAction(S3Service s3, IamService iamService, String roleArn,
                                    String action, String resourceArn) {
        authorizeRoleAction(s3, iamService, roleArn, action, resourceArn, Map.of());
    }

    public static void authorizeRoleAction(S3Service s3, IamService iamService, String roleArn,
                                    String action, String resourceArn, Map<String, List<String>> conditionContext) {
        if (!s3.checksAccess()) {
            return;
        }
        String effectiveRoleArn = RoleChain.terminalRoleArn(roleArn);
        CallerContext caller;
        try {
            caller = iamService.resolvePrincipalContext(effectiveRoleArn);
        } catch (AwsException e) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "IAM Role '" + effectiveRoleArn + "' could not be assumed: " + e.getMessage(), e);
        }
        String accountId = AwsArnUtils.parse(effectiveRoleArn).accountId();
        Map<String, List<String>> context = new HashMap<>(conditionContext);
        context.putAll(s3.principalRequestContext(action, resourceArn));
        new CallerArns(effectiveRoleArn, effectiveRoleArn)
                .withOrganization(iamService.organizationContextOf(accountId).orElse(null))
                .putPrincipalKeys(context);
        if (!allowedUnderOrganizationPolicies(s3, iamService, caller, RequestPrincipal.iam(effectiveRoleArn),
                accountId, action, resourceArn, context)) {
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "S3 access denied for IAM Role '" + effectiveRoleArn + "': " + action + " on " + resourceArn, null);
        }
    }

    /**
     * Identity, session and boundary policies as {@code simulatePrincipalPolicy} reads them, plus the
     * service control policies of the principal's account, which that simulation leaves out. Within the
     * bucket owner's account the bucket policy grants on its own, as the identity policies do, so it joins
     * them; across accounts the principal's own policies have to allow the call, and S3 checks the bucket
     * policy and ACLs itself afterwards. {@code context} is the one S3 evaluates the request against
     * ({@link S3Service#principalRequestContext}), with the principal's keys. An object that is data another service
     * keeps in the bucket is decided as that service's own resource ({@link S3Service#permitsHeldData}).
     */
    private static boolean allowedUnderOrganizationPolicies(S3Service s3, IamService iamService, CallerContext caller,
                                                            RequestPrincipal principal, String accountId,
                                                            String action, String resourceArn,
                                                            Map<String, List<String>> context) {
        List<List<String>> scpLevels = accountId == null ? null : iamService.effectiveScpLevels(accountId);
        CallerContext capped = scpLevels == null ? caller : caller.withScpLevels(scpLevels);
        Optional<Boolean> held = s3.permitsHeldData(capped, principal, accountId, action, resourceArn, context);
        if (held.isPresent()) {
            return held.get();
        }
        ResourcePolicyDecision bucketDecision = accountId == null ? ResourcePolicyDecision.NEUTRAL
                : s3.policyDecisionOfBucketOwnedBy(accountId, principal, action, resourceArn, context)
                        .orElse(ResourcePolicyDecision.NEUTRAL);
        return ROLE_POLICY_EVALUATOR.evaluateResolvedResourcePolicy(capped, bucketDecision,
                ResourceAccountRelationship.SAME_ACCOUNT, action, resourceArn, context)
                == IamPolicyEvaluator.Decision.ALLOW;
    }

    /**
     * Authorizes {@code s3:ListBucket} as the role's signed session: the identity policy first, then
     * the bucket policy through the signed-request path COPY uses, so a bucket-policy deny applies
     * even when the identity policy allows the action. {@code prefix} feeds the {@code s3:prefix}
     * condition key an identity policy may use to constrain the listing.
     */
    public static void authorizeRoleList(S3Service s3, IamService iamService, RoleSession roleSession,
                                         String roleArn, String bucket, String prefix) {
        authorizeRoleAction(s3, iamService, roleArn, IamAuthorizedActions.actionFor("s3", "ListObjectsV2"),
                bucketArn(roleArn, bucket), S3ConditionKeys.listing(prefix));
        try {
            s3.authorizeSignedListBucket(roleSession.accessKeyId(), roleSession.sessionToken(), bucket, prefix);
        } catch (AwsException e) {
            throw signedAccessFailure(e, "s3://" + bucket);
        }
    }

    /** {@code s3:GetObject} counterpart of {@link #authorizeRoleList}. */
    public static void authorizeRoleRead(S3Service s3, IamService iamService, RoleSession roleSession,
                                         String roleArn, String bucket, String key) {
        authorizeRoleAction(s3, iamService, roleArn, IamAuthorizedActions.actionFor("s3", "GetObject"),
                objectArn(roleArn, bucket, key));
        try {
            s3.authorizeSignedGetObject(roleSession.accessKeyId(), roleSession.sessionToken(), bucket, key);
        } catch (AwsException e) {
            throw signedAccessFailure(e, "s3://" + bucket + "/" + key);
        }
    }

    /** A bucket that does not exist is not an access denial, and reporting it as one hides the real cause. */
    private static S3CopySimulator.S3TransferException signedAccessFailure(AwsException e, String target) {
        if ("NoSuchBucket".equals(e.getErrorCode())) {
            return new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "S3 bucket does not exist for " + target, e);
        }
        return new S3CopySimulator.S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                "S3 access denied for " + target, e);
    }

    /** The bucket and object ARNs live in the role's partition: a China role authorizes China buckets. */
    public static String bucketArn(String roleArn, String bucket) {
        return S3ResourceArns.bucket(AwsArnUtils.parse(RoleChain.terminalRoleArn(roleArn)).partition(), bucket);
    }

    public static String objectArn(String roleArn, String bucket, String key) {
        return S3ResourceArns.object(AwsArnUtils.parse(RoleChain.terminalRoleArn(roleArn)).partition(), bucket, key);
    }

    private static String randomString(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }
}
