package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import io.floci.aws.services.scheduler.model.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The customer managed key a schedule names for its payload. Scheduler looks at the key and generates a data key with
 * it as the caller who creates or updates the schedule, and decrypts as the caller who reads it
 * (https://docs.aws.amazon.com/scheduler/latest/UserGuide/encryption-rest.html); a delivery decrypts as the execution
 * role ({@link SchedulerExecutionRole#payloadRefusal}). Which operation makes which requests, and that they carry the
 * schedule's ARN as the encryption context, comes from the generated table ({@link IamAuthorizedActions#forwarded}).
 *
 * <p>The refusals are those AWS's evaluation suite records for CreateSchedule, UpdateSchedule and GetSchedule: one
 * text for a key that does not exist and one the caller may not use, which doesn't tell the caller which it is.
 */
@ApplicationScoped
public class ScheduleKeys {

    private static final Logger LOG = Logger.getLogger(ScheduleKeys.class);

    static final String CREATE = "scheduler:CreateSchedule";
    static final String UPDATE = "scheduler:UpdateSchedule";
    private static final String READ = "scheduler:GetSchedule";

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public ScheduleKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /**
     * Checks that {@code caller} may have Scheduler encrypt the payload of {@code schedule}, which names a key, for
     * {@code operation}, and then the key itself: a symmetric encryption key of the schedule's Region that is enabled.
     * The key is checked with IAM enforcement off too, as AWS KMS refuses it whoever asks.
     *
     * @throws AwsException {@code ValidationException} where one of them does not hold
     */
    void requireEncryption(String operation, Schedule schedule, Caller caller) {
        authorize(operation, schedule, caller);
        String key = schedule.getKmsKeyArn();
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        // AWS KMS serves the keys of its own Region alone, and Scheduler asks the one of the schedule's.
        if (!owner.region().equals(AwsArnUtils.parse(key).region())) {
            throw inaccessible(key);
        }
        kms.dataKeyRefusal(key, owner.accountId(), owner.region()).ifPresent(refusal -> {
            throw unusable(key, refusal);
        });
    }

    /**
     * Checks that {@code caller} may have Scheduler decrypt the payload of {@code schedule}, which names a key, to read
     * it, and that the key is enabled where AWS KMS holds it. A schedule stored before its key was checked can name one
     * AWS KMS does not hold: it stays readable with IAM enforcement off.
     *
     * @throws AwsException {@code ValidationException} where one of them does not hold
     */
    void requireDecryption(Schedule schedule, Caller caller) {
        authorize(READ, schedule, caller);
        String key = schedule.getKmsKeyArn();
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        kms.dataKeyRefusal(key, owner.accountId(), owner.region()).filter(refusal -> refusal.keyState() != null)
                .ifPresent(refusal -> {
                    throw unusable(key, refusal);
                });
    }

    /** The request to AWS KMS that decrypts a schedule's payload. */
    static Forwarded decryption() {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(READ);
        if (uses.size() != 1) {
            throw new IllegalStateException("The generated IAM table gives " + READ + " " + uses.size()
                    + " requests to AWS KMS, not one");
        }
        return uses.getFirst();
    }

    private void authorize(String operation, Schedule schedule, Caller caller) {
        try {
            requests.authorize(operation, caller, schedule.getKmsKeyArn(), schedule.getArn(), Map.of(),
                    UnaryOperator.identity());
        } catch (AwsException refused) {
            LOG.debugv("{0} of {1} is refused its KMS key: {2}", operation, schedule.getArn(), refused.getMessage());
            throw inaccessible(schedule.getKmsKeyArn());
        }
    }

    private static AwsException unusable(String key, KeyRefusal refusal) {
        return switch (refusal.error().getErrorCode()) {
            case "DisabledException" -> validation("The KMS key " + key + " that you provided is disabled.");
            // AWS words a key for message authentication codes the same way.
            case "InvalidKeyUsageException" -> validation("The KMS key " + key + " you provided is an asymmetric key. "
                    + "EventBridge Scheduler requires symmetric keys to encrypt and decrypt your data at rest.");
            default -> inaccessible(key);
        };
    }

    private static AwsException inaccessible(String key) {
        return validation("Unable to access the KMS key " + key + ". Check that the key exists, and that the IAM "
                + "principal you use to call EventBridge Scheduler has permission to access the key, then try again.");
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
