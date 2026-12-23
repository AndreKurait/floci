package io.floci.aws.services.sqs;

import io.floci.aws.services.sqs.SqsKeyUseCache.Use;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class SqsKeyUseCacheTest {

    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:q";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/k";

    private final MutableClock clock = new MutableClock();
    private final SqsKeyUseCache cache = new SqsKeyUseCache(clock);

    @Test
    void aKeyIsNotHeldUntilARequestKeepsIt() {
        assertThat(cache.holds("key:a", QUEUE, KEY, Use.PRODUCE), is(false));
    }

    @Test
    void aKeyIsHeldForTheReusePeriodAndNotAfter() {
        cache.keep("key:a", QUEUE, KEY, Use.PRODUCE, 300);

        clock.advance(Duration.ofSeconds(299));
        assertThat(cache.holds("key:a", QUEUE, KEY, Use.PRODUCE), is(true));

        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.holds("key:a", QUEUE, KEY, Use.PRODUCE), is(false));
    }

    @Test
    void theReusePeriodIsTheQueuesOwn() {
        cache.keep("key:a", QUEUE, KEY, Use.CONSUME, 60);

        clock.advance(Duration.ofSeconds(59));
        assertThat(cache.holds("key:a", QUEUE, KEY, Use.CONSUME), is(true));

        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.holds("key:a", QUEUE, KEY, Use.CONSUME), is(false));
    }

    @Test
    void aProducersKeyIsNotAConsumersAndPrincipalsDoNotShareKeys() {
        cache.keep("key:a", QUEUE, KEY, Use.PRODUCE, 300);

        assertThat(cache.holds("key:a", QUEUE, KEY, Use.CONSUME), is(false));
        assertThat(cache.holds("key:b", QUEUE, KEY, Use.PRODUCE), is(false));
        assertThat(cache.holds("role:r", QUEUE, KEY, Use.PRODUCE), is(false));
    }

    @Test
    void aKeyHeldForOneQueueOrKeyIsNotHeldForAnother() {
        cache.keep("key:a", QUEUE, KEY, Use.PRODUCE, 300);

        assertThat(cache.holds("key:a", QUEUE + "2", KEY, Use.PRODUCE), is(false));
        assertThat(cache.holds("key:a", QUEUE, KEY + "2", Use.PRODUCE), is(false));
    }

    @Test
    void clearForgetsEveryHeldKey() {
        cache.keep("key:a", QUEUE, KEY, Use.PRODUCE, 300);

        cache.clear();

        assertThat(cache.holds("key:a", QUEUE, KEY, Use.PRODUCE), is(false));
    }

    @Test
    void purgeAccountDropsTheKeysHeldForTheAccountsQueues() {
        String otherQueue = "arn:aws:sqs:us-east-1:111111111111:q";
        String otherKey = "arn:aws:kms:us-east-1:111111111111:key/k";
        cache.keep("key:a", QUEUE, otherKey, Use.PRODUCE, 300);
        cache.keep("key:a", otherQueue, otherKey, Use.PRODUCE, 300);

        cache.purgeAccount("000000000000");

        assertThat(cache.holds("key:a", QUEUE, otherKey, Use.PRODUCE), is(false));
        assertThat(cache.holds("key:a", otherQueue, otherKey, Use.PRODUCE), is(true));
    }

    @Test
    void purgeAccountDropsTheKeysHeldOnTheAccountsKeys() {
        String otherQueue = "arn:aws:sqs:us-east-1:111111111111:q";
        cache.keep("key:a", otherQueue, KEY, Use.CONSUME, 300);

        cache.purgeAccount("000000000000");

        assertThat(cache.holds("key:a", otherQueue, KEY, Use.CONSUME), is(false));
    }

    @Test
    void purgeAccountDropsTheKeysHeldForTheAccountsRoles() {
        String otherQueue = "arn:aws:sqs:us-east-1:111111111111:q";
        String otherKey = "arn:aws:kms:us-east-1:111111111111:key/k";
        String role = SqsKeyUseCache.ROLE_REQUESTER + "arn:aws:iam::000000000000:role/r";
        String otherRole = SqsKeyUseCache.ROLE_REQUESTER + "arn:aws:iam::111111111111:role/r";
        cache.keep(role, otherQueue, otherKey, Use.PRODUCE, 300);
        cache.keep(otherRole, otherQueue, otherKey, Use.PRODUCE, 300);

        cache.purgeAccount("000000000000");

        assertThat(cache.holds(role, otherQueue, otherKey, Use.PRODUCE), is(false));
        assertThat(cache.holds(otherRole, otherQueue, otherKey, Use.PRODUCE), is(true));
    }

    @Test
    void purgeAccountLeavesAnAccessKeyRequesterOfAnotherAccountsQueueAndKey() {
        String otherQueue = "arn:aws:sqs:us-east-1:111111111111:q";
        String otherKey = "arn:aws:kms:us-east-1:111111111111:key/k";
        cache.keep("key:AKIAEXAMPLE", otherQueue, otherKey, Use.PRODUCE, 300);

        cache.purgeAccount("000000000000");

        assertThat(cache.holds("key:AKIAEXAMPLE", otherQueue, otherKey, Use.PRODUCE), is(true));
    }

    private static final class MutableClock extends Clock {

        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
