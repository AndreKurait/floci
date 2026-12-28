package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataResult;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;
import java.util.stream.DoubleStream;

/** A bounded arithmetic plan shared by metric queries and alarm evaluation. */
final class MetricMath {
    private static final Pattern ID = Pattern.compile("[a-z][a-zA-Z0-9_]*");
    private static final int MAX_DEPTH = 128;
    private static final int MAX_SERIES_POINTS = 100800;
    private static final long MAX_GENERATED_POINTS = 10L * MAX_SERIES_POINTS;
    private static final String BAND = "ANOMALY_DETECTION_BAND";
    private static final String INSIGHT_RULE = "INSIGHT_RULE_METRIC";
    private static final Set<String> INSIGHT_RULE_METRICS = Set.of("UniqueContributors", "MaxContributorValue",
            "SampleCount", "Sum", "Minimum", "Maximum", "Average");
    private static final Set<String> ARITHMETIC = Set.of("+", "-", "*", "/", "^");
    private static final Pattern BAND_EXPRESSION = Pattern.compile("\\s*" + BAND + "\\s*\\(");
    private final Map<String, MetricDataQuery> queries = new LinkedHashMap<>();
    private final Map<String, Node> expressions = new HashMap<>();
    private final Map<String, Shape> shapes = new HashMap<>();
    private final Set<String> quotaMetrics = new HashSet<>();
    private final Set<String> insightRules = new TreeSet<>();
    /** The periods of the functions that make their own data points. */
    private final Map<Node, Integer> periods = new IdentityHashMap<>();
    /** The Period of the query whose expression is being checked, or null. */
    private Integer queryPeriod;
    private int shapeDepth;

    MetricMath(List<MetricDataQuery> input) {
        if (input.size() > 500) {
            throw invalid("A metric data request supports at most 500 queries.");
        }
        for (MetricDataQuery query : input) {
            if (query == null || query.id() == null || query.id().length() > 255
                    || !ID.matcher(query.id()).matches()
                    || queries.putIfAbsent(query.id(), query) != null) {
                throw invalid("Query IDs must be unique and start with a lowercase letter.");
            }
            if ((query.metricStat() == null) == (query.expression() == null)) {
                throw invalid("Each query must contain exactly one MetricStat or Expression.");
            }
            if (query.metricStat() == null) {
                if (query.expression().isEmpty() || query.expression().length() > 2048) {
                    throw invalid("A metric expression must contain between 1 and 2048 characters.");
                }
                expressions.put(query.id(), new Parser(query.expression()).parse());
            } else {
                MetricStat stat = query.metricStat();
                if (stat.namespace() == null || stat.namespace().isBlank()
                        || stat.metricName() == null || stat.metricName().isBlank()
                        || stat.period() <= 0 || stat.stat() == null || stat.stat().isBlank()) {
                    throw invalid("MetricStat requires Namespace, MetricName, a positive Period and Stat.");
                }
                if (!List.of("Average", "Sum", "Minimum", "Maximum", "SampleCount").contains(stat.stat())) {
                    MetricPercentiles.percentile(stat.stat());
                }
            }
        }
        for (String id : queries.keySet()) {
            Shape shape = shape(id, new HashSet<>());
            if (shape.period() == null) {
                throw invalid("The result of query " + id + " must be a time series.");
            }
            if (shape.array() && queries.get(id).returnData()) {
                throw invalid("The returned result of query " + id + " must currently be a single time series.");
            }
            Integer requested = queries.get(id).period();
            if (requested != null && !requested.equals(shape.period())) {
                throw invalid("Query Period must match its metric periods.");
            }
        }
    }

    /** Whether the query is an anomaly detection band. */
    boolean isBand(String id) {
        return expressions.get(id) instanceof Band;
    }

