package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.LambdaExecutionBinding;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.LambdaExecutionRoleTrust;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Mints and revokes the IAM sessions used by Lambda execution environments. */
@ApplicationScoped
public class LambdaExecutionRoleCredentials {

    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARACTERS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /**
     * These values are what {@code IamEnforcementFilter} authorizes a caller against, so they are
     * minted from a CSPRNG rather than a predictable generator.
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final IamService iamService;
    private final LambdaExecutionRoleTrust executionRoleTrust;
    private final EmulatorConfig config;

    @Inject
    public LambdaExecutionRoleCredentials(IamService iamService, LambdaExecutionRoleTrust executionRoleTrust,
                                          EmulatorConfig config) {
        this.iamService = iamService;
        this.executionRoleTrust = Objects.requireNonNull(executionRoleTrust);
        this.config = Objects.requireNonNull(config);
    }

    /**
     * Account that owns a function's execution-role session. Falls back to the function ARN because
     * a published version carries no {@code accountId}: {@code publishVersion} builds the snapshot
     * field by field and leaves it null, so keying off the field alone would hand every
     * version-qualified invoke the fallback credentials and silently skip IAM enforcement while
     * {@code $LATEST} enforced it. Callers must resolve the account through here so the session is
     * unregistered under the account it was registered with.
     */
    public static String sessionAccountId(LambdaFunction function) {
        String accountId = function.getAccountId();
        if (accountId != null && !accountId.isBlank()) {
            return accountId;
        }
        return AwsArnUtils.accountOrDefault(function.getFunctionArn(), null);
    }

    /**
     * Mints a non-expiring session for a known execution role. With IAM enforcement off, unknown or
     * malformed roles retain the existing container credential fallback rather than becoming an
     * implicit deny-all caller. Under enforcement a role Lambda cannot assume for the function, one
     * IAM does not hold or whose trust policy does not admit Lambda, is refused
     * ({@link LambdaExecutionRoleTrust}), so the environment is not started rather than given that
     * fallback: the role is read again each time a session is minted.
     */
    public Optional<SessionCreds> forFunction(LambdaFunction function) {
        executionRoleTrust.requireAssumable(function.getRole(), function.getFunctionArn());
        Optional<SessionCreds> credentials = session(
                function.getRole(), sessionAccountId(function), function.getFunctionName(), null, List.of());
        if (credentials.isPresent()) {
            LambdaExecutionBinding binding = binding(function);
            if (binding != null) {
                iamService.bindLambdaExecution(sessionAccountId(function), credentials.get().accessKeyId(), binding);
            }
        }
        return credentials;
    }

    /** A session for {@code roleArn} assumed on behalf of {@code functionName} in {@code functionAccountId}. */
    public Optional<SessionCreds> forRole(String roleArn, String functionAccountId, String functionName) {
        return forRole(roleArn, functionAccountId, functionName, null, List.of());
    }

    /**
     * A session for {@code roleArn} assumed on behalf of {@code functionName} in {@code functionAccountId}, its
     * permissions scoped by the inline {@code sessionPolicy}, null for none, and the managed policies
     * {@code sessionPolicyArns} names, as an assumed role's are by those it is assumed with. No role ({@code roleArn} null or blank) is no session. With IAM enforcement off a role
     * IAM does not hold is no session either, and the workload keeps its account's fallback credentials. Under
     * enforcement those credentials read as the account's root, so a role the workload cannot have is refused with
     * an {@link IllegalArgumentException}, before any session is minted: a role of another account, as the IAM user
     * guide's "You can only use the PassRole permission to pass an IAM role to a service that shares the same AWS
     * account" has it, and a role IAM does not hold in the workload's account under the path {@code roleArn} names.
     *
     * <p>A service assumed the role for its workload, so the session verifies as every session of AssumeRole does,
     * which a function's own does not ({@link #forFunction}).
     */
    public Optional<SessionCreds> forRole(String roleArn, String functionAccountId, String functionName,
                                          String sessionPolicy, List<String> sessionPolicyArns) {
        Optional<SessionCreds> credentials = session(roleArn, functionAccountId, functionName, sessionPolicy,
                sessionPolicyArns);
        credentials.ifPresent(issued -> iamService.markAssumedForWorkload(functionAccountId, issued.accessKeyId()));
        return credentials;
    }

