package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Dimensions;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Drained;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Snapshot;
import io.floci.aws.services.eventbridge.model.Rule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the rules did in a tick: the counts kept for a rule, for the bus of the rule and for all the rules of the
 * account's Region, with a rule on the default event bus told by its name alone.
 */
class EventBridgeMetricsActivityTest {

    private static final String DEFAULT_RULE = "arn:aws:events:eu-west-1:111111111111:rule/orders";
    private static final String CUSTOM_RULE = "arn:aws:events:eu-west-1:111111111111:rule/sales/orders";
    private static final String PARTNER_RULE =
            "arn:aws:events:eu-west-1:111111111111:rule/aws.partner/example.com/42/orders/partner-rule";

    private EventBridgeMetricsActivity activity;

    @BeforeEach
    void setUp() {
        activity = new EventBridgeMetricsActivity();
    }

    @Test
    void aMatchedRuleCountsTriggeredAndMatchedForItselfAndTriggeredForItsBusAndRegion() {
        activity.ruleMatched(rule(DEFAULT_RULE));

        Map<Dimensions, Snapshot> region = series(subjectOf(activity.drain(), null));

        assertEquals(new Snapshot(1, 0, 0, 0), region.get(Dimensions.NONE));
        assertEquals(new Snapshot(1, 0, 0, 0), region.get(new Dimensions("default", null)));
    }

    @Test
    void theRuleSeriesOfADefaultBusRuleCarriesTheBusAndTheName() {
        activity.ruleMatched(rule(DEFAULT_RULE));

        Drained own = subjectOf(activity.drain(), DEFAULT_RULE);

        assertEquals(Map.of(new Dimensions("default", "orders"), new Snapshot(1, 1, 0, 0)), own.series());
    }

    @Test
    void aRuleOnACustomBusIsTakenApartIntoItsBusAndName() {
        activity.ruleMatched(rule(CUSTOM_RULE));

        List<Drained> drained = activity.drain();

        assertEquals(Map.of(new Dimensions("sales", "orders"), new Snapshot(1, 1, 0, 0)),
                subjectOf(drained, CUSTOM_RULE).series());
        assertEquals(new Snapshot(1, 0, 0, 0), series(subjectOf(drained, null)).get(new Dimensions("sales", null)));
    }

    @Test
    void aPartnerEventBusNameWithSlashesIsKeptWhole() {
        activity.ruleMatched(rule(PARTNER_RULE));

        Drained own = subjectOf(activity.drain(), PARTNER_RULE);

        assertEquals(Map.of(new Dimensions("aws.partner/example.com/42/orders", "partner-rule"),
                new Snapshot(1, 1, 0, 0)), own.series());
    }

    @Test
    void aScheduleFiringTriggersTheRuleWithoutMatchingAnEvent() {
        activity.scheduleFired(rule(DEFAULT_RULE));

        List<Drained> drained = activity.drain();

        assertEquals(new Snapshot(1, 0, 0, 0),
                series(subjectOf(drained, DEFAULT_RULE)).get(new Dimensions("default", "orders")));
        assertEquals(new Snapshot(1, 0, 0, 0), series(subjectOf(drained, null)).get(Dimensions.NONE));
    }

    @Test
    void anEventMatchingSeveralRulesIsOneMatchedEventOfItsBus() {
        Rule first = rule(DEFAULT_RULE);
        Rule second = rule("arn:aws:events:eu-west-1:111111111111:rule/billing");
        activity.ruleMatched(first);
        activity.ruleMatched(second);
        activity.eventMatched(first);

        Map<Dimensions, Snapshot> region = series(subjectOf(activity.drain(), null));

        assertEquals(new Snapshot(2, 1, 0, 0), region.get(new Dimensions("default", null)));
    }

    @Test
    void invocationsAndFailuresCountForTheRuleAndForTheRegion() {
        activity.invoked(DEFAULT_RULE);
        activity.invoked(DEFAULT_RULE);
        activity.failed(DEFAULT_RULE);

        List<Drained> drained = activity.drain();

        assertEquals(new Snapshot(0, 0, 2, 1),
                series(subjectOf(drained, DEFAULT_RULE)).get(new Dimensions("default", "orders")));
        assertEquals(new Snapshot(0, 0, 2, 1), series(subjectOf(drained, null)).get(Dimensions.NONE));
    }

    @Test
    void attemptsAndDeadLetterInvocationsCountForTheRuleAndForTheRegion() {
        activity.invoked(CUSTOM_RULE);
        activity.attempted(CUSTOM_RULE);
        activity.attempted(CUSTOM_RULE);
        activity.attempted(CUSTOM_RULE);
        activity.failed(CUSTOM_RULE);
        activity.deadLettered(CUSTOM_RULE);

        List<Drained> drained = activity.drain();

        assertEquals(new Snapshot(0, 0, 1, 1, 3, 1),
                series(subjectOf(drained, CUSTOM_RULE)).get(new Dimensions("sales", "orders")));
        assertEquals(new Snapshot(0, 0, 1, 1, 3, 1), series(subjectOf(drained, null)).get(Dimensions.NONE));
        assertNull(series(subjectOf(drained, null)).get(new Dimensions("sales", null)));
    }

