package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.sqs.SqsKeyUseCache.Use;
import io.floci.aws.services.sqs.SqsService.MoveCheck;
import io.floci.aws.services.sqs.SqsService.MoveSource;
import io.floci.aws.services.sqs.SqsService.QueueKey;
import io.floci.aws.services.sqs.SqsService.ReceiveKeys;
import io.floci.aws.services.sqs.model.Message;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Checks the AWS KMS requests SQS makes for a queue encrypted with a KMS key, as the Amazon SQS Developer Guide gives
 * them ("Key management"): a producer needs {@code kms:GenerateDataKey} and {@code kms:Decrypt} on the key, a consumer
 * {@code kms:Decrypt} on every key a message it receives was encrypted with, a service that sends to the queue for
 * its own account (S3, EventBridge, SNS) the same actions in the key's policy. Which requests an operation makes, what
 * they carry and the service SQS makes them through come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); {@link ForwardedRequestAuthorizer} decides them for the caller.
 *
 * <p>The caller is the signer of the request, the role an integration calls as or the service that sends for its
 * own account ({@link Caller}); the checks keep to the key's own policy and the caller's, as KMS does, so another
 * account's key needs both. With IAM enforcement on, a key KMS holds nothing under is refused: the caller is not
 * allowed it. A key KMS holds that is not enabled refuses a send, a receive of a message encrypted with it and a
 * message move task that reads or writes under it in KMS's words, with IAM enforcement on or off, once the caller is
 * allowed it. With enforcement off a key KMS holds nothing under, such as a name that no key answers
 * to, is not decided: the queue was given it when KMS did not hold it, and the request that would have used it still
 * works.
 *
 * <p>SQS makes no request to KMS while it holds a data key for the requester, the queue and the key
 * ({@link SqsKeyUseCache}): a request answered from a held key is not checked again until its reuse period ends.
 * A queue encrypted with the AWS managed key {@code alias/aws/sqs} is decided by that key's policy like any other,
 * which lets the principals of its own account use it through SQS; one encrypted with SQS-owned keys has no key to
 * check.
 */
@ApplicationScoped
public class SqsKeyAuthorizer {

    private static final Logger LOG = Logger.getLogger(SqsKeyAuthorizer.class);

    private static final String SEND = "SendMessage";
    private static final String RECEIVE = "ReceiveMessage";
    private static final String ACCESS_DENIED = "KMS.AccessDeniedException";
    private static final String NOT_FOUND = "KMS.NotFoundException";

    private final ForwardedRequestAuthorizer forwarded;
    private final SqsService sqsService;
    private final KmsService kmsService;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final AccountResolver accounts;
    private final SqsKeyUseCache heldKeys;

    @Inject
    public SqsKeyAuthorizer(ForwardedRequestAuthorizer forwarded, SqsService sqsService, KmsService kmsService,
                            IamEnforcementFilter iamEnforcementFilter, AccountResolver accounts,
                            SqsKeyUseCache heldKeys) {
        this.forwarded = forwarded;
        this.sqsService = sqsService;
        this.kmsService = kmsService;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.accounts = accounts;
        this.heldKeys = heldKeys;
    }

    /**
     * Checks {@code caller} for a send to the queue {@code queueUrl} names, which SQS encrypts with the queue's key.
     *
     * @throws AwsException {@code KMS.AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMS.NotFoundException} when IAM enforcement is on and KMS holds no such key,
     *         {@code KMS.DisabledException} or {@code KMS.KMSInvalidStateException} when KMS holds the key and
     *         cannot use it
     */
    public void requireProducer(Caller caller, String queueUrl, String region) {
        sqsService.queueKey(queueUrl, region).flatMap(key -> refusal(caller, SEND, key, Use.PRODUCE))
                .ifPresent(refusal -> {
                    throw refusal;
                });
    }

