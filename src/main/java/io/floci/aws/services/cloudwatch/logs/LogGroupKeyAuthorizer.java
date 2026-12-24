package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;

/**
 * Checks the AWS KMS permissions a log group's customer managed key needs, as the CloudWatch Logs user guide's page on
 * encrypting log data gives them: the caller's, for associating the key and for reading and writing what it encrypts,
 * and CloudWatch Logs' own as a service principal, which only the key policy gives ("CloudWatch Logs must have
 * permissions for the KMS key whenever encrypted data is requested"). Both come from the generated table
 * ({@link IamAuthorizedActions#forwarded}, {@link IamAuthorizedActions#grantedTo}), each request on the log group's
 * data carrying the log group's ARN as its encryption context.
 *
 * <p>The page gives one set of permissions for reading and writing and does not say which operation needs which. A read
 * needs {@code kms:Decrypt}, the one CloudWatch Logs reads with. A write is refused where the caller is allowed none of
 * the set, which refuses it whichever CloudWatch Logs asks for.
 *
 * <p>The key of a log anomaly detector is checked where it is given ({@link #requireAssignable}).
 *
 * <p>A key KMS does not hold or no longer uses refuses an association or a read with IAM enforcement on or off.
 */
@ApplicationScoped
public class LogGroupKeyAuthorizer {

    private static final String SERVICE = "logs";
    private static final String READ = "GetLogEvents";
    private static final String WRITE = "PutLogEvents";
    private static final String KEY_NOT_FOUND = "NotFoundException";

    private final ForwardedRequestAuthorizer forwarded;
    private final KmsService kms;

    @Inject
    public LogGroupKeyAuthorizer(ForwardedRequestAuthorizer forwarded, KmsService kms) {
        this.forwarded = forwarded;
        this.kms = kms;
    }

    /**
     * The ARN of the key {@code key} names for the log group {@code logGroupArn}, once {@code caller} may have
     * {@code operation} associate it: the caller may describe it, KMS encrypts with it, and its policy lets CloudWatch
     * Logs do so for the log group. A key ID or an alias is read in the log group's account and Region.
     *
     * @throws AwsException {@code AccessDeniedException} when a policy refuses the caller or CloudWatch Logs,
     *         {@code InvalidParameterException} for a key the Region does not have, that is not enabled, or that is not
     *         a symmetric encryption key
     */
    String requireAssociable(Caller caller, String operation, String key, String logGroupArn) {
        AwsArnUtils.Arn group = AwsArnUtils.parse(logGroupArn);
        if (AwsArnUtils.isArnFor(key, "kms") && !group.region().equals(AwsArnUtils.parse(key).region())) {
            throw unusable();
        }
        requireAllowed(forwarded.decide(caller, uses(operation), key, logGroupArn), unusable());
        return requireUsable(key, logGroupArn);
    }

    /**
     * The ARN of the key a CloudFormation template gives the log group {@code logGroupArn} as {@code key}, once KMS
     * encrypts with it and its policy lets CloudWatch Logs do so for the log group. A stack's caller is checked for none
     * of the requests its resources make. A key the log group has already, {@code current}, null for none, is not
     * associated again.
     *
     * @throws AwsException as {@link #requireAssociable} does, but for the caller
     */
    public String requireDeclared(String key, String current, String logGroupArn) {
        AwsArnUtils.Arn group = AwsArnUtils.parse(logGroupArn);
        if (AwsArnUtils.isArnFor(key, "kms") && !group.region().equals(AwsArnUtils.parse(key).region())) {
            throw unusable();
        }
        return current != null && kms.findKeyArnOfAccount(key, group.accountId(), group.region())
                .filter(current::equals).isPresent() ? current : requireUsable(key, logGroupArn);
    }

    private String requireUsable(String key, String logGroupArn) {
        AwsArnUtils.Arn group = AwsArnUtils.parse(logGroupArn);
        if (kms.dataKeyRefusal(key, group.accountId(), group.region()).isPresent()) {
            throw unusable();
        }
        String arn = kms.findKeyArnOfAccount(key, group.accountId(), group.region())
                .orElseThrow(LogGroupKeyAuthorizer::unusable);
        List<String> granted = IamAuthorizedActions.grantedTo(SERVICE, "kms");
        List<String> read = uses(READ).stream().map(IamAuthorizedActions.Forwarded::action).toList();
        if (uses(WRITE).stream().noneMatch(use -> granted.contains(use.action()) && !read.contains(use.action())
                && serviceMay(use, arn, logGroupArn))) {
            refuse("The specified KMS key does not exist or is not allowed to be used with LogGroup '" + logGroupArn
                    + "'");
        }
        return arn;
    }

