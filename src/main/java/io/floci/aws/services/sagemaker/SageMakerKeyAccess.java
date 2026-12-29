package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * Whether whoever makes a SageMaker domain, an endpoint or a training job may have its volumes encrypted with the AWS
 * KMS key the request, or the endpoint configuration it names, gives. With IAM enforcement on they need what the
 * developer guide's <a href="https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html">API
 * permissions reference</a> lists for the operation, by the generated table ({@link IamAuthorizedActions#forwarded}).
 * With it off nothing is asked of them. A domain and an endpoint then take any key, as no AWS source says what
 * SageMaker answers for one it can't use; for a training job the guide says it ({@link #ofTrainingJob}). A notebook
 * instance's key is {@link SageMakerNotebookAccess}'s.
 */
@ApplicationScoped
public class SageMakerKeyAccess {

    private static final Logger LOG = Logger.getLogger(SageMakerKeyAccess.class);
    private static final String ACCESS_DENIED = "AccessDeniedException";

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;
    private final ServiceRoleAuthorizer roles;

    @Inject
    public SageMakerKeyAccess(EmulatorConfig config, CallerKeyRequests requests, ServiceRoleAuthorizer roles) {
        this.config = config;
        this.requests = requests;
        this.roles = roles;
    }

    /** What an operation asks before it has anything encrypted with a key. */
    @FunctionalInterface
    public interface KeyUse {

        /** For what puts back what it found, and has nobody to ask. */
        KeyUse UNASKED = (holderArn, key) -> { };

        /**
         * Refuses the use of {@code key}, by its ID, its ARN or an alias, for {@code holderArn}.
         *
         * @throws AwsException {@code AccessDeniedException}, or {@code ValidationException} for a key that cannot be
         *         used
         */
        void require(String holderArn, String key);

        /** As {@link #require}, where {@code key} may name none. */
        default void requireNamed(String holderArn, String key) {
            if (key != null && !key.isBlank()) {
                require(holderArn, key);
            }
        }
    }

    /**
     * The use {@code operation} makes of a key as its {@code caller}.
     *
     * @param operation {@code CreateDomain}, {@code CreateEndpoint} or {@code UpdateEndpoint}
     */
    public KeyUse by(Caller caller, String operation) {
        return (holderArn, key) -> {
            if (config.services().iam().enforcementEnabled()) {
                require(operation, caller, holderArn, key);
            }
        };
    }

    /** Why a training job cannot have its volume encrypted with a key once it starts. */
    @FunctionalInterface
    public interface VolumeKey {

        /** The {@code FailureReason} of the job {@code jobArn} names for {@code key}, its ID or ARN; none if it can. */
        Optional<String> failure(String jobArn, String key);
    }

    /**
     * What the start of a training job makes of the key of its volume. The
     * <a href="https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training-permissions.html">guide</a>
     * has SageMaker create the grant for it "directly with the execution role", {@code roleArn}, and "if the execution
     * role lacks permission, SageMaker AI tries again with the credentials of the principal that called
     * CreateTrainingJob", the {@code caller}. The <a
     * href="https://docs.aws.amazon.com/sagemaker/latest/dg/encryption-at-rest-training-troubleshoot.html">reasons</a>
     * are those the guide lists for a job whose request was accepted: "It doesn't check the key policy or key state at
     * that time". With IAM enforcement off only the key itself is looked at.
     */
    public VolumeKey ofTrainingJob(Caller caller, String roleArn) {
        return (jobArn, key) -> {
            Optional<AwsException> refusal = Optional.empty();
            if (mayAssume(roleArn, jobArn)) {
                refusal = refusal(IamAuthorizedActions.roleKey("sagemaker:"
                        + SageMakerResourceType.TRAINING_JOB.stem()), Caller.directRole(roleArn), jobArn, key);
                if (refusal.isEmpty()) {
                    return Optional.empty();
                }
            }
            if (refusal.isEmpty() || ACCESS_DENIED.equals(refusal.get().getErrorCode())) {
                refusal = refusal(IamAuthorizedActions.forwarded("sagemaker:CreateTrainingJob"), caller, jobArn, key);
            }
            refusal.ifPresent(error -> LOG.debugv("The key {0} of {1} cannot be used: {2}", key, jobArn,
                    error.getMessage()));
            return refusal.map(error -> failureReason(error, key));
        };
    }

    /** Whether the job has a role whose credentials SageMaker can get. */
    private boolean mayAssume(String roleArn, String jobArn) {
        return roleArn != null && !roleArn.isBlank() && roles.refusal(roleArn, AwsArnUtils.parse(jobArn).accountId(),
                ServicePrincipals.of("sagemaker"), jobArn, List.of()).isEmpty();
    }

    private Optional<AwsException> refusal(List<Forwarded> uses, Caller caller, String jobArn, String key) {
        try {
            requests.requireDataKey(uses, caller, key, jobArn);
            return Optional.empty();
        } catch (AwsException error) {
            return Optional.of(error);
        }
    }

    /** The guide's words for {@code error}; it has none for an asymmetric key, which gets those of AWS KMS. */
    private static String failureReason(AwsException error, String key) {
        return switch (error.getErrorCode()) {
            case ACCESS_DENIED -> "Access denied to KMS Key";
            case "NotFoundException" -> "KMS Key not found";
            case "DisabledException", "KMSInvalidStateException" ->
                    "Unable to use KMS key " + key + ", please check KMS key state";
            default -> "Unable to use KMS key " + key + ": " + error.getMessage();
        };
    }

    private void require(String operation, Caller caller, String holderArn, String key) {
        try {
            requests.requireKey("sagemaker:" + operation, caller, key, holderArn);
        } catch (AwsException refusal) {
            throw ACCESS_DENIED.equals(refusal.getErrorCode()) ? refusal
                    : SageMakerService.validation(refusal.getMessage());
        }
    }
}
