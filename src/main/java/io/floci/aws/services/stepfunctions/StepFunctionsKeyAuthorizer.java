package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks the requests made to KMS for data encrypted with a customer managed key: those Step Functions makes as the
 * caller of an operation, and those an execution's role makes. "When an IAM role or user calls the Step Functions API,
 * the Step Functions service calls AWS KMS on behalf of the API caller. In this case, you must grant AWS KMS
 * permission to the API caller. When an execution role calls AWS KMS directly, you must grant AWS KMS permissions on
 * the execution role." Which actions an operation or an execution needs, what leaves them out and the encryption
 * context they carry come from the generated table ({@link IamAuthorizedActions#forwarded},
 * {@link IamAuthorizedActions#executionRole}); only the key is Step Functions' to name. A key KMS refuses such a
 * request on whoever asks refuses the operation with IAM enforcement on or off ({@link #requireUsable}).
 */
@ApplicationScoped
public class StepFunctionsKeyAuthorizer {

    private static final int KMS_REFUSAL_STATUS = 400;
    /** The operations that set a key, whose model gives them {@code InvalidEncryptionConfiguration} for a bad one. */
    private static final Set<String> CONFIGURING = Set.of("CreateStateMachine", "UpdateStateMachine", "CreateActivity");
    /** What AWS puts before the reason a role cannot be assumed, as its evaluation suite records it. */
    private static final String ASSUME_ROLE_FAILED =
            "com.amazonaws.sfn.invoker.sts.AssumeRoleFailedCacheableException: ";
    private static final Pattern WORD_START = Pattern.compile("(?<=[a-z])(?=[A-Z])");

    private final IamEnforcementFilter iamEnforcementFilter;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final KmsService kms;
    private final LambdaTaskAuthorizer executionRoles;

    @Inject
    public StepFunctionsKeyAuthorizer(IamEnforcementFilter iamEnforcementFilter,
                                      RoleResourceAccessAuthorizer roleAccess, KmsService kms,
                                      LambdaTaskAuthorizer executionRoles) {
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.roleAccess = roleAccess;
        this.kms = kms;
        this.executionRoles = executionRoles;
    }

    /** What an execution's role uses a key for, named as the guide names the kind of workflow or task. */
    enum RoleUse {
        STANDARD("Standard"),
        ASYNCHRONOUS_EXPRESS("Asynchronous Express"),
        SYNCHRONOUS_EXPRESS("Synchronous Express"),
        ACTIVITY_TASK("Activity Task");

        private final String kind;

        RoleUse(String kind) {
            this.kind = kind;
        }

        String kind() {
            return kind;
        }
    }

    /**
     * Checks the caller {@code authorization} names for what {@code operation} needs on {@code key}, in the order the
     * table gives it, then the key itself ({@link #requireUsable}) where the operation has KMS make a request. A key
     * named by its id or an alias is read in the account and Region of the state machine or activity it encrypts. A
     * request naming no credential has only the key checked.
     *
     * @throws AwsException {@code KmsAccessDeniedException} with KMS's message when the caller's policies or the key's
     *         refuse one of the actions
     */
    void authorize(String operation, JsonNode request, String authorization, EncryptionKey key) {
        authorizeCaller(operation, request, key, authorization == null ? null
                : (use, resource, kmsRequest) -> iamEnforcementFilter.forwardedRefusal(authorization, use,
                        key.keyId(), resource.accountId(), resource.region(), kmsRequest));
    }

    /**
     * As {@link #authorize}, for a caller no request is signed by: the role {@code roleArn}, which another service
     * calls {@code operation} as, such as an API Gateway integration's credentials or the role of a task.
     *
     * @throws AwsException {@code KmsAccessDeniedException} with KMS's message when the role's policies or the key's
     *         refuse one of the actions, or the role does not exist
     */
    void authorizeCallingRole(String operation, JsonNode request, String roleArn, EncryptionKey key) {
        authorizeCaller(operation, request, key, (use, resource, kmsRequest) -> roleAccess.forwardedRefusal(
                roleArn, use, key.keyId(), resource.accountId(), resource.region(), kmsRequest));
    }

    /** {@code decision} is null for a caller with no credential, whose access is not decided. */
    private void authorizeCaller(String operation, JsonNode request, EncryptionKey key, CallerDecision decision) {
        List<IamAuthorizedActions.Forwarded> made = IamAuthorizedActions.forwarded("states:" + operation).stream()
                .filter(use -> use.madeFor(request))
                .toList();
        if (made.isEmpty()) {
            return;
        }
        if (decision != null && iamEnforcementFilter.enforces()) {
            AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
            for (IamAuthorizedActions.Forwarded use : made) {
                decision.refusal(use, resource, use.request(key.resourceArn(), Map.of())).ifPresent(refusal -> {
                    throw refused(refusal);
                });
            }
        }
        requireUsable(operation, key);
    }

    /**
     * Refuses {@code operation} on data encrypted with {@code key} when KMS refuses the requests it makes for the key
     * itself, whoever makes them and with IAM enforcement on or off: a key KMS holds nothing under, or one that is not
     * a symmetric encryption key or not enabled ({@link KmsService#dataKeyRefusal}). The guide: "If a AWS KMS key is
     * disabled in AWS KMS, any related running executions will fail. New executions cannot be started. You can no
     * longer decrypt the data encrypted under that disabled AWS KMS key until it is re-enabled."
     *
     * @throws AwsException with KMS's message: {@code InvalidEncryptionConfiguration} for an operation that sets the
     *         key, which the model gives for "the KMS key is not symmetric or inactive"; else
     *         {@code KmsInvalidStateException}, "the KMS key is not in valid state, for example: Disabled or Deleted",
     *         with the key's {@code kmsKeyState} where KMS holds the key
     */
    void requireUsable(String operation, EncryptionKey key) {
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        kms.dataKeyRefusal(key.keyId(), resource.accountId(), resource.region()).ifPresent(refusal -> {
            AwsException error = refusal.error();
            String message = AwsErrorMessages.relayed(error.getMessage(), "Kms", error.getHttpStatus());
            if (CONFIGURING.contains(operation)) {
                throw new AwsException("InvalidEncryptionConfiguration", message, 400);
            }
            throw new AwsException("KmsInvalidStateException", message, 400, refusal.keyState() == null ? null
                    : Map.of("kmsKeyState", modelledState(refusal.keyState())));
        });
    }

    /**
     * KMS's {@code PendingDeletion} as Step Functions' model spells it, {@code PENDING_DELETION}. The model has no
     * {@code PendingReplicaDeletion}, so that is {@code PENDING_DELETION} too.
     */
    private static String modelledState(String keyState) {
        String modelled = WORD_START.matcher(keyState).replaceAll("_").toUpperCase(Locale.ROOT);
        return "PENDING_REPLICA_DELETION".equals(modelled) ? "PENDING_DELETION" : modelled;
    }

    /** Why a caller may not have one of the requests it needs made to KMS, or nothing. */
    @FunctionalInterface
    private interface CallerDecision {
        Optional<String> refusal(IamAuthorizedActions.Forwarded use, AwsArnUtils.Arn resource, ObjectNode kmsRequest);
    }

    /**
     * Checks the execution role {@code roleArn} for what {@code use} needs on {@code key}, in the order the table gives
     * it. The role is the one making the requests, whoever started the execution, so Step Functions has to be able to
     * assume it for the state machine first.
     *
     * @throws AwsException {@code KmsAccessDeniedException}, with KMS's message when the role's policies or the key's
     *         refuse one of the actions, or with the reason Step Functions cannot assume the role
     */
    void authorizeRole(String roleArn, String stateMachineArn, RoleUse use, EncryptionKey key) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        executionRoles.assumptionRefusal(roleArn, stateMachineArn).ifPresent(refusal -> {
            throw new AwsException("KmsAccessDeniedException", ASSUME_ROLE_FAILED + refusal, KMS_REFUSAL_STATUS);
        });
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        List<IamAuthorizedActions.RoleAction> actions = IamAuthorizedActions.executionRole("states", use.kind());
        if (actions.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + use.kind());
        }
        for (IamAuthorizedActions.RoleAction needed : actions) {
            roleAccess.namedResourceRefusal(roleArn, needed.action(), needed.type(), key.keyId(), resource.accountId(),
                    resource.region(), kmsRequest(needed.context(), key)).ifPresent(refusal -> {
                        throw refused(refusal);
                    });
        }
    }

    /**
     * Returns why the execution role {@code roleArn} may not have the data key that the log events of an execution
     * encrypted with {@code key} are encrypted with on their way to CloudWatch Logs, or nothing when it may. The
     * guide: "If you enable state machine encryption with a AWS KMS key, and your state machine has CloudWatch Logs
     * integration enabled, the state machine's execution role needs the following policy". That policy allows
     * {@code kms:GenerateDataKey} on the key where {@code kms:EncryptionContext:SourceArn} is
     * {@code arn:aws:logs:us-east-1:123456789012:*}, which is therefore the context the request carries.
     */
    Optional<String> logEncryptionRefusal(String roleArn, EncryptionKey key) {
        if (!iamEnforcementFilter.enforces()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(key.resourceArn());
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.putObject("EncryptionContext").put("SourceArn",
                AwsArnUtils.Arn.of("logs", resource.region(), resource.accountId(), "*").toString());
        return roleAccess.namedResourceRefusal(roleArn, "kms:GenerateDataKey", "key", key.keyId(),
                resource.accountId(), resource.region(), request);
    }

    private static AwsException refused(String refusal) {
        return new AwsException("KmsAccessDeniedException",
                AwsErrorMessages.relayed(refusal, "Kms", KMS_REFUSAL_STATUS), KMS_REFUSAL_STATUS);
    }

    /** The body of the request sent to KMS: its encryption context; null where the table gives none. */
    private static ObjectNode kmsRequest(IamAuthorizedActions.ForwardedContext context, EncryptionKey key) {
        return context == null ? null : context.request(key.resourceArn());
    }
}