    /**
     * Checks {@code caller} and CloudWatch Logs for {@code operation} reading events of {@code logGroupArn} encrypted
     * with {@code keys}, each named as the log group stored it.
     *
     * @throws AwsException {@code AccessDeniedException} when a policy refuses either on one of the keys,
     *         {@code InvalidParameterException} when KMS no longer decrypts with one
     */
    void requireReadable(Caller caller, String operation, Collection<String> keys, String logGroupArn) {
        AwsArnUtils.Arn group = AwsArnUtils.parse(logGroupArn);
        List<IamAuthorizedActions.Forwarded> uses = uses(operation);
        for (String key : keys) {
            requireAllowed(forwarded.decide(caller, uses, key, logGroupArn), unreadable());
            kms.dataKeyRefusal(key, group.accountId(), group.region())
                    .filter(refusal -> refusal.keyState() != null
                            || KEY_NOT_FOUND.equals(refusal.error().getErrorCode()))
                    .ifPresent(refusal -> {
                        throw unreadable();
                    });
            String arn = kms.findKeyArnOfAccount(key, group.accountId(), group.region()).orElse(key);
            if (!uses.stream().allMatch(use -> serviceMay(use, arn, logGroupArn))) {
                refuse("CloudWatch Logs is not allowed to use the KMS key " + arn + " with LogGroup '" + logGroupArn
                        + "'");
            }
        }
    }

    /**
     * Checks {@code caller} for storing events in {@code logGroupArn}, encrypted with {@code key}; null is CloudWatch
     * Logs' own encryption, which needs nothing.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller is allowed none of the requests a write may
     *         have CloudWatch Logs make, {@code InvalidParameterException} when KMS no longer has the key
     */
    void requireWritable(Caller caller, String key, String logGroupArn) {
        if (key == null) {
            return;
        }
        String refusal = null;
        for (IamAuthorizedActions.Forwarded use : uses(WRITE)) {
            switch (forwarded.decide(caller, List.of(use), key, logGroupArn)) {
                case Decision.Allowed allowed -> {
                    return;
                }
                case Decision.Refused refused -> refusal = refused.message();
                case Decision.NoSuchKey missing -> throw unusable();
            }
        }
        refuse(refusal);
    }

    /** Whether the key's policy lets the CloudWatch Logs service principal make {@code use} for the log group. */
    private boolean serviceMay(IamAuthorizedActions.Forwarded use, String keyArn, String logGroupArn) {
        return forwarded.decide(Caller.service(SERVICE, null, null), List.of(use), keyArn, logGroupArn)
                instanceof Decision.Allowed;
    }

    private static void requireAllowed(Decision decision, AwsException noSuchKey) {
        switch (decision) {
            case Decision.Allowed allowed -> {
            }
            case Decision.Refused refused -> refuse(refused.message());
            case Decision.NoSuchKey missing -> throw noSuchKey;
        }
    }

    /**
     * The key {@code key}, once both {@code caller} and CloudWatch Logs may use it for the log anomaly detector
     * {@code detectorArn}, whose ARN takes the place a log group's has in the encryption context. The guide's key
     * policy for a detector gives CloudWatch Logs the same actions, for requests with the detector as their source:
     * <a href="https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/LogsAnomalyDetection-KMS.html">Encrypt an
     * anomaly detector</a>.
     *
     * @param key the ARN of a key
     * @throws AwsException as {@link #requireAssociable} does
     */
    String requireAssignable(Caller caller, String key, String detectorArn) {
        AwsArnUtils.Arn detector = AwsArnUtils.parse(detectorArn);
        if (!detector.region().equals(AwsArnUtils.parse(key).region())) {
            throw unusable();
        }
        List<IamAuthorizedActions.Forwarded> uses = uses("CreateLogAnomalyDetector");
        requireAllowed(forwarded.decide(caller, uses, key, detectorArn), unusable());
        if (kms.dataKeyRefusal(key, detector.accountId(), detector.region()).isPresent()) {
            throw unusable();
        }
        requireAllowed(forwarded.decide(Caller.service(SERVICE, detectorArn, detector.accountId()), uses, key,
                detectorArn), unusable());
        return key;
    }

    /** What {@code operation} asks of KMS; a table giving one of these operations nothing would leave it unchecked. */
    private static List<IamAuthorizedActions.Forwarded> uses(String operation) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded(SERVICE + ":" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }

    private static void refuse(String message) {
        throw new AwsException("AccessDeniedException", message, 400);
    }

    /** "If ... the KMS key does not exist or ... is disabled, you receive an InvalidParameterException error." */
    private static AwsException unusable() {
        return new AwsException("InvalidParameterException",
                "The specified KMS key does not exist, is disabled or is not a symmetric encryption key.", 400);
    }

    private static AwsException unreadable() {
        return new AwsException("InvalidParameterException",
                "The KMS key the log events are encrypted with does not exist or is disabled.", 400);
    }
}