    private Optional<SessionCreds> session(String roleArn, String functionAccountId, String functionName,
                                           String sessionPolicy, List<String> sessionPolicyArns) {
        if (roleArn == null || roleArn.isBlank()) {
            return Optional.empty();
        }
        Optional<IamRole> role = heldRole(roleArn, functionAccountId);
        if (role.isEmpty()) {
            if (enforcementEnabled()) {
                throw new IllegalArgumentException("The role " + roleArn + " does not exist.");
            }
            return Optional.empty();
        }

        SessionCreds credentials = mint();
        String assumedRoleId = role.get().getRoleId() != null ? role.get().getRoleId() + ":" + functionName : null;
        iamService.registerLambdaExecutionRoleSession(
                functionAccountId, credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken(), roleArn, functionName, assumedRoleId, sessionPolicy,
                sessionPolicyArns);
        return Optional.of(credentials);
    }

    /** Bind before start so init-time AssumeRole can retain provenance; verification still requires running. */
    public void bindContainer(LambdaFunction function, String accessKey, String containerId) {
        LambdaExecutionBinding binding = binding(function);
        if (binding != null) {
            iamService.bindLambdaExecution(sessionAccountId(function), accessKey, binding.withContainer(containerId));
        }
    }

    public void bindStartedContainer(LambdaFunction function, String accessKey, String containerId, String startedAt) {
        LambdaExecutionBinding binding = binding(function);
        if (binding != null) {
            iamService.bindLambdaExecution(sessionAccountId(function), accessKey,
                    binding.withContainer(containerId).withStartedAt(startedAt));
        }
    }

    private static LambdaExecutionBinding binding(LambdaFunction function) {
        if (function.isHotReload() || function.getFunctionArn() == null || function.getCodeSha256() == null) {
            return null;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(function.getFunctionArn());
        return new LambdaExecutionBinding(sessionAccountId(function), arn.region(), function.getFunctionName(),
                function.getFunctionArn(), function.getVersion() == null ? "$LATEST" : function.getVersion(),
                function.getRole(), function.getCodeSha256(), function.writtenRevision(), null, null);
    }

    /**
     * A session of {@code accountId}'s root that assumes no role, as GetSessionToken mints for the root, for a
     * workload that runs with IAM enforcement off and a role IAM does not hold. It acts as the account's fallback
     * credentials do, and its own access key tells its calls apart from every other caller of the account.
     * Revoked with {@link #unregister}, or by the startup sweep when the process stopped before revoking it.
     */
    public SessionCreds forAccount(String accountId) {
        SessionCreds credentials = mint();
        iamService.registerWorkloadAccountSession(accountId, credentials.accessKeyId(),
                credentials.secretAccessKey(), credentials.sessionToken());
        return credentials;
    }

    /**
     * The role {@code roleArn} names, looked up in the account its ARN gives; empty for a value naming no role, for no
     * workload account, and for a role IAM does not hold. Under IAM enforcement the lookup is only in
     * {@code workloadAccountId}, a role of another account being refused with an {@link IllegalArgumentException},
     * and a role named under another path than its own is none.
     */
    private Optional<IamRole> heldRole(String roleArn, String workloadAccountId) {
        if (workloadAccountId == null || workloadAccountId.isBlank()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException ignored) {
            // A value that is no ARN names no role.
            return Optional.empty();
        }
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith(IamResourceType.ROLE.prefix())
                || parsed.resourceId().isBlank()) {
            return Optional.empty();
        }
        String roleAccountId = AwsArnUtils.accountOrDefault(roleArn, workloadAccountId);
        boolean enforcing = enforcementEnabled();
        if (enforcing && !workloadAccountId.equals(roleAccountId)) {
            throw new IllegalArgumentException("The role " + roleArn + " belongs to another account.");
        }
        return iamService.findRole(roleAccountId, parsed.resourceId())
                .filter(found -> !enforcing || IamService.roleArnMatches(roleArn, found));
    }

    private boolean enforcementEnabled() {
        return config.services().iam().enforcementEnabled();
    }

    private static SessionCreds mint() {
        return new SessionCreds(
                "ASIA" + random(UPPER_ALPHANUMERIC, 16),
                random(SECRET_CHARACTERS, 40),
                random(SECRET_CHARACTERS, 200));

    }

    public void unregister(String accountId, String accessKeyId) {
        iamService.unregisterSession(accountId, accessKeyId);
    }

    private static String random(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }
}
