package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataResult;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricMathTest {
    private static final Instant START = Instant.ofEpochSecond(60);
    private static final Instant END = Instant.ofEpochSecond(180);

    @ParameterizedTest
    @CsvSource({"a+b,12", "a-b,8", "a*b,20", "a/b,5", "-a^2,-100", "a^-2,0.01",
            "a*0+2^3^2,512", "1e2*b/a,20", "a/PERIOD(a),0.16666666666666666",
            "PERIOD(a)/a,6", "-(-a)/2,5"})
    void evaluatesArithmeticWithNormalPrecedence(String expression, double expected) {
        MetricMath plan = new MetricMath(List.of(expression("answer", expression, true),
                metric("a", 60), metric("b", 60)));
        MetricDataResult result = plan.evaluate(START, END,
                metric -> Map.of(START, metric.metricName().equals("a") ? 10.0 : 2.0),
                metric -> 100).getFirst();

        assertEquals(List.of(START), result.timestamps());
        assertEquals(expected, result.values().getFirst(), 1e-12);
        assertEquals(60, plan.alarmPeriod(null));
    }

    @Test
    void resolvesHiddenForwardReferencesAndUsesZeroOnlyForMissingOperands() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "ratio + a*0", true),
                expression("ratio", "a/b", false), metric("a", 60), metric("b", 60)));
        MetricDataResult result = plan.evaluate(START, END, metric -> metric.metricName().equals("a")
                ? Map.of(START, 10.0)
                : Map.of(START.plusSeconds(60), 2.0), metric -> 100).getFirst();

        // a/b drops the first point; the outer addition aligns with a and fills that missing value with zero.
        assertEquals(List.of(START, START.plusSeconds(60)), result.timestamps());
        assertEquals(List.of(0.0, 0.0), result.values());
        MetricMath ratio = new MetricMath(List.of(expression("ratio", "a/b", true),
                metric("a", 60), metric("b", 60)));
        MetricDataResult divided = ratio.evaluate(START, END, metric -> metric.metricName().equals("a")
                ? Map.of(START, 10.0)
                : Map.of(START.plusSeconds(60), 2.0), metric -> 100).getFirst();
        assertEquals(List.of(START.plusSeconds(60)), divided.timestamps());
        assertEquals(List.of(0.0), divided.values());
    }

    @Test
    void quotaProducesAContinuousSeriesWithoutNeedingReportedUsage() {
        MetricMath plan = new MetricMath(List.of(expression("quota", "SERVICE_QUOTA(a)", true), metric("a", 60)));
        MetricDataResult result = plan.evaluate(START, END, metric -> {
            throw new AssertionError("A service quota does not depend on reported usage samples");
        }, metric -> 200).getFirst();

        assertEquals(List.of(START, START.plusSeconds(60)), result.timestamps());
        assertEquals(List.of(200.0, 200.0), result.values());
        assertEquals(List.of(metric("a", 60).metricStat()), plan.quotaMetrics());
    }

    @Test
    void quotaIncludesTheLastBucketWhenEndTimeHasAFractionalSecond() {
        MetricMath plan = new MetricMath(List.of(expression("quota", "SERVICE_QUOTA(a)", true), metric("a", 60)));
        MetricDataResult result = plan.evaluate(START, END.plusNanos(1),
                metric -> Map.of(), metric -> 200).getFirst();

        assertEquals(List.of(START, START.plusSeconds(60), END), result.timestamps());
        assertEquals(List.of(200.0, 200.0, 200.0), result.values());
    }

    @Test
    void omitsInfiniteComputedValues() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "a * (1/0)", true), metric("a", 60)));
        assertEquals(List.of(), plan.evaluate(START, END,
                metric -> Map.of(START, 10.0), metric -> 100).getFirst().values());
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent+1", "a+", "2", "SUM(a)", "PERIOD(answer)",
            "SERVICE_QUOTA(answer)", "a/(1e999)", "a**2", "a;exit()", "1.2.3*a"})
    void rejectsMalformedUnsupportedAndNonTimeSeriesResults(String expression) {
        AwsException failure = assertThrows(AwsException.class,
                () -> new MetricMath(List.of(expression("answer", expression, true), metric("a", 60))));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void rejectsCyclesDuplicateIdsAndAmbiguousQuerySources() {
        assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("first", "second+1", true), expression("second", "first+1", false))));
        assertThrows(AwsException.class, () -> new MetricMath(List.of(metric("a", 60), metric("a", 60))));
        assertThrows(AwsException.class, () -> new MetricMath(List.of(new MetricDataQuery(
                "a", metric("a", 60).metricStat(), "a+1", null, true))));
        assertThrows(AwsException.class, () -> new MetricMath(List.of(
                new MetricDataQuery("a", null, null, null, true))));
    }

    @Test
    void rejectsUnimplementedResamplingAndInvalidAlarmSelection() {
        assertThrows(AwsException.class, () -> new MetricMath(List.of(expression("answer", "a+b", true),
                metric("a", 60), metric("b", 300))));
        assertThrows(AwsException.class, () -> new MetricMath(List.of(new MetricDataQuery(
                "a", metric("a", 60).metricStat(), null, null, true, 300, null))));
        MetricMath noResult = new MetricMath(List.of(metric("a", 60)));
        assertThrows(AwsException.class, () -> noResult.alarmPeriod(null));
        MetricMath twoResults = new MetricMath(List.of(expression("first", "a+1", true),
                expression("second", "a+2", true), metric("a", 60)));
        assertThrows(AwsException.class, () -> twoResults.alarmPeriod(null));
    }

    @Test
    void rejectsDeepSyntaxAndDeepCachedDependencyChainsWithProtocolErrors() {
        assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", "(".repeat(140) + "a" + ")".repeat(140), true), metric("a", 60))));
        List<MetricDataQuery> queries = new ArrayList<>();
        queries.add(metric("a", 60));
        String previous = "a";
        for (int i = 0; i < 140; i++) {
            String id = "e" + i;
            queries.add(expression(id, previous + "+1", i == 139));
            previous = id;
        }
        assertThrows(AwsException.class, () -> new MetricMath(queries));
    }

    @Test
    void boundsGeneratedQuotaSamplesAndRejectsUnavailableValues() {
        MetricMath plan = new MetricMath(List.of(expression("quota", "SERVICE_QUOTA(a)", true), metric("a", 60)));
        assertThrows(AwsException.class, () -> plan.evaluate(START, START.plusSeconds(60L * 100802),
                metric -> Map.of(), metric -> 100));
        assertThrows(AwsException.class, () -> plan.evaluate(START, END, metric -> Map.of(), metric -> Double.NaN));
        assertThrows(AwsException.class, () -> plan.evaluate(START, END, metric -> Map.of(), metric -> 0));
    }

    @Test
    void fillWithZeroCoversTheLaunchEightSqsBacklogExpression() {
        MetricMath plan = new MetricMath(List.of(
                expression("backlog", "FILL(visible, 0) + FILL(notVisible, 0)", true),
                metric("visible", 60), metric("notVisible", 60)));
        MetricDataResult result = plan.evaluate(START, START.plusSeconds(180), metric ->
                metric.metricName().equals("visible") ? Map.of(START, 3.0) : Map.of(START.plusSeconds(60), 2.0),
                metric -> 100).getFirst();

        // The last bucket is missing in both operands: only FILL makes it a zero instead of no point.
        assertEquals(List.of(START, START.plusSeconds(60), START.plusSeconds(120)), result.timestamps());
        assertEquals(List.of(3.0, 2.0, 0.0), result.values());
        assertEquals(60, plan.alarmPeriod(null));
    }

    @Test
    void fillWithAConstantMakesAnEmptySeriesDenseAcrossTheRequestedRange() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(a, -1.5)", true), metric("a", 60)));
        MetricDataResult result = plan.evaluate(START.plusSeconds(10), END,
                metric -> Map.of(), metric -> 100).getFirst();

        assertEquals(List.of(START, START.plusSeconds(60)), result.timestamps());
        assertEquals(List.of(-1.5, -1.5), result.values());
    }

    @Test
    void fillAcceptsAScalarExpressionAsTheFiller() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(a, PERIOD(a) / 60 - 3)", true),
                metric("a", 60)));
        MetricDataResult result = plan.evaluate(START, END,
                metric -> Map.of(START, 4.0), metric -> 100).getFirst();

        assertEquals(List.of(4.0, -2.0), result.values());
    }

    @Test
    void fillRepeatCarriesTheLatestEarlierValueAndLeavesALeadingGapEmpty() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(a, REPEAT)", true), metric("a", 60)));
        MetricDataResult result = plan.evaluate(START, START.plusSeconds(300), metric ->
                Map.of(START.plusSeconds(60), 5.0, START.plusSeconds(180), 7.0), metric -> 100).getFirst();

        assertEquals(List.of(START.plusSeconds(60), START.plusSeconds(120), START.plusSeconds(180),
                START.plusSeconds(240)), result.timestamps());
        assertEquals(List.of(5.0, 5.0, 7.0, 7.0), result.values());
    }

    @Test
    void fillLinearInterpolatesInteriorGapsOnly() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(a, LINEAR)", true), metric("a", 60)));
        MetricDataResult result = plan.evaluate(START, START.plusSeconds(360), metric ->
                Map.of(START.plusSeconds(60), 2.0, START.plusSeconds(240), 8.0), metric -> 100).getFirst();

        assertEquals(List.of(START.plusSeconds(60), START.plusSeconds(120), START.plusSeconds(180),
                START.plusSeconds(240)), result.timestamps());
        assertEquals(List.of(2.0, 4.0, 6.0, 8.0), result.values());
    }

    @Test
    void fillAppliesToItsComputedArgumentBeforeOuterArithmetic() {
        Map<Instant, Double> a = Map.of(START, 10.0, START.plusSeconds(60), 6.0);
        Map<Instant, Double> b = Map.of(START, 0.0, START.plusSeconds(60), 3.0);
        MetricMath inner = new MetricMath(List.of(expression("answer", "FILL(a / b, 0)", true),
                metric("a", 60), metric("b", 60)));
        MetricMath outer = new MetricMath(List.of(expression("answer", "FILL(a, 0) / FILL(b, 0)", true),
                metric("a", 60), metric("b", 60)));

        MetricDataResult filled = inner.evaluate(START, END,
                metric -> metric.metricName().equals("a") ? a : b, metric -> 100).getFirst();
        MetricDataResult dropped = outer.evaluate(START, END,
                metric -> metric.metricName().equals("a") ? a : b, metric -> 100).getFirst();

        assertEquals(List.of(0.0, 2.0), filled.values());
        assertEquals(List.of(START.plusSeconds(60)), dropped.timestamps());
    }

    @Test
    void fillNestsAndKeepsTheSeriesPeriod() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(FILL(a, LINEAR), REPEAT)", true),
                metric("a", 300)));
        MetricDataResult result = plan.evaluate(Instant.ofEpochSecond(0), Instant.ofEpochSecond(900),
                metric -> Map.of(Instant.ofEpochSecond(0), 1.0), metric -> 100).getFirst();

        assertEquals(List.of(1.0, 1.0, 1.0), result.values());
        assertEquals(300, plan.alarmPeriod(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILL(2, 0)", "FILL(a)", "FILL(a, b)", "FILL(a, 0, 1)", "FILL(a, REPEAT + 1)",
            "FILL(a, (REPEAT))", "FILL(a, -LINEAR)", "FILL(a, REPEATX)", "FILL(a, repeat)", "FILL(a, )",
            "FILL(, 0)", "fill(a, 0)", "Fill(a, 0)", "a + REPEAT", "REPEAT", "FILL(METRICS(), 0)",
            "FILL([a], 0)", "FILL(a, 0"})
    void fillRejectsUnsupportedShapesAndKeywords(String expression) {
        AwsException failure = assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", expression, true), metric("a", 60), metric("b", 60))));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    // The series: a has 10 and 4, b only the second value 6, c none.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"MAX([a, b]) | 10 6", "MIN([a, b]) | 10 4", "SUM([a, b]) | 10 10",
            "AVG([a, b]) | 5 5", "MAX([a, b, c]) | 10 6", "MIN([-a, b]) | -10 -4", "MAX([a]) | 10 4", "MAX([b, [a, c]]) | 10 6",
            "MAX([FILL(b, 0), FILL(c, 0)]) + FILL(a, 0) + FILL(c, 0) | 10 10", "MAX([ FILL(a, 0) ,FILL(b, 7) ])*2 | 20 12",
            "SUM(100 / [a, b]) | 10 41.66666666666667", "SUM(-[a, b]) | -10 -10", "MAX([a, b] - b) | 10 0",
            "a - AVG(a) | 3 -3", "MAX(a) / a | 1 2.5", "a + MIN(a) * 0 + SUM(a) | 24 18", "SUM([a, b]) / AVG(b) * 3 | 5 5",
            "MAX(both) | 10 6"})
    void aggregatesAnArrayPerDataPointAndASeriesToAScalar(String expression, String expected) {
        MetricMath plan = new MetricMath(List.of(expression("answer", expression, true), expression("both", "[a, b]", false),
                metric("a", 60), metric("b", 60), metric("c", 60)));
        Map<String, Map<Instant, Double>> series = Map.of("a", Map.of(START, 10.0, START.plusSeconds(60), 4.0),
                "b", Map.of(START.plusSeconds(60), 6.0), "c", Map.of());
        MetricDataResult result = plan.evaluate(START, END, metric -> series.get(metric.metricName()), metric -> 100).getFirst();

        assertEquals(List.of(START, START.plusSeconds(60)), result.timestamps());
        assertEquals(expected, result.values().stream().map(value -> value % 1 == 0 ? String.valueOf(value.longValue())
                : value.toString()).collect(Collectors.joining(" ")));
    }

    /** The values of AWS's own examples: first and second are those of the operators, m1 to m3 those of IF. */
    private static final Map<String, List<Double>> EXAMPLES = Map.of(
            "first", Arrays.asList(30.0, 20.0, 0.0, 0.0, null), "second", Arrays.asList(20.0, null, 20.0, null, null),
            "m1", Arrays.asList(1.0, 1.0, 0.0, 0.0, null), "m2", Arrays.asList(30.0, null, 0.0, 0.0, 30.0),
            "m3", Arrays.asList(0.0, 0.0, 20.0, null, 20.0));

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '~', value = {
            "(first < second) ; 0 0 1 0 -", "(first >= 30) ; 1 0 0 0 -", "(first > 15 AND second > 15) ; 1 0 0 0 -",
            "first > 15 && second > 15 ; 1 0 0 0 -", "first == 0 OR second == 20 ; 1 0 1 1 -", "first==0||second==20 ; 1 0 1 1 -",
            "first != 20 ; 1 0 1 1 -", "first <= 20 ; 0 1 1 1 -", "first == 30 OR first == 20 AND second == 20 ; 1 0 0 0 -",
            "first + 1 > 5 * 5 ; 1 0 0 0 -", "first > (1/0) ; - - - - -", "first * (2 > 1) ; 30 20 0 0 -",
            "IF(m1, m2, m3) ; 30 0 20 0 -", "IF(m1, 5, m3) ; 5 5 20 - -", "IF(m1, m2, 5) ; 30 0 5 5 -", "IF(m1, m2) ; 30 0 - - -",
            "IF(m1, 7, 5) ; 7 7 5 5 -", "IF(first < 25, first) ; - 20 0 0 -", "IF(1, m2, m3) ; 30 - 0 0 30",
            "IF(0, m2, m3) ; 0 0 20 - 20", "IF(0, m2) ; - - - - -", "IF(-1, m2) ; 30 - 0 0 30",
            "IF(first >= 10, 100 * (second / first), 0) ; 66.66666666666666 0 0 0 -",
            "IF(first > 0 AND FILL(second, 0) == 0, 0, 1) ; 1 0 1 1 1", "IF(m1, 1, 0) + IF(m1, 0, 1) ; 1 1 1 1 -",
            "SUM(METRICS()) ; 81 21 40 0 50", "MAX(METRICS(\"m\")) ; 30 1 20 0 30", "SUM(METRICS('first')) ; 30 20 0 0 -",
            "SUM([METRICS(\"m1\"), METRICS(\"m2\")]) ; 31 1 0 0 30"})
    void comparesChoosesAndTakesAllMetricsAsAwsDocumentsIt(String expression, String expected) {
        List<MetricDataQuery> queries = new ArrayList<>();
        queries.add(expression("answer", expression, true));
        EXAMPLES.keySet().forEach(id -> queries.add(metric(id, 60)));
        MetricDataResult result = new MetricMath(queries).evaluate(START, START.plusSeconds(300), metric -> {
            Map<Instant, Double> samples = new HashMap<>();
            for (int minute = 0; minute < 5; minute++) {
                Double value = EXAMPLES.get(metric.metricName()).get(minute);
                if (value != null) {
                    samples.put(START.plusSeconds(60L * minute), value);
                }
            }
            return samples;
        }, metric -> 100).getFirst();

        List<String> actual = new ArrayList<>(Collections.nCopies(5, "-"));
        for (int i = 0; i < result.timestamps().size(); i++) {
            double value = result.values().get(i);
            actual.set((int) Duration.between(START, result.timestamps().get(i)).toMinutes(),
                    value % 1 == 0 ? String.valueOf((long) value) : String.valueOf(value));
        }
        assertEquals(expected, String.join(" ", actual));
    }

    @ParameterizedTest
    @ValueSource(strings = {"IF(a)", "IF(a, b, c, a)", "IF(1, 2, 3)", "IF(1, a, 2)", "IF([a, b], 1, 0)", "IF(a, [a, b])", "if(a, b)",
            "IF(a > 1, slow)", "a > slow", "[a, b] > 1", "METRICS(\"a\") > 1", "1 > 2", "a = 1", "a < b < c", "a >", "a AND", "a ANDb",
            "a and b", "METRICS()", "SUM(METRICS(\"absent\"))", "SUM(METRICS(\"\"))", "SUM(METRICS(a))", "SUM(METRICS(\"a))", "SUM(METRICS())"})
    void rejectsChoicesAndComparisonsOfTheWrongShape(String expression) {
        AwsException failure = assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", expression, true), metric("a", 60), metric("b", 60), metric("c", 60), metric("slow", 300))));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void anAlarmWatchesTheHighestOfSeveralSeries() {
        MetricMath plan = new MetricMath(List.of(expression("failures",
                        "MAX([FILL(recorded, 0), FILL(failed, 0)]) + FILL(startFailed, 0) + FILL(timedOut, 0)", true),
                metric("recorded", 300), metric("failed", 300), metric("startFailed", 300), metric("timedOut", 300)));
        Instant start = Instant.ofEpochSecond(0);
        MetricDataResult result = plan.evaluate(start, start.plusSeconds(900), metric -> switch (metric.metricName()) {
            case "recorded" -> Map.of(start, 2.0);
            case "failed" -> Map.of(start, 3.0, start.plusSeconds(300), 1.0);
            case "startFailed" -> Map.of(start.plusSeconds(300), 1.0);
            default -> Map.of();
        }, metric -> 100).getFirst();

        assertEquals(List.of(3.0, 2.0, 0.0), result.values());
        assertEquals(300, plan.alarmPeriod(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a + MAX(c)", "a - AVG(c)", "a * MIN(c)", "SUM(c) * a", "MAX([c])"})
    void anAggregateOfNoDataPointsYieldsNone(String expression) {
        MetricMath plan = new MetricMath(List.of(expression("answer", expression, true), metric("a", 60), metric("c", 60)));
        assertEquals(List.of(), plan.evaluate(START, END, metric -> metric.metricName().equals("a")
                ? Map.of(START, 10.0) : Map.of(), metric -> 100).getFirst().values());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[a, b]", "[a, b] * 2", "MAX([])", "MAX([a, 2])", "MAX([a, PERIOD(a)])", "MAX([a, MAX(b)])",
            "MAX([a, slow])", "MAX(2)", "MAX(a)", "MAX(a, b)", "MAX()", "MAX([a, b)", "MAX([a b])", "MAX [a, b]", "max([a, b])",
            "MAX([a, b] + [a, b])", "FILL([a, b], 0)", "PERIOD([a, b])", "MAX([a, b],)", "MAX(MAX([a, b]))"})
    void rejectsArraysAndAggregatesOfTheWrongShape(String expression) {
        AwsException failure = assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", expression, true), metric("a", 60), metric("b", 60), metric("slow", 300))));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ANOMALY_DETECTION_BAND(a)", " ANOMALY_DETECTION_BAND ( a , 2.5 ) ",
            "ANOMALY_DETECTION_BAND(a / b, 3)"})
    void anAlarmTakesOneMetricBesideItsBand(String expression) {
        MetricMath plan = new MetricMath(List.of(expression("rate", "a + b", true),
                expression("band", expression, true), metric("a", 60), metric("b", 60)));

        assertTrue(plan.isBand("band"));
        assertFalse(plan.isBand("rate"));
        assertEquals(60, plan.alarmPeriod("band"));
        assertThrows(AwsException.class, () -> plan.alarmPeriod(null));
        assertThrows(AwsException.class, () -> plan.evaluate(START, END, metric -> Map.of(), metric -> 100));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ANOMALY_DETECTION_BAND()", "ANOMALY_DETECTION_BAND(2)", "ANOMALY_DETECTION_BAND([a, b])",
            "ANOMALY_DETECTION_BAND(a, 0)", "ANOMALY_DETECTION_BAND(a, b)", "ANOMALY_DETECTION_BAND(a, 2, 3)",
            "ANOMALY_DETECTION_BAND(a) + 1", "MAX(ANOMALY_DETECTION_BAND(a))", "1 + ANOMALY_DETECTION_BAND(a)",
            "band * 2"})
    void rejectsBandsOfTheWrongShapeAndExpressionsOnThem(String expression) {
        AwsException failure = assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", expression, true), expression("band", "ANOMALY_DETECTION_BAND(a)", false),
                metric("a", 60), metric("b", 60))));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void anArrayCountsAllItsSeriesAgainstTheRequestsPoints() {
        MetricMath plan = new MetricMath(List.of(expression("answer",
                "MAX([" + String.join(", ", Collections.nCopies(11, "a")) + "])", true), metric("a", 1)));
        Map<Instant, Double> samples = new HashMap<>();
        for (int second = 0; second < 100_800; second++) {
            samples.put(START.plusSeconds(second), 1.0);
        }
        AwsException failure = assertThrows(AwsException.class, () -> plan.evaluate(START, START.plusSeconds(100_800),
                metric -> samples, metric -> 100));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void fillRejectsNestingBeyondTheSupportedDepth() {
        String nested = "FILL(".repeat(130) + "a" + ", 0)".repeat(130);
        assertThrows(AwsException.class, () -> new MetricMath(List.of(
                expression("answer", nested, true), metric("a", 60))));
    }

    @Test
    void fillBoundsGeneratedPointsPerSeriesAndPerRequest() {
        MetricMath single = new MetricMath(List.of(expression("answer", "FILL(a, 0)", true), metric("a", 1)));
        assertThrows(AwsException.class, () -> single.evaluate(START, START.plusSeconds(100801),
                metric -> Map.of(), metric -> 100));
        assertEquals(100800, single.evaluate(START, START.plusSeconds(100800),
                metric -> Map.of(), metric -> 100).getFirst().values().size());

        MetricMath many = new MetricMath(List.of(expression("answer",
                String.join(" + ", Collections.nCopies(11, "FILL(a, 0)")), true), metric("a", 1)));
        AwsException failure = assertThrows(AwsException.class, () -> many.evaluate(START,
                START.plusSeconds(100800), metric -> Map.of(), metric -> 100));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void computedPointBudgetCoversChainedReferencesToAFilledSeries() {
        List<MetricDataQuery> queries = new ArrayList<>();
        queries.add(metric("a", 1));
        queries.add(expression("q0", "FILL(a, 0)", false));
        for (int i = 1; i <= 11; i++) {
            queries.add(expression("q" + i, "q" + (i - 1) + " + 0", i == 11));
        }
        MetricMath plan = new MetricMath(queries);
        AwsException failure = assertThrows(AwsException.class, () -> plan.evaluate(START,
                START.plusSeconds(100800), metric -> Map.of(), metric -> 100));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void aMetricOfAnInsightRuleHasThePeriodOfItsQuery() {
        MetricMath plan = new MetricMath(List.of(
                new MetricDataQuery("rule", null, "INSIGHT_RULE_METRIC(\"busy-clients\", 'UniqueContributors')", null,
                        false, 300, null),
                expression("answer", "rule * 2", true)));

        assertEquals(300, plan.alarmPeriod(null));
        MetricDataResult result = plan.evaluate(START.plusSeconds(1), START.plusSeconds(600), metric -> Map.of(),
                metric -> 100, (rule, metric, start, period) -> {
                    assertEquals(List.of("busy-clients", "UniqueContributors", START, 300),
                            List.of(rule, metric, start, period));
                    return Map.of(start, 3.0, start.plusSeconds(period), 0.0);
                }).getFirst();
        assertEquals(List.of(START, START.plusSeconds(300)), result.timestamps());
        assertEquals(List.of(6.0, 0.0), result.values());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "INSIGHT_RULE_METRIC(\"rule\", \"UniqueContributors\") |",
            "INSIGHT_RULE_METRIC(\"rule\", \"UniqueContributors\") | 90",
            "INSIGHT_RULE_METRIC(\"rule\", \"UniqueContributors\") | 0",
            "INSIGHT_RULE_METRIC(\"rule\", \"Contributors\")       | 60",
            "INSIGHT_RULE_METRIC(\"rule\")                         | 60",
            "INSIGHT_RULE_METRIC(rule, \"Sum\")                    | 60"})
    void anInsightRuleMetricNeedsAPeriodARuleAndOneOfItsMetrics(String expression, Integer period) {
        MetricDataQuery query = new MetricDataQuery("answer", null, expression, null, true, period, null);

        AwsException failure = assertThrows(AwsException.class, () -> new MetricMath(List.of(query)));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    @Test
    void fillRefusesAGridStartingBeforeTheSupportedTimeRange() {
        MetricMath plan = new MetricMath(List.of(expression("answer", "FILL(a, 0)", true), metric("a", 7)));
        AwsException failure = assertThrows(AwsException.class, () -> plan.evaluate(Instant.MIN,
                Instant.MIN.plusSeconds(1), metric -> Map.of(), metric -> 100));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
    }

    private static MetricDataQuery metric(String id, int period) {
        return new MetricDataQuery(id, new MetricStat("MathTest", id, List.of(), period, "Sum", null),
                null, null, false);
    }

    private static MetricDataQuery expression(String id, String expression, boolean output) {
        return new MetricDataQuery(id, null, expression, null, output);
    }
}