    @Test
    void retriesAndThrottledAttemptsCountForTheRuleAndForTheRegionButNotForTheBus() {
        activity.retried(CUSTOM_RULE);
        activity.retried(CUSTOM_RULE);
        activity.throttled(CUSTOM_RULE);

        List<Drained> drained = activity.drain();
        Snapshot expected = new Snapshot(0, 0, 0, 0, 0, 0, 2, 1, 0, 0);

        assertEquals(expected, series(subjectOf(drained, CUSTOM_RULE)).get(new Dimensions("sales", "orders")));
        assertEquals(expected, series(subjectOf(drained, null)).get(Dimensions.NONE));
        assertNull(series(subjectOf(drained, null)).get(new Dimensions("sales", null)));
    }

    @Test
    void eventsSentToADeadLetterQueueOrNotSentCountForTheRuleAlone() {
        activity.sentToDlq(DEFAULT_RULE);
        activity.sentToDlq(DEFAULT_RULE);
        activity.failedToBeSentToDlq(DEFAULT_RULE);

        List<Drained> drained = activity.drain();

        assertEquals(new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 2, 1),
                series(subjectOf(drained, DEFAULT_RULE)).get(new Dimensions("default", "orders")));
        assertEquals(1, drained.size());
    }

    @Test
    void theRulesOfTwoAccountsAreKeptApart() {
        activity.invoked(DEFAULT_RULE);
        activity.invoked("arn:aws:events:eu-west-1:222222222222:rule/orders");

        List<Drained> drained = activity.drain();

        assertEquals(4, drained.size());
        assertEquals(2, drained.stream().filter(d -> d.subject().ruleArn() == null).count());
    }

    @Test
    void theTagsOfARuleTravelWithItsSeriesAndNotWithTheRegion() {
        Rule rule = rule(DEFAULT_RULE);
        rule.setTags(Map.of("team", "billing"));
        activity.ruleMatched(rule);
        rule.setTags(Map.of("team", "other"));

        List<Drained> drained = activity.drain();

        assertEquals(Map.of("team", "billing"), subjectOf(drained, DEFAULT_RULE).tags());
        assertTrue(subjectOf(drained, null).tags().isEmpty());
    }

    @Test
    void aRuleWithoutAnArnOfItsOwnCountsNothing() {
        activity.ruleMatched(rule(null));
        activity.scheduleFired(rule("not-an-arn"));
        activity.eventMatched(rule("arn:aws:events:eu-west-1:111111111111:event-bus/custom"));
        activity.invoked(null);
        activity.failed("not-an-arn");
        activity.attempted(null);
        activity.deadLettered("not-an-arn");
        activity.retried(null);
        activity.throttled("not-an-arn");
        activity.sentToDlq(null);
        activity.failedToBeSentToDlq("not-an-arn");

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void drainingHandsOverTheTickAndStartsTheNextOneEmpty() {
        activity.invoked(DEFAULT_RULE);

        assertNotNull(subjectOf(activity.drain(), DEFAULT_RULE));
        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void resettingForgetsTheTick() {
        activity.ruleMatched(rule(DEFAULT_RULE));

        activity.reset();

        assertTrue(activity.drain().isEmpty());
    }

    // Catches: metrics published for a closed account, or another account's lost with them.
    @Test
    void purgeAccountForgetsTheTickOfTheAccountAlone() {
        String otherRule = "arn:aws:events:us-east-1:999999999999:rule/other";
        activity.ruleMatched(rule(DEFAULT_RULE));
        activity.ruleMatched(rule(otherRule));

        activity.purgeAccount(AwsArnUtils.parse(DEFAULT_RULE).accountId());

        assertEquals(Set.of("999999999999"),
                activity.drain().stream().map(d -> d.subject().accountId()).collect(Collectors.toSet()));
    }

    private static Rule rule(String arn) {
        Rule rule = new Rule();
        rule.setArn(arn);
        return rule;
    }

    private static Drained subjectOf(List<Drained> drained, String ruleArn) {
        Drained found = drained.stream()
                .filter(d -> ruleArn == null ? d.subject().ruleArn() == null : ruleArn.equals(d.subject().ruleArn()))
                .findFirst().orElse(null);
        assertNotNull(found, "no series for " + (ruleArn == null ? "the region" : ruleArn));
        return found;
    }

    private static Map<Dimensions, Snapshot> series(Drained drained) {
        return drained.series();
    }
}