    /** @param band the band that an alarm on an anomaly detection model compares its metric with, or null */
    int alarmPeriod(String band) {
        long metricCount = queries.values().stream().filter(query -> query.metricStat() != null).count();
        if (queries.size() > 20 || metricCount > 10 || queries.size() - metricCount > 10) {
            throw invalid("An alarm supports at most 10 metric queries and 10 expression queries.");
        }
        List<MetricDataQuery> output = queries.values().stream()
                .filter(query -> query.returnData() && !query.id().equals(band)).toList();
        if (output.size() != 1) {
            throw invalid("A metric-math alarm must have exactly one ReturnData query"
                    + (band == null ? "." : " beside its " + BAND + "."));
        }
        if (isBand(output.getFirst().id())) {
            throw invalid("ThresholdMetricId must be the ID of the " + BAND + " function.");
        }
        return shapes.get(output.getFirst().id()).period();
    }

    List<MetricStat> quotaMetrics() {
        return quotaMetrics.stream().map(this::metric).toList();
    }

    /** The Contributor Insights rules that the expressions read, also those of queries that return no data. */
    Set<String> insightRules() {
        return insightRules;
    }

    List<MetricDataResult> evaluate(Instant start, Instant end,
                                    Function<MetricStat, Map<Instant, Double>> readMetric,
                                    ToDoubleFunction<MetricStat> readQuota) {
        return evaluate(start, end, readMetric, readQuota, (rule, metric, from, period) -> Map.of());
    }

    List<MetricDataResult> evaluate(Instant start, Instant end,
                                    Function<MetricStat, Map<Instant, Double>> readMetric,
                                    ToDoubleFunction<MetricStat> readQuota, InsightRuleReader readInsightRule) {
        Evaluation evaluation = new Evaluation(start, end, readMetric, readQuota, readInsightRule);
        List<MetricDataResult> results = new ArrayList<>();
        for (MetricDataQuery query : queries.values()) {
            if (query.returnData()) {
                Map<Instant, Double> samples = new TreeMap<>(evaluation.query(query.id()).samples());
                String label = query.label() != null ? query.label()
                        : query.metricStat() != null ? query.metricStat().metricName() : query.id();
                results.add(new MetricDataResult(query.id(), label, List.copyOf(samples.keySet()),
                        List.copyOf(samples.values()), "Complete"));
            }
        }
        return results;
    }

    /** Reads a metric of a Contributor Insights rule in the periods from {@code start} on. */
    interface InsightRuleReader {
        Map<Instant, Double> read(String rule, String metric, Instant start, int period);
    }

    private Shape shape(String id, Set<String> visiting) {
        MetricDataQuery query = queries.get(id);
        if (query == null) {
            throw invalid("Unknown metric query: " + id);
        }
        if (shapes.containsKey(id)) {
            return shapes.get(id);
        }
        if (!visiting.add(id)) {
            throw invalid("Metric queries contain a cycle at " + id);
        }
        Integer outerPeriod = queryPeriod;
        queryPeriod = query.period();
        Shape result = query.metricStat() == null
                ? nodeShape(expressions.get(id), visiting) : new Shape(query.metricStat().period(), 1, false);
        queryPeriod = outerPeriod;
        visiting.remove(id);
        shapes.put(id, result);
        return result;
    }

    private Shape nodeShape(Node node, Set<String> visiting) {
        if (++shapeDepth > MAX_DEPTH) {
            throw invalid("Metric expression nesting exceeds the supported depth.");
        }
        try {
            return node.shape(this, visiting);
        } finally {
            shapeDepth--;
        }
    }

    private MetricStat metric(String id) {
        MetricDataQuery query = queries.get(id);
        if (query == null || query.metricStat() == null) {
            throw invalid("PERIOD and SERVICE_QUOTA require a metric query: " + id);
        }
        return query.metricStat();
    }

    private List<Node> metricsWith(String part) {
        return queries.values().stream()
                .filter(query -> query.metricStat() != null && query.id().contains(part))
                .<Node>map(query -> new Reference(query.id())).toList();
    }

