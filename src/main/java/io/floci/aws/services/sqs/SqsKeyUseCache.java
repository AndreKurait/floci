package io.floci.aws.services.sqs;

import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * The data keys SQS holds for the requests it has already made to AWS KMS for a queue. SQS "caches data keys for the
 * reuse period" ({@code KmsDataKeyReusePeriodSeconds}) and makes no request to KMS while it holds one: a producer's
 * {@code SendMessage} asks KMS for {@code kms:Decrypt} and {@code kms:GenerateDataKey} when the period has ended, a
 * consumer's {@code ReceiveMessage} for {@code kms:Decrypt}, "principals don't share data keys", and the producer's
 * and the consumer's keys are cached apart (Amazon SQS Developer Guide, "Key management"). Until a period ends, then,
 * neither the key's policy nor its state is looked at again for that requester.
 *
 * <p>Only a request KMS allowed is remembered, so a refusal is looked at again by the next request. The requester is
 * the access key a request is signed with, or the role an integration calls as, a narrower notion than the AWS
 * principal: two access keys of one user do not share a data key here.
 */
@ApplicationScoped
public class SqsKeyUseCache implements Resettable {

    /** Which of a queue's two data keys: the one a producer's requests use or the one a consumer's do. */
    enum Use {
        PRODUCE, CONSUME
    }

    private record Held(String requester, String queueArn, String keyArn, Use use) {
    }

    private final Clock clock;
    private final Map<Held, Instant> heldUntil = new HashMap<>();

    @Inject
    public SqsKeyUseCache() {
        this(Clock.systemUTC());
    }

    SqsKeyUseCache(Clock clock) {
        this.clock = clock;
    }

    /** Whether SQS still holds {@code requester}'s data key for {@code keyArn} on {@code queueArn}. */
    synchronized boolean holds(String requester, String queueArn, String keyArn, Use use) {
        Instant now = clock.instant();
        heldUntil.values().removeIf(until -> !now.isBefore(until));
        Instant until = heldUntil.get(new Held(requester, queueArn, keyArn, use));
        return until != null && now.isBefore(until);
    }

    /** Records that KMS allowed the request, so SQS keeps the data key for {@code reusePeriodSeconds}. */
    synchronized void keep(String requester, String queueArn, String keyArn, Use use, int reusePeriodSeconds) {
        heldUntil.put(new Held(requester, queueArn, keyArn, use),
                clock.instant().plus(Duration.ofSeconds(reusePeriodSeconds)));
    }

    @Override
    public synchronized void clear() {
        heldUntil.clear();
    }
}