    /**
     * Why the role {@code roleArn}, which a service sends to the queue {@code queueArn} names as, may not use the
     * queue's key, as {@link #requireProducer} refuses it; empty when the queue has no key or the role may.
     */
    public Optional<String> roleProducerRefusal(String roleArn, String queueArn) {
        return sqsService.queueKeyOfArn(queueArn)
                .flatMap(key -> refusal(Caller.role(roleArn), SEND, key, Use.PRODUCE))
                .map(AwsException::getMessage);
    }

    /**
     * Why the service {@code service}, such as {@code s3}, may not send to the queue {@code queueArn} names for
     * {@code sourceArn}, owned by {@code sourceAccount}: the key the queue is encrypted with, a customer managed key
     * or the AWS managed one, has a policy that does not allow the service principal the actions of a send, or is not
     * enabled (disabled, pending deletion), as a send refuses it, with IAM enforcement on or off. Empty when the queue
     * has no key to check or the service may.
     */
    public Optional<String> serviceRefusal(String service, String queueArn, String sourceArn, String sourceAccount) {
        return sqsService.queueKeyOfArn(queueArn).flatMap(key -> {
            Optional<AwsException> refusal =
                    allowedRefusal(Caller.service(service, sourceArn, sourceAccount), SEND, key);
            return refusal.isPresent() ? refusal : usableRefusal(key);
        }).map(AwsException::getMessage);
    }