    /** What an expression yields: a scalar, which has no period, a time series, or an array of time series. */
    private record Shape(Integer period, int depth, boolean array) {
        Shape {
            if (depth > MAX_DEPTH) {
                throw invalid("Metric expression nesting exceeds the supported depth.");
            }
        }

        Shape combine(Shape other) {
            if (period != null && other.period != null && !period.equals(other.period)) {
                throw invalid("Arithmetic currently requires matching metric periods.");
            }
            if (array && other.array) {
                throw invalid("Arithmetic takes at most one array of time series.");
            }
            return new Shape(period == null ? other.period : period, Math.max(depth, other.depth) + 1,
                    array || other.array);
        }
    }

    /** A scalar, a time series, or an array, which has at least one time series. */
    private record Value(Double scalar, Map<Instant, Double> samples, List<Value> array) {
        static Value scalar(double value) {
            return new Value(value, Map.of(), List.of());
        }

        static Value series(Map<Instant, Double> samples) {
            return new Value(null, Map.copyOf(samples), List.of());
        }

        static Value array(List<Value> series) {
            return new Value(null, Map.of(), List.copyOf(series));
        }

        double at(Instant time) {
            return scalar == null ? samples.getOrDefault(time, 0.0) : scalar;
        }

        Value combine(String operator, Value other) {
            if (!array.isEmpty()) {
                return array(array.stream().map(series -> series.combine(operator, other)).toList());
            }
            if (!other.array.isEmpty()) {
                return array(other.array.stream().map(series -> combine(operator, series)).toList());
            }
            if (scalar != null && other.scalar != null) {
                return scalar(calculate(operator, scalar, other.scalar));
            }
            Set<Instant> times = new TreeSet<>(samples.keySet());
            times.addAll(other.samples.keySet());
            Map<Instant, Double> result = new TreeMap<>();
            for (Instant time : times) {
                double value = calculate(operator, at(time), other.at(time));
                if (Double.isFinite(value)) {
                    result.put(time, value);
                }
            }
            return series(result);
        }
    }

    private static double calculate(String operator, double left, double right) {
        return switch (operator) {
            case "+" -> left + right;
            case "-" -> left - right;
            case "*" -> left * right;
            case "/" -> right == 0 ? Double.NaN : left / right;
            case "^" -> Math.pow(left, right);
            default -> Double.isNaN(left) || Double.isNaN(right) ? Double.NaN : holds(operator, left, right) ? 1 : 0;
        };
    }

    private static boolean holds(String operator, double left, double right) {
        return switch (operator) {
            case "==" -> left == right;
            case "!=" -> left != right;
            case "<=" -> left <= right;
            case ">=" -> left >= right;
            case "<" -> left < right;
            case ">" -> left > right;
            case "AND" -> left != 0 && right != 0;
            case "OR" -> left != 0 || right != 0;
            default -> throw invalid("Unsupported operator.");
        };
    }

    private interface Node {
        Shape shape(MetricMath plan, Set<String> visiting);
        Value evaluate(Evaluation evaluation);
    }

