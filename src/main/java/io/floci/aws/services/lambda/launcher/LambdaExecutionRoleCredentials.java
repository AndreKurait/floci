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
    // null in unit tests, which check no execution role's trust policy
    private final LambdaExecutionRoleTrust executionRoleTrust;
    // null in unit tests that run without IAM enforcement
    private final EmulatorConfig config;

    public LambdaExecutionRoleCredentials(IamService iamService) {
        this(iamService, null, null);
    }

    public LambdaExecutionRoleCredentials(IamService iamService, LambdaExecutionRoleTrust executionRoleTrust) {
        this(iamService, executionRoleTrust, null);
    }

    @Inject
    public LambdaExecutionRoleCredentials(IamService iamService, LambdaExecutionRoleTrust executionRoleTrust,
                                          EmulatorConfig config) {
        this.iamService = iamService;
        this.executionRoleTrust = executionRoleTrust;
        this.config = config;
    }

    /**
     * Account that owns a function's execution-role session. Falls back to the function ARN because
     * a published version carries no {@code accountId}: {@code publishVersion} builds the snapshot
     * field by field and leaves it null, so keying off the field alone would hand every
     * version-qualified invoke the placeholder credentials and silently skip IAM enforcement while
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
        if (executionRoleTrust != null) {
            executionRoleTrust.requireAssumable(function.getRole(), function.getFunctionArn());
        }
        Optional<SessionCreds> credentials = forRole(
                function.getRole(), sessionAccountId(function), function.getFunctionName());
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
        return forRole(roleArn, functionAccountId, functionName, null);
    }

    /**
     * A session for {@code roleArn} assumed on behalf of {@code functionName} in {@code functionAccountId}, its
     * permissions scoped by the inline {@code sessionPolicy} as an assumed role's are by the one it is assumed with;
     * none where it is null. Under IAM enforcement a role of another account is refused with an
     * {@link IllegalArgumentException}, before any session is minted, rather than answered with no session, which
     * would leave the workload its account's fallback credentials: the IAM user guide's "You can only use the
     * PassRole permission to pass an IAM role to a service that shares the same AWS account".
     */
    public Optional<SessionCreds> forRole(String roleArn, String functionAccountId, String functionName,
                                          String sessionPolicy) {
        if (roleArn == null || roleArn.isBlank()
                || functionAccountId == null || functionAccountId.isBlank()) {
            return Optional.empty();
        }

        String roleName;
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
            if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith(IamResourceType.ROLE.prefix())) {
                return Optional.empty();
            }
            roleName = parsed.resourceId();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (roleName.isBlank()) {
            return Optional.empty();
        }

        String roleAccountId = AwsArnUtils.accountOrDefault(roleArn, functionAccountId);
        if (enforcementEnabled() && !functionAccountId.equals(roleAccountId)) {
            throw new IllegalArgumentException("The role " + roleArn + " belongs to another account.");
        }
        Optional<IamRole> role = iamService.findRole(roleAccountId, roleName);
        if (role.isEmpty()) {
            return Optional.empty();
        }

        SessionCreds credentials = mint();
        String assumedRoleId = role.get().getRoleId() != null ? role.get().getRoleId() + ":" + functionName : null;
        iamService.registerLambdaExecutionRoleSession(
                functionAccountId, credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken(), roleArn, functionName, assumedRoleId, sessionPolicy);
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
                function.getRole(), function.getCodeSha256(), function.getRevisionId(), null, null);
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

    private boolean enforcementEnabled() {
        return config != null && config.services().iam().enforcementEnabled();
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