    /**
     * Checks {@code caller} for a receive from the queue {@code queueUrl} names, before it takes a message: SQS
     * decrypts each message it returns with the key it was encrypted with when it was sent, which stays the queue's
     * key of that day through a change of the queue's key and through a dead-letter queue. A queue with no message to
     * return asks KMS for nothing, so nothing is checked. With IAM enforcement off the queue is not read here:
     * {@link #requireReceived} refuses the messages a receive returned under a key that is not enabled.
     *
     * @throws AwsException {@code KMS.AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMS.DisabledException} or {@code KMS.KMSInvalidStateException} when KMS holds the key and
     *         cannot use it
     */
    public void requireConsumer(Caller caller, String queueUrl, String region) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        ReceiveKeys receive = sqsService.receiveKeys(queueUrl, region);
        requireDecryptable(caller, receive, receive.keyArns());
    }

    /**
     * Checks {@code caller} for the messages a receive returned: a poll that waited can return a message sent after
     * {@link #requireConsumer} looked. The messages are put back, visible as they were, when a key refuses it or the
     * check fails for any other reason, so that none stays hidden for the rest of its visibility timeout. Each is put
     * back by the receipt handle it had when this method was called, and a message another consumer has received
     * since keeps its newer handle and stays with that consumer.
     *
     * <p>With IAM enforcement off a message is still refused, and put back, when the key it was encrypted with is
     * disabled or pending deletion: SQS cannot decrypt it whoever asks, and the permissions of the caller are not
     * asked. A queue deleted since the receive returns nothing: the caller gets {@code NonExistentQueue}, not
     * messages whose key was never checked.
     *
     * @throws AwsException {@code KMS.AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMS.DisabledException} or {@code KMS.KMSInvalidStateException} when KMS holds the key and
     *         cannot use it, {@code AWS.SimpleQueueService.NonExistentQueue} when the queue is gone
     */
    public void requireReceived(Caller caller, String queueUrl, String region, List<Message> received) {
        Set<String> keyArns = new LinkedHashSet<>();
        received.stream().map(Message::getKmsKey).filter(Objects::nonNull).forEach(keyArns::add);
        if (keyArns.isEmpty()) {
            return;
        }
        List<Taken> taken = received.stream().map(Taken::of).toList();
        try {
            requireDecryptable(caller, sqsService.receiveContext(queueUrl, region), keyArns);
        } catch (RuntimeException failure) {
            release(queueUrl, region, taken);
            throw failure;
        }
    }

    /**
     * Checks {@code caller} for StartMessageMoveTask: SQS reads each message of the source queue, which needs
     * {@code kms:Decrypt} on every key a message was encrypted with, and writes it to its destination, the queue
     * {@code destinationArn} names or, without one, the queue it was sent to before it was dead-lettered, which needs
     * what a send needs. A key KMS holds that is not enabled refuses the move whether or not IAM enforcement is on,
     * once the caller is allowed it. A source or destination that does not exist is left for the move to refuse.
     *
     * @throws AwsException {@code KMS.AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMS.DisabledException} or {@code KMS.KMSInvalidStateException} when KMS holds the key and
     *         cannot use it
     */
    public void requireMessageMove(Caller caller, String sourceArn, String destinationArn, String region) {
        MoveSource source = sqsService.moveSource(sourceArn, region);
        requireDecryptable(caller, source.keys(), source.keys().keyArns());
        if (destinationArn != null) {
            sqsService.queueKeyByArn(destinationArn, region).ifPresent(key -> requireWritable(caller, key));
            return;
        }
        for (String originalQueueUrl : source.originalQueueUrls()) {
            sqsService.queueKey(originalQueueUrl, region).ifPresent(key -> requireWritable(caller, key));
        }
    }

    /**
     * Checks {@code caller} for one message a move task is about to move, as {@link #requireMessageMove} checked the
     * messages the source held when the task started: a message that reached the source since, or whose key the
     * source's has become, is moved only if the caller may decrypt it with the key it was encrypted with and may
     * write to the key of the queue it goes to. A message sent without a key needs no check of the source's key.
     *
     * <p>The AWS page "Configuring queue permissions for dead-letter queue redrive" asks for {@code kms:Decrypt} "for
     * any KMS key that has been used to encrypt the messages" and, for an encrypted destination, {@code
     * kms:GenerateDataKey} and {@code kms:Decrypt}. It does not say how a refusal in the middle of a task ends it: that
     * the task is FAILED and the refusal its reason is Floci's reading of the {@code FAILED} status and the
     * {@code FailureReason} member of ListMessageMoveTasks.
     *
     * @throws AwsException {@code KMS.AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code KMS.DisabledException} or {@code KMS.KMSInvalidStateException} when KMS holds the key and
     *         cannot use it
     */
    public void requireMovable(Caller caller, String sourceArn, String destinationArn, String region, Message message) {
        if (message.getKmsKey() != null) {
            requireDecryptable(caller, sqsService.moveContext(sourceArn, region), List.of(message.getKmsKey()));
        }
        if (destinationArn != null) {
            sqsService.queueKeyByArn(destinationArn, region).ifPresent(key -> requireWritable(caller, key));
            return;
        }
        String originalQueueUrl = sqsService.deadLetterSourceUrl(message, region);
        if (originalQueueUrl != null) {
            sqsService.queueKey(originalQueueUrl, region).ifPresent(key -> requireWritable(caller, key));
        }
    }

    /**
     * {@link #requireMovable} as the check a move task asks of each message it moves, to be asked on the task's own
     * thread after the request was answered: the credentials, account and Region of the request being served go with it
     * ({@link RequestScopes#carryingCaller}), which that thread has none of.
     */
    public MoveCheck moveCheck(Caller caller, String sourceArn, String destinationArn, String region) {
        Consumer<Message> check = RequestScopes.carryingCaller(
                message -> requireMovable(caller, sourceArn, destinationArn, region, message));
        return check::accept;
    }

    private void requireWritable(Caller caller, QueueKey key) {
        refusal(caller, SEND, key, Use.PRODUCE).ifPresent(refusal -> {
            throw refusal;
        });
    }

    private void requireDecryptable(Caller caller, ReceiveKeys receive, Collection<String> keyArns) {
        for (String keyArn : keyArns) {
            if (receive.queueArn() == null) {
                throw new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400);
            }
            QueueKey key = new QueueKey(receive.queueArn(), keyArn, receive.reusePeriodSeconds());
            refusal(caller, RECEIVE, key, Use.CONSUME).ifPresent(refusal -> {
                throw refusal;
            });
        }
    }

    /**
     * Puts every message back whatever happens to the others: one that cannot be put back is logged and the rest
     * still are, so that none stays hidden and counted as in flight for a consumer that will never see it.
     */
    private void release(String queueUrl, String region, List<Taken> taken) {
        for (Taken message : taken) {
            try {
                sqsService.putBackReceived(queueUrl, message.receiptHandle(), region);
            } catch (RuntimeException failure) {
                LOG.warnv("Could not put back message {0} of {1} that its consumer may not decrypt: {2} ({3})",
                        message.messageId(), queueUrl, failure.getMessage(), failure.getClass().getSimpleName());
            }
        }
    }

    /** A message a receive returned, as it was when it was returned: the stored message takes a new handle later. */
    private record Taken(String messageId, String receiptHandle) {

        static Taken of(Message message) {
            return new Taken(message.getMessageId(), message.getReceiptHandle());
        }
    }

    /**
     * Why {@code caller} may not make the KMS requests of {@code operation} on {@code key}, which SQS makes for it
     * unless it holds a data key for the caller already; empty when it may.
     */
    private Optional<AwsException> refusal(Caller caller, String operation, QueueKey key, Use use) {
        String requester = requester(caller);
        if (requester != null && heldKeys.holds(requester, key.queueArn(), key.keyArn(), use)) {
            return Optional.empty();
        }
        Optional<AwsException> refusal = allowedRefusal(caller, operation, key);
        if (refusal.isEmpty()) {
            refusal = usableRefusal(key);
        }
        if (refusal.isEmpty() && requester != null) {
            heldKeys.keep(requester, key.queueArn(), key.keyArn(), use, key.reusePeriodSeconds());
        }
        return refusal;
    }

    /** Why the key's policy, or the caller's, does not allow what {@code operation} asks of KMS on the queue's key. */
    private Optional<AwsException> allowedRefusal(Caller caller, String operation, QueueKey key) {
        return switch (forwarded.decide(caller, uses(operation), key.keyArn(), key.queueArn())) {
            case Decision.Allowed allowed -> Optional.empty();
            case Decision.Refused refused -> Optional.of(new AwsException(ACCESS_DENIED, refused.message(), 400));
            case Decision.NoSuchKey missing -> Optional.of(new AwsException(NOT_FOUND,
                    "Key '" + missing.name() + "' does not exist", 400));
        };
    }

    /** Refuses a key KMS holds that it cannot generate a data key with, as KMS answers it. */
    private Optional<AwsException> usableRefusal(QueueKey key) {
        AwsArnUtils.Arn queue = AwsArnUtils.parse(key.queueArn());
        return kmsService.dataKeyRefusal(key.keyArn(), queue.accountId(), queue.region())
                .filter(refusal -> refusal.keyState() != null)
                .map(refusal -> new AwsException("KMS." + refusal.error().getErrorCode(),
                        refusal.error().getMessage(), 400));
    }

    /**
     * Who the data key SQS holds is for: the access key a request is signed with or the role an integration calls as.
     * Null when no one is to be remembered, IAM enforcement being off, a caller IAM cannot tell, or a service, whose
     * requests the key's policy decides one by one.
     */
    private String requester(Caller caller) {
        if (caller == null || !iamEnforcementFilter.enforces()) {
            return null;
        }
        return switch (caller) {
            case Caller.Role role -> role.roleArn() == null || role.roleArn().isBlank() ? null
                    : SqsKeyUseCache.ROLE_REQUESTER + role.roleArn();
            case Caller.Signer signer -> signer.authorization() == null || signer.authorization().isBlank() ? null
                    : signerKey(signer.authorization());
            case Caller.Session session -> null;
            case Caller.Service service -> null;
        };
    }

    private String signerKey(String authorization) {
        String accessKeyId = accounts.extractAccessKeyId(authorization);
        return accessKeyId == null ? "authorization:" + authorization : "key:" + accessKeyId;
    }

    /** What {@code operation} asks of KMS; a table giving one of these operations nothing would leave it unchecked. */
    private static List<IamAuthorizedActions.Forwarded> uses(String operation) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("sqs:" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }
}