    private record Constant(double value) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            return new Shape(null, 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            return Value.scalar(value);
        }
    }

    private record Reference(String id) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            if (plan.isBand(id)) {
                throw invalid("Expressions on the result of " + BAND + " are not currently supported.");
            }
            Shape shape = plan.shape(id, visiting);
            return new Shape(shape.period(), shape.depth() + 1, shape.array());
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            return evaluation.query(id);
        }
    }

    private record Binary(String operator, Node left, Node right) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Shape first = plan.nodeShape(left, visiting);
            Shape second = plan.nodeShape(right, visiting);
            if (!ARITHMETIC.contains(operator) && (first.array() || second.array())) {
                throw invalid(operator + " takes single time series and scalars only.");
            }
            return first.combine(second);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            return evaluation.charge(left.evaluate(evaluation).combine(operator, right.evaluate(evaluation)));
        }
    }

    private record MetricFunction(String name, String id) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            MetricStat metric = plan.metric(id);
            if ("SERVICE_QUOTA".equals(name)) {
                plan.quotaMetrics.add(id);
                return new Shape(metric.period(), 1, false);
            }
            return new Shape(null, 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            MetricStat metric = evaluation.metric(id);
            return "PERIOD".equals(name) ? Value.scalar(metric.period()) : evaluation.quota(metric);
        }
    }

    /** INSIGHT_RULE_METRIC(rule, metric): it has the Period of its query, because a rule has none of its own. */
    private record InsightRuleMetric(String rule, String metric) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Integer period = plan.queryPeriod;
            if (period == null || period < 60 || period > 86400 || period % 60 != 0) {
                throw invalid(INSIGHT_RULE + " requires a query with a Period that is a multiple of 60 seconds, from 60 "
                        + "to 86400.");
            }
            plan.periods.put(this, period);
            plan.insightRules.add(rule);
            return new Shape(period, 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            return evaluation.insightRule(this);
        }
    }

    /** The band of expected values around a time series, for an alarm. Floci trains no model that gives it values. */
    private record Band(Node series) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Shape shape = plan.nodeShape(series, visiting);
            if (shape.period() == null || shape.array()) {
                throw invalid(BAND + " requires a single time series.");
            }
            return new Shape(shape.period(), shape.depth() + 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            throw invalid("Unsupported metric math function: " + BAND);
        }
    }

    /** Time series in brackets. An array among them adds its own series. */
    private record SeriesArray(List<Node> elements) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Integer period = null;
            int depth = 0;
            for (Node element : elements) {
                Shape shape = plan.nodeShape(element, visiting);
                if (shape.period() == null) {
                    throw invalid("An array in a metric expression takes time series only.");
                }
                if (period != null && !period.equals(shape.period())) {
                    throw invalid("An array currently requires matching metric periods.");
                }
                period = shape.period();
                depth = Math.max(depth, shape.depth());
            }
            return new Shape(period, depth + 1, true);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            List<Value> series = new ArrayList<>();
            for (Node element : elements) {
                Value value = element.evaluate(evaluation);
                if (value.array().isEmpty()) {
                    series.add(value);
                } else {
                    series.addAll(value.array());
                }
            }
            return evaluation.charge(Value.array(series));
        }
    }

    /** METRICS(): the metrics of the request, without its expressions, whose ID contains {@code part}. */
    private record Metrics(String part) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            List<Node> metrics = plan.metricsWith(part);
            if (metrics.isEmpty()) {
                throw invalid("METRICS(\"" + part + "\") matches no metric of the request.");
            }
            return plan.nodeShape(new SeriesArray(metrics), visiting);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            return new SeriesArray(evaluation.metricsWith(part)).evaluate(evaluation);
        }
    }

    /**
     * IF(condition, then, otherwise): a value for each data point of the condition, or, when the condition is a scalar,
     * the whole series it chooses. A value that is missing in a chosen series is 0, except beside a scalar
     * {@code then}, where AWS drops the data point. Without {@code otherwise} the data points for which the condition is
     * false are dropped.
     */
    private record If(Node condition, Node then, Node otherwise) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Shape shape = plan.nodeShape(condition, visiting);
            boolean chooses = shape.period() == null;
            for (Node node : otherwise == null ? List.of(then) : List.of(then, otherwise)) {
                Shape value = plan.nodeShape(node, visiting);
                if (shape.array() || value.array()) {
                    throw invalid("IF takes single time series and scalars only.");
                }
                if (chooses && value.period() == null) {
                    throw invalid("IF with a scalar as its condition takes time series as its values.");
                }
                shape = shape.combine(value);
            }
            return shape;
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            Value decides = condition.evaluate(evaluation);
            Value chosen = then.evaluate(evaluation);
            Value other = otherwise == null ? null : otherwise.evaluate(evaluation);
            if (decides.scalar() != null) {
                Value series = decides.scalar() != 0 ? chosen : other;
                return series == null || Double.isNaN(decides.scalar()) ? Value.series(Map.of()) : series;
            }
            Map<Instant, Double> result = new HashMap<>();
            decides.samples().forEach((time, decision) -> {
                Value source = decision != 0 ? chosen : other;
                boolean dropped = source == null || (source == other && chosen.scalar() != null
                        && other.scalar() == null && !other.samples().containsKey(time));
                double value = dropped ? Double.NaN : source.at(time);
                if (Double.isFinite(value)) {
                    result.put(time, value);
                }
            });
            return evaluation.charge(Value.series(result));
        }
    }

    private enum Statistic {
        AVG, MAX, MIN, SUM;

        /** Over {@code values}, of which {@code expected} would be there if none was missing. NaN when there is none. */
        double of(Collection<Double> values, int expected) {
            DoubleStream present = values.stream().mapToDouble(Double::doubleValue);
            return switch (this) {
                case AVG -> values.isEmpty() ? Double.NaN : present.sum() / expected;
                case MAX -> present.max().orElse(Double.NaN);
                case MIN -> present.min().orElse(Double.NaN);
                case SUM -> values.isEmpty() ? Double.NaN : present.sum();
            };
        }
    }

    /**
     * AVG, MAX, MIN or SUM: of one time series the scalar over all its data points, and of an array the time series over
     * the values its series have for each data point. AVG takes a series without a value there as 0.
     */
    private record Aggregation(Statistic statistic, Node input) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Shape shape = plan.nodeShape(input, visiting);
            if (shape.period() == null) {
                throw invalid(statistic + " requires a time series or an array of time series.");
            }
            return new Shape(shape.array() ? shape.period() : null, shape.depth() + 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            Value value = input.evaluate(evaluation);
            if (value.array().isEmpty()) {
                return Value.scalar(statistic.of(value.samples().values(), value.samples().size()));
            }
            Map<Instant, List<Double>> present = new HashMap<>();
            for (Value series : value.array()) {
                series.samples().forEach((time, sample) ->
                        present.computeIfAbsent(time, ignored -> new ArrayList<>()).add(sample));
            }
            Map<Instant, Double> result = new HashMap<>();
            present.forEach((time, samples) -> {
                double sample = statistic.of(samples, value.array().size());
                if (Double.isFinite(sample)) {
                    result.put(time, sample);
                }
            });
            return evaluation.charge(Value.series(result));
        }
    }

    private enum FillMode { CONSTANT, REPEAT, LINEAR }

    private record Fill(Node series, FillMode mode, Node filler) implements Node {
        @Override
        public Shape shape(MetricMath plan, Set<String> visiting) {
            Shape shape = plan.nodeShape(series, visiting);
            if (shape.period() == null || shape.array()) {
                throw invalid("FILL requires a single time series as its first argument.");
            }
            int depth = shape.depth();
            if (filler != null) {
                Shape fillerShape = plan.nodeShape(filler, visiting);
                if (fillerShape.period() != null) {
                    throw invalid("FILL of a single time series accepts a scalar, REPEAT or LINEAR filler.");
                }
                depth = Math.max(depth, fillerShape.depth());
            }
            plan.periods.put(this, shape.period());
            return new Shape(shape.period(), depth + 1, false);
        }

        @Override
        public Value evaluate(Evaluation evaluation) {
            TreeMap<Instant, Double> actual = new TreeMap<>(series.evaluate(evaluation).samples());
            List<Instant> grid = evaluation.grid(evaluation.period(this));
            Map<Instant, Double> result = new TreeMap<>(actual);
            double constant = mode == FillMode.CONSTANT ? filler.evaluate(evaluation).scalar() : Double.NaN;
            if (mode == FillMode.CONSTANT && !Double.isFinite(constant)) {
                return evaluation.charge(Value.series(result));
            }
            for (Instant time : grid) {
                if (actual.containsKey(time)) {
                    continue;
                }
                Map.Entry<Instant, Double> before = actual.lowerEntry(time);
                Map.Entry<Instant, Double> after = actual.higherEntry(time);
                if (mode == FillMode.CONSTANT) {
                    result.put(time, constant);
                } else if (mode == FillMode.REPEAT && before != null) {
                    result.put(time, before.getValue());
                } else if (mode == FillMode.LINEAR && before != null && after != null) {
                    double span = after.getKey().getEpochSecond() - before.getKey().getEpochSecond();
                    double offset = time.getEpochSecond() - before.getKey().getEpochSecond();
                    result.put(time, before.getValue() + (after.getValue() - before.getValue()) * offset / span);
                }
            }
            return evaluation.charge(Value.series(result));
        }
    }

    private final class Evaluation {
        private final Instant start;
        private final Instant end;
        private final Function<MetricStat, Map<Instant, Double>> readMetric;
        private final ToDoubleFunction<MetricStat> readQuota;
        private final InsightRuleReader readInsightRule;
        private final Map<String, Value> values = new HashMap<>();
        private final Map<Integer, List<Instant>> grids = new HashMap<>();
        private long computedPoints;

        Evaluation(Instant start, Instant end, Function<MetricStat, Map<Instant, Double>> readMetric,
                   ToDoubleFunction<MetricStat> readQuota, InsightRuleReader readInsightRule) {
            this.start = start;
            this.end = end;
            this.readMetric = readMetric;
            this.readQuota = readQuota;
            this.readInsightRule = readInsightRule;
        }

        MetricStat metric(String id) {
            return MetricMath.this.metric(id);
        }

        List<Node> metricsWith(String part) {
            return MetricMath.this.metricsWith(part);
        }

        int period(Node node) {
            return periods.get(node);
        }

        /** Every period start in [start, end) on the grid that metric buckets use, which begins at the start. */
        List<Instant> grid(int period) {
            List<Instant> grid = grids.get(period);
            if (grid == null) {
                long first = CloudWatchMetricsService.firstPeriod(start, period);
                long last = end.minusNanos(1).getEpochSecond();
                if (first < Instant.MIN.getEpochSecond()) {
                    throw invalid("StartTime is outside the supported time range.");
                }
                long count = last < first ? 0 : Math.floorDiv(last - first, period) + 1;
                if (count > MAX_SERIES_POINTS) {
                    throw invalid("Generated time series currently support at most " + MAX_SERIES_POINTS
                            + " points per request.");
                }
                List<Instant> times = new ArrayList<>((int) count);
                for (long index = 0; index < count; index++) {
                    times.add(Instant.ofEpochSecond(first + index * period));
                }
                grid = List.copyOf(times);
                grids.put(period, grid);
            }
            return grid;
        }

        /** Counts every series an expression computes, so chained references cannot multiply the work. */
        Value charge(Value value) {
            computedPoints += value.samples().size();
            for (Value series : value.array()) {
                computedPoints += series.samples().size();
            }
            if (computedPoints > MAX_GENERATED_POINTS) {
                throw invalid("Metric math currently supports at most " + MAX_GENERATED_POINTS
                        + " computed points across a request.");
            }
            return value;
        }

        Value query(String id) {
            if (values.containsKey(id)) {
                return values.get(id);
            }
            MetricDataQuery query = queries.get(id);
            Value result = query.metricStat() == null
                    ? expressions.get(id).evaluate(this) : Value.series(readMetric.apply(query.metricStat()));
            values.put(id, result);
            return result;
        }

        Value insightRule(InsightRuleMetric node) {
            int period = period(node);
            List<Instant> grid = grid(period);
            return charge(Value.series(grid.isEmpty() ? Map.of()
                    : readInsightRule.read(node.rule(), node.metric(), grid.getFirst(), period)));
        }

        Value quota(MetricStat metric) {
            double quota = readQuota.applyAsDouble(metric);
            if (!Double.isFinite(quota) || quota <= 0) {
                throw invalid("The service quota must be a positive finite number.");
            }
            Map<Instant, Double> samples = new TreeMap<>();
            for (Instant time : grid(metric.period())) {
                samples.put(time, quota);
            }
            return charge(Value.series(samples));
        }
    }

    private static final class Parser {
        /** The longer ones first, because "<" begins "<=", too. */
        private static final List<String> COMPARISONS = List.of("==", "!=", "<=", ">=", "<", ">");
        private final String text;
        private int position;
        private int depth;
        private int nodes;

        Parser(String text) {
            this.text = text;
        }

        Node parse() {
            Node result = BAND_EXPRESSION.matcher(text).lookingAt() ? band() : expression();
            whitespace();
            if (position != text.length()) {
                throw invalid("Unsupported metric expression near offset " + position);
            }
            return result;
        }

        private Node expression() {
            Node result = conjunction();
            while (take("||") || takeWord("OR")) {
                result = node(new Binary("OR", result, conjunction()));
            }
            return result;
        }

        private Node conjunction() {
            Node result = comparison();
            while (take("&&") || takeWord("AND")) {
                result = node(new Binary("AND", result, comparison()));
            }
            return result;
        }

        private Node comparison() {
            Node result = sum();
            for (String operator : COMPARISONS) {
                if (take(operator)) {
                    return node(new Binary(operator, result, sum()));
                }
            }
            return result;
        }

        private Node sum() {
            Node result = product();
            while (true) {
                if (take('+')) {
                    result = node(new Binary("+", result, product()));
                } else if (take('-')) {
                    result = node(new Binary("-", result, product()));
                } else {
                    return result;
                }
            }
        }

        private Node product() {
            Node result = unary();
            while (true) {
                if (take('*')) {
                    result = node(new Binary("*", result, unary()));
                } else if (take('/')) {
                    result = node(new Binary("/", result, unary()));
                } else {
                    return result;
                }
            }
        }

        private Node unary() {
            if (++depth > MAX_DEPTH) {
                throw invalid("Metric expression nesting exceeds the supported depth.");
            }
            try {
                if (take('+')) {
                    return unary();
                }
                if (take('-')) {
                    return node(new Binary("-", node(new Constant(0)), unary()));
                }
                Node result = primary();
                return take('^') ? node(new Binary("^", result, unary())) : result;
            } finally {
                depth--;
            }
        }

        private Node primary() {
            if (take('(')) {
                Node result = expression();
                require(')');
                return result;
            }
            if (take('[')) {
                List<Node> elements = new ArrayList<>();
                do {
                    elements.add(expression());
                } while (take(','));
                require(']');
                return node(new SeriesArray(List.copyOf(elements)));
            }
            whitespace();
            int start = position;
            if (position < text.length() && (Character.isDigit(text.charAt(position))
                    || text.charAt(position) == '.')) {
                while (position < text.length()) {
                    char next = text.charAt(position);
                    if (Character.isDigit(next) || next == '.' || next == 'e' || next == 'E'
                            || ((next == '+' || next == '-') && position > start
                            && (text.charAt(position - 1) == 'e' || text.charAt(position - 1) == 'E'))) {
                        position++;
                    } else {
                        break;
                    }
                }
                try {
                    double value = Double.parseDouble(text.substring(start, position));
                    if (Double.isFinite(value)) {
                        return node(new Constant(value));
                    }
                } catch (NumberFormatException ignored) {
                    // Report the same protocol error for every malformed numeric literal.
                }
                throw invalid("Invalid numeric literal in metric expression.");
            }
            String identifier = identifier();
            if (take('(')) {
                if ("FILL".equals(identifier)) {
                    return fill();
                }
                if ("IF".equals(identifier)) {
                    return choice();
                }
                if ("METRICS".equals(identifier)) {
                    String part = take(')') ? "" : string();
                    if (!part.isEmpty()) {
                        require(')');
                    }
                    return node(new Metrics(part));
                }
                if (INSIGHT_RULE.equals(identifier)) {
                    return insightRule();
                }
                for (Statistic statistic : Statistic.values()) {
                    if (statistic.name().equals(identifier)) {
                        Node input = expression();
                        require(')');
                        return node(new Aggregation(statistic, input));
                    }
                }
                if (!"PERIOD".equals(identifier) && !"SERVICE_QUOTA".equals(identifier)) {
                    throw invalid("Unsupported metric math function: " + identifier);
                }
                String argument = identifier();
                require(')');
                return node(new MetricFunction(identifier, argument));
            }
            return node(new Reference(identifier));
        }

        /** The band as a whole expression: its series and, if given, the number of standard deviations, a constant. */
        private Node band() {
            identifier();
            require('(');
            Node series = expression();
            if (take(',') && !(sum() instanceof Constant(double width) && width > 0)) {
                throw invalid(BAND + " takes a positive number of standard deviations.");
            }
            require(')');
            return node(new Band(series));
        }

        private Node insightRule() {
            String rule = string();
            require(',');
            String metric = string();
            require(')');
            if (!INSIGHT_RULE_METRICS.contains(metric)) {
                throw invalid(INSIGHT_RULE + " takes one of the metrics "
                        + String.join(", ", new TreeSet<>(INSIGHT_RULE_METRICS)) + ".");
            }
            return node(new InsightRuleMetric(rule, metric));
        }

        private Node choice() {
            Node condition = expression();
            require(',');
            Node then = expression();
            Node otherwise = take(',') ? expression() : null;
            require(')');
            return node(new If(condition, then, otherwise));
        }

        private Node fill() {
            Node series = expression();
            require(',');
            for (FillMode mode : List.of(FillMode.REPEAT, FillMode.LINEAR)) {
                int start = position;
                whitespace();
                String keyword = mode.name();
                int after = position + keyword.length();
                if (text.startsWith(keyword, position) && (after == text.length()
                        || !(Character.isLetterOrDigit(text.charAt(after)) || text.charAt(after) == '_'))) {
                    position = after;
                    if (take(')')) {
                        return node(new Fill(series, mode, null));
                    }
                }
                position = start;
            }
            Node filler = expression();
            require(')');
            return node(new Fill(series, FillMode.CONSTANT, filler));
        }

        /** A string of at least one character, in single or double quotes. */
        private String string() {
            whitespace();
            char quote = position < text.length() ? text.charAt(position) : ' ';
            int end = quote == '"' || quote == '\'' ? text.indexOf(quote, position + 1) : -1;
            if (end <= position + 1) {
                throw invalid("Expected a string in quotes near offset " + position);
            }
            String value = text.substring(position + 1, end);
            position = end + 1;
            return value;
        }

        private String identifier() {
            whitespace();
            int start = position;
            while (position < text.length()
                    && (Character.isLetterOrDigit(text.charAt(position)) || text.charAt(position) == '_')) {
                position++;
            }
            if (position == start) {
                throw invalid("Expected a metric identifier near offset " + position);
            }
            return text.substring(start, position);
        }

        private Node node(Node node) {
            if (++nodes > 512) {
                throw invalid("Metric expression exceeds the supported node count.");
            }
            return node;
        }

        private void whitespace() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }

        private boolean take(char value) {
            whitespace();
            if (position < text.length() && text.charAt(position) == value) {
                position++;
                return true;
            }
            return false;
        }

        private boolean take(String value) {
            whitespace();
            boolean found = text.startsWith(value, position);
            position += found ? value.length() : 0;
            return found;
        }

        private boolean takeWord(String word) {
            whitespace();
            int after = position + word.length();
            return (after >= text.length() || !(Character.isLetterOrDigit(text.charAt(after)) || text.charAt(after) == '_'))
                    && take(word);
        }

        private void require(char value) {
            if (!take(value)) {
                throw invalid("Expected '" + value + "' near offset " + position);
            }
        }
    }

    private static CloudWatchMetricsException invalid(String message) {
        return CloudWatchMetricsException.invalidParameterValue(message);
    }
}
