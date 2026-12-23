package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Checks the AWS KMS requests Lambda makes for the environment variables of a function that has a customer managed
 * key: "Lambda uses your permissions to create a grant on the key", and "users without Decrypt permissions can still
 * manage functions, but they can't view environment variables". Which requests an operation makes, and the encryption
 * context they carry, come from the generated table ({@link IamAuthorizedActions#forwarded}); the key is the one
 * the function records, and the caller the signer of the request.
 *
 * <p>A response whose caller the key refuses carries {@code Environment.Error} in place of {@code Variables}, as the
 * {@code EnvironmentResponse} shape allows ("If it fails, the response contains details about the error"); a request
 * that configures a key, or changes the variables under one, the caller may not use is refused with an
 * {@code AccessDeniedException}, and one for a key that is disabled or in a state KMS does not use, or (once IAM
 * enforcement is on) held nowhere, with an {@code InvalidParameterValueException}. A function without a key of its own
 * is not checked: Lambda's default key needs no KMS permission.
 *
 * <p>An invocation asks nobody: Lambda decrypts the variables through a grant, not with the permissions of the invoker
 * or the execution role ({@link #invocationRefusal}). Every run of a function is checked with it, whatever the
 * invocation type and whoever starts it, as the variables reach the runtime only through the decryption.
 */
@ApplicationScoped
public class LambdaEnvironmentKeyAuthorizer {

    private static final String DECRYPT = "kms:Decrypt";
    private static final String ENCRYPT = "kms:Encrypt";
    private static final Set<String> CONFIGURE = Set.of("kms:CreateGrant", ENCRYPT);

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kmsService;
    private final IamEnforcementFilter iamEnforcementFilter;

    @Inject
    public LambdaEnvironmentKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kmsService,
                                          IamEnforcementFilter iamEnforcementFilter) {
        this.forwarded = forwarded;
        this.kmsService = kmsService;
        this.iamEnforcementFilter = Objects.requireNonNull(iamEnforcementFilter);
    }

    /**
     * Every code and message this class answers with, in one place, so a value measured against AWS replaces it
     * here and nowhere else.
     *
     * <p>What AWS documents: a caller without {@code kms:Decrypt} can still manage a function but "can't view
     * environment variables", and a response carries {@code Environment.Error} (an {@code ErrorCode} and a
     * {@code Message}) where the variables would be. What no public page gives is the code and message of that error
     * for a denied caller: {@link #ACCESS_DENIED} and {@link #denied} are Floci's own. The code and message of
     * {@code Environment.Error} for a key that is disabled, in a state that cannot decrypt, or missing are the 502
     * errors of {@code Invoke}, whose names and messages the Lambda API reference gives (the disabled one's longer
     * form is on the invocation troubleshooting page), used here for lack of a measured value.
     */
    static final class Wording {

        static final String ACCESS_DENIED = "AccessDeniedException";
        static final String DISABLED = "KMSDisabledException";
        static final String INVALID_STATE = "KMSInvalidStateException";
        static final String NOT_FOUND = "KMSNotFoundException";

        /** The HTTP status {@code Invoke} gives for them. */
        static final int INVOKE_STATUS = 502;

        private Wording() {
        }

        /** What the response gives a caller {@code action} on {@code key} is not allowed to. */
        static EnvironmentError denied(String action, String key) {
            return new EnvironmentError(ACCESS_DENIED, "The caller is not authorized to perform " + action
                    + " on the AWS KMS key " + key + ", which Lambda decrypts the environment variables with.");
        }

        static EnvironmentError disabled() {
            return new EnvironmentError(DISABLED, "Lambda couldn't decrypt the environment variables because the "
                    + "AWS KMS key used is disabled. Check the Lambda function's KMS key settings.");
        }

        static EnvironmentError invalidState() {
            return new EnvironmentError(INVALID_STATE, "Lambda couldn't decrypt the environment variables because "
                    + "the state of the AWS KMS key used is not valid for Decrypt. Check the function's KMS key "
                    + "settings.");
        }

        static EnvironmentError notFound() {
            return new EnvironmentError(NOT_FOUND, "Lambda couldn't decrypt the environment variables because the "
                    + "AWS KMS key was not found. Check the function's KMS key settings.");
        }

        /** What {@code Invoke} answers with for the same, as an error of HTTP status {@link #INVOKE_STATUS}. */
        static AwsException invokeError(EnvironmentError error) {
            return new AwsException(error.errorCode(), error.message(), INVOKE_STATUS);
        }

        /** What a request that configures a key refuses a caller the key does not allow with. */
        static AwsException refusedToConfigure(String message) {
            return new AwsException(ACCESS_DENIED, message, 403);
        }

        /** What a request that configures a key KMS holds nothing under is refused with. */
        static AwsException keyNotFoundToConfigure() {
            return new AwsException("InvalidParameterValueException", "Lambda was unable to use the AWS KMS key for "
                    + "the environment variables because it was not found. Check the function's KMS key settings.",
                    400);
        }

        /**
         * What a request that configures a key KMS holds disabled, or in another state that cannot be used, is refused
         * with: Lambda creates a grant on the key, which KMS refuses {@code kmsError}'s way. The words are the ones
         * Lambda is reported to use; no public page gives them, so a measured value replaces them here.
         */
        static AwsException keyUnusableToConfigure(AwsException kmsError) {
            return new AwsException("InvalidParameterValueException", "Lambda was unable to configure access to your "
                    + "environment variables because the KMS key is invalid for CreateGrant. Please check your KMS key "
                    + "settings. KMS Exception: " + kmsError.getErrorCode() + " KMS Message: " + kmsError.getMessage(),
                    400);
        }
    }

    /**
     * What a response stands in for the variables with, when they cannot be given: the code and message of
     * {@code EnvironmentError}.
     */
    public record EnvironmentError(String errorCode, String message) {
    }

    /**
     * What the caller of a request may have AWS KMS do with the key of a function's environment variables, asked by
     * {@link LambdaService} and {@link LambdaController} with the key they are about to use
     * ({@link LambdaEnvironmentKeyAuthorizer#access}).
     */
    interface EnvironmentKeyAccess {

        /**
         * Another service's use of a function, which that service has checked its own caller for or has none for:
         * the variables are not returned to anyone, and nothing is asked of a key.
         */
        EnvironmentKeyAccess UNCHECKED = new EnvironmentKeyAccess() {
            @Override
            public Optional<EnvironmentError> readRefusal(String operation, LambdaFunction fn) {
                return Optional.empty();
            }

            @Override
            public void requireConfigurable(String operation, String key, String functionArn) {
            }

            @Override
            public void requireEncryptable(String operation, String key, String functionArn) {
            }

            @Override
            public void requireDecryptable(String operation, String key, String functionArn) {
            }
        };

        /**
         * Why the variables of {@code fn} are not for the caller in the response of {@code operation}, empty when they
         * are, or the function has no key of its own.
         */
        Optional<EnvironmentError> readRefusal(String operation, LambdaFunction fn);

        /**
         * Checks the caller for {@code operation} setting {@code key} on the function {@code functionArn}.
         *
         * @throws AwsException when the caller may not use the key
         */
        void requireConfigurable(String operation, String key, String functionArn);

        /**
         * Checks the caller for {@code operation} setting variables to be kept under {@code key}.
         *
         * @throws AwsException when the caller may not have them encrypted with it
         */
        void requireEncryptable(String operation, String key, String functionArn);

        /**
         * Checks the caller for {@code operation} leaving the variables kept under {@code key} to be kept under
         * another, which takes them out of the first.
         *
         * @throws AwsException when the caller may not have them decrypted with it
         */
        void requireDecryptable(String operation, String key, String functionArn);
    }

    /** What {@code caller} may have done with the keys of the functions its request is for. */
    EnvironmentKeyAccess access(Caller caller) {
        return new CallerAccess(caller);
    }

    /**
     * The key a function records for {@code key}: the key of an alias ARN, as the alias may point at another key by
     * the time the variables are read, and {@code key} itself for one KMS holds nothing under.
     */
    String recordedKey(String key, String functionArn) {
        if (kmsService == null || key == null || key.isBlank()) {
            return key;
        }
        AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
        return kmsService.findKeyArnOfAccount(key, function.accountId(), function.region()).orElse(key);
    }

    private final class CallerAccess implements EnvironmentKeyAccess {

        private final Caller caller;

        private CallerAccess(Caller caller) {
            this.caller = caller;
        }

        /**
         * The key refuses the caller its policies do not allow {@code kms:Decrypt}, with {@link Wording#denied}. A key
         * KMS holds in a state it does not decrypt with (disabled or pending deletion) refuses everyone; a key KMS
         * holds nothing under is refused as well, once IAM enforcement is on, as the check cannot be made.
         */
        @Override
        public Optional<EnvironmentError> readRefusal(String operation, LambdaFunction fn) {
            String key = fn.getKmsKeyArn();
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            String functionArn = LambdaArnUtils.unqualifiedArn(fn.getFunctionArn());
            return switch (decide(operation, Set.of(DECRYPT), key, functionArn)) {
                case Decision.Allowed allowed -> unusable(key, functionArn);
                case Decision.Refused refused -> Optional.of(Wording.denied(DECRYPT, key));
                case Decision.NoSuchKey missing -> Optional.of(Wording.notFound());
            };
        }

        @Override
        public void requireConfigurable(String operation, String key, String functionArn) {
            requireAllowed(operation, CONFIGURE, key, functionArn);
            requireUsable(key, functionArn);
        }

        @Override
        public void requireEncryptable(String operation, String key, String functionArn) {
            requireAllowed(operation, Set.of(ENCRYPT), key, functionArn);
            requireUsable(key, functionArn);
        }

        @Override
        public void requireDecryptable(String operation, String key, String functionArn) {
            requireAllowed(operation, Set.of(DECRYPT), key, functionArn);
        }

        private void requireAllowed(String operation, Set<String> actions, String key, String functionArn) {
            switch (decide(operation, actions, key, functionArn)) {
                case Decision.Allowed allowed -> { }
                case Decision.Refused refused -> throw Wording.refusedToConfigure(refused.message());
                case Decision.NoSuchKey missing -> throw Wording.keyNotFoundToConfigure();
            }
        }

        /**
         * A key KMS holds disabled or in another state it does not use is refused to everyone, as Lambda cannot create
         * its grant on it, whatever the policies allow. A key held nowhere has been refused by the check, once IAM
         * enforcement is on.
         */
        private void requireUsable(String key, String functionArn) {
            if (kmsService == null) {
                return;
            }
            keyRefusal(key, functionArn).filter(refusal -> refusal.keyState() != null).ifPresent(refusal -> {
                throw Wording.keyUnusableToConfigure(refusal.error());
            });
        }

        private Decision decide(String operation, Set<String> actions, String key, String functionArn) {
            return forwarded.decide(caller, uses(operation, actions), key, functionArn);
        }
    }

    /**
     * Why Lambda cannot decrypt the environment variables of {@code fn} to run it, as the 502 error of {@code Invoke}:
     * the key is disabled or in a state that cannot decrypt, or, with IAM enforcement on as for the checks above,
     * missing. Neither the invoker nor the execution role is asked: Lambda decrypts through a grant it holds on the
     * key, which Floci does not create, so a revoked grant, or a key that denies Lambda, is not modelled. Empty for a
     * function without a key of its own, whose AWS managed key needs no KMS permission.
     */
    public Optional<AwsException> invocationRefusal(LambdaFunction fn) {
        String key = fn.getKmsKeyArn();
        if (key == null || key.isBlank() || kmsService == null) {
            return Optional.empty();
        }
        return keyRefusal(key, LambdaArnUtils.unqualifiedArn(fn.getFunctionArn()))
                .map(refusal -> refusal.keyState() != null ? stateError(refusal.keyState()) : Wording.notFound())
                .map(Wording::invokeError);
    }

    /** The key's own refusal, which holds for every caller: its state, or (when the check runs) no key at all. */
    private Optional<KeyRefusal> keyRefusal(String key, String functionArn) {
        AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
        return kmsService.dataKeyRefusal(key, function.accountId(), function.region()).filter(refusal ->
                refusal.keyState() != null || missingWhileChecking(refusal));
    }

    private boolean missingWhileChecking(KeyRefusal refusal) {
        return "NotFoundException".equals(refusal.error().getErrorCode())
                && iamEnforcementFilter.enforces();
    }

    private Optional<EnvironmentError> unusable(String key, String functionArn) {
        if (kmsService == null) {
            return Optional.empty();
        }
        // Held nowhere: with IAM enforcement on, the check has said so already.
        return keyRefusal(key, functionArn).filter(refusal -> refusal.keyState() != null)
                .map(refusal -> stateError(refusal.keyState()));
    }

    private static EnvironmentError stateError(String keyState) {
        return "Disabled".equals(keyState) ? Wording.disabled() : Wording.invalidState();
    }

    /** What {@code operation} asks of KMS among {@code actions}; a table giving it none would leave it unchecked. */
    private static List<Forwarded> uses(String operation, Set<String> actions) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded("lambda:" + operation).stream()
                .filter(use -> actions.contains(use.action()))
                .toList();
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }
}
