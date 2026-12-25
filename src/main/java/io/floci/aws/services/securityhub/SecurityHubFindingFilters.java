package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The attributes of a finding that GetFindings, insights and automation rules filter, sort and group by, each named
 * after the place in the finding that holds it: {@code ResourceAwsEc2InstanceVpcId} is
 * {@code Resources[].Details.AwsEc2Instance.VpcId}. An attribute in a list has every value of the list.
 *
 * <p>How filters of one attribute go together is what the API Reference's StringFilter and MapFilter say: one of those
 * that ask for a value has to match and none of those that exclude one may. It says nothing of a finding without the
 * attribute, which matches no filter but a map's that excludes a value.
 */
final class SecurityHubFindingFilters {

    private static final int MAX_VALUES = 20;
    /** The attributes of which an automation rule may give more values, as AutomationRulesFindingFilters says. */
    private static final Set<String> LONG_CRITERIA = Set.of("AwsAccountId", "GeneratorId", "ResourceId", "Title");
    private static final int MAX_LONG_CRITERIA = 100;

    /** The place each beginning of an attribute's name stands for, the longest that fits deciding. */
    private static final List<Map.Entry<String, String>> PLACES = Stream.of(
            Map.entry("Compliance", "Compliance"),
            Map.entry("ComplianceSecurityControlParameters", "Compliance.SecurityControlParameters"),
            Map.entry("FindingProviderFields", "FindingProviderFields"),
            Map.entry("FindingProviderFieldsRelatedFindings", "FindingProviderFields.RelatedFindings"),
            Map.entry("FindingProviderFieldsSeverity", "FindingProviderFields.Severity"),
            Map.entry("Malware", "Malware"),
            Map.entry("Network", "Network"),
            Map.entry("Note", "Note"),
            Map.entry("Process", "Process"),
            Map.entry("Recommendation", "Remediation.Recommendation"),
            Map.entry("RelatedFindings", "RelatedFindings"),
            Map.entry("Resource", "Resources"),
            Map.entry("ResourceAwsEc2Instance", "Resources.Details.AwsEc2Instance"),
            Map.entry("ResourceAwsIamAccessKey", "Resources.Details.AwsIamAccessKey"),
            Map.entry("ResourceAwsIamUser", "Resources.Details.AwsIamUser"),
            Map.entry("ResourceAwsS3Bucket", "Resources.Details.AwsS3Bucket"),
            Map.entry("ResourceContainer", "Resources.Details.Container"),
            Map.entry("ResourceDetails", "Resources.Details"),
            Map.entry("ResourceOwnerAccount", "Resources.Owner.Account"),
            Map.entry("ResourceOwnerOrg", "Resources.Owner.Org"),
            Map.entry("Severity", "Severity"),
            Map.entry("ThreatIntelIndicator", "ThreatIntelIndicators"),
            Map.entry("Vulnerabilities", "Vulnerabilities"),
            Map.entry("Workflow", "Workflow"))
            .sorted(Comparator.comparingInt(place -> -place.getKey().length())).toList();
    /** The attributes whose name isn't their place's. */
    private static final Map<String, String> PLAIN = Map.of("Type", "Types", "WorkflowState", "WorkflowState",
            "ComplianceAssociatedStandardsId", "Compliance.AssociatedStandards.StandardsId");
    private static final List<String> SEVERITIES = List.of("INFORMATIONAL", "LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> EXCLUDING = Set.of("NOT_EQUALS", "PREFIX_NOT_EQUALS", "NOT_CONTAINS");
    /** The formats of the API Reference's "Timestamps". */
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE).appendLiteral('T').appendPattern("HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .appendPattern("[XXX][X]").toFormatter(Locale.ROOT);

    private SecurityHubFindingFilters() {
    }

    /**
     * What chooses the findings that match every attribute of {@code filters}, its date ranges counted back from
     * {@code now}.
     *
     * @param criteria whether they are an automation rule's, which look at fewer attributes, but may use CONTAINS and
     *                 NOT_CONTAINS
     */
    static Predicate<JsonNode> matching(JsonNode filters, Instant now, boolean criteria) {
        List<Predicate<JsonNode>> attributes = new ArrayList<>();
        for (Map.Entry<String, JsonNode> filter : filters.properties()) {
            String attribute = filter.getKey();
            JsonNode values = filter.getValue();
            int most = criteria && LONG_CRITERIA.contains(attribute) ? MAX_LONG_CRITERIA : MAX_VALUES;
            if (!values.isArray() || values.isEmpty() || values.size() > most) {
                throw invalid(attribute + " must contain between 1 and " + most + " filter values.");
            }
            if (criteria && !SecurityHubRequestShapes.isCriterion(attribute)) {
                throw invalid(attribute + " is no criterion of an automation rule.");
            }
            attributes.add(switch (kind(attribute)) {
                case "StringFilterList" -> strings(attribute, values, criteria);
                case "MapFilterList" -> maps(attribute, values, criteria);
                case "NumberFilterList" -> anyOf(attribute, values, SecurityHubFindingFilters::number);
                case "DateFilterList" -> anyOf(attribute, values, filtered -> date(attribute, filtered, now));
                case "IpFilterList" -> anyOf(attribute, values, filtered -> address(attribute, filtered));
                case "BooleanFilterList" -> finding -> values.valueStream().anyMatch(value ->
                        value.path("Value").booleanValue(false) == value(finding, attribute).booleanValue(false));
                default -> keywords(attribute, values);
            });
        }
        return finding -> attributes.stream().allMatch(attribute -> attribute.test(finding));
    }

    /** The order {@code criteria} put findings in, one without the attribute after those that have it. */
    static Comparator<JsonNode> order(JsonNode criteria) {
        Comparator<JsonNode> order = (one, other) -> 0;
        for (JsonNode criterion : criteria) {
            String attribute = text(criterion, "Field");
            if (attribute == null) {
                throw invalid("SortCriteria requires a Field.");
            }
            String kind = kind(attribute);
            Comparator<Comparable<Object>> values = "desc".equals(text(criterion, "SortOrder"))
                    ? Comparator.reverseOrder() : Comparator.naturalOrder();
            order = order.thenComparing(finding -> sortable(attribute, kind, value(finding, attribute)),
                    Comparator.nullsLast(values));
        }
        return order;
    }

    /** The different values a finding has of the attribute an insight groups by. */
    static List<String> groups(JsonNode finding, String attribute) {
        return values(finding, attribute).stream().filter(JsonNode::isValueNode).map(JsonNodes::asText).distinct()
                .toList();
    }

    /** Refuses the name of no attribute. */
    static void requireAttribute(String attribute) {
        kind(attribute);
    }

    private static String kind(String attribute) {
        String kind = SecurityHubRequestShapes.filterKind(attribute);
        if (kind == null) {
            throw invalid("Filter " + attribute + " is not supported.");
        }
        return kind;
    }

    private static Predicate<JsonNode> strings(String attribute, JsonNode filters, boolean contains) {
        List<Condition> conditions = conditions(attribute, filters, contains);
        return finding -> {
            List<String> values = values(finding, attribute).stream().filter(JsonNode::isString)
                    .map(JsonNodes::asText).toList();
            return !values.isEmpty() && conditionsHold(conditions, condition -> values.stream()
                    .anyMatch(condition::names));
        };
    }

    private static Predicate<JsonNode> maps(String attribute, JsonNode filters, boolean contains) {
        List<Condition> conditions = conditions(attribute, filters, contains);
        return finding -> conditionsHold(conditions, condition -> values(finding, attribute).stream()
                .map(map -> map.path(condition.key())).filter(JsonNode::isString)
                .anyMatch(value -> condition.names(JsonNodes.asText(value))));
    }

    private static boolean conditionsHold(List<Condition> conditions, Predicate<Condition> named) {
        List<Condition> asking = conditions.stream().filter(condition -> !condition.excludes()).toList();
        return (asking.isEmpty() || asking.stream().anyMatch(named))
                && conditions.stream().filter(Condition::excludes).noneMatch(named);
    }

    /** One filter of an attribute: {@code key} is a map's, {@code comparison} how its value is compared. */
    private record Condition(String key, String comparison, String value) {

        boolean excludes() {
            return EXCLUDING.contains(comparison);
        }

        /** Whether {@code found} is what the filter asks for, or what it excludes. */
        boolean names(String found) {
            return switch (comparison) {
                case "EQUALS", "NOT_EQUALS" -> found.equals(value);
                case "PREFIX", "PREFIX_NOT_EQUALS" -> found.startsWith(value);
                default -> found.contains(value);
            };
        }
    }

    private static List<Condition> conditions(String attribute, JsonNode filters, boolean contains) {
        boolean map = "MapFilterList".equals(kind(attribute));
        List<Condition> conditions = new ArrayList<>();
        for (JsonNode filter : filters) {
            String value = text(filter, "Value");
            String key = text(filter, "Key");
            String comparison = Optional.ofNullable(text(filter, "Comparison")).orElse("EQUALS");
            boolean known = switch (comparison) {
                case "EQUALS", "NOT_EQUALS" -> true;
                case "PREFIX", "PREFIX_NOT_EQUALS" -> !map;
                case "CONTAINS", "NOT_CONTAINS" -> contains;
                default -> false;
            };
            if (value == null || value.isEmpty() || map && key == null || !known) {
                throw invalid(attribute + " requires a " + (map ? "Key and a " : "") + "nonempty Value and "
                        + "EQUALS, NOT_EQUALS" + (map ? "" : ", PREFIX, PREFIX_NOT_EQUALS")
                        + (contains ? ", CONTAINS or NOT_CONTAINS." : "."));
            }
            conditions.add(new Condition(key, comparison, value));
        }
        Set<String> used = Set.copyOf(conditions.stream().map(Condition::comparison).toList());
        boolean mixed = used.size() > 1 && (used.contains("CONTAINS") || used.contains("NOT_CONTAINS"));
        if (mixed || used.contains("EQUALS") && used.stream().anyMatch(EXCLUDING::contains)) {
            throw invalid(attribute + " cannot combine " + String.join(", ", used.stream().sorted().toList()) + ".");
        }
        return conditions;
    }

    /** One of {@code filters} has to match one of the attribute's values. */
    private static Predicate<JsonNode> anyOf(String attribute, JsonNode filters,
                                             Function<JsonNode, Predicate<JsonNode>> read) {
        List<Predicate<JsonNode>> conditions = filters.valueStream().map(read).toList();
        return finding -> values(finding, attribute).stream()
                .anyMatch(value -> conditions.stream().anyMatch(condition -> condition.test(value)));
    }

    private static Predicate<JsonNode> number(JsonNode filter) {
        return value -> value.isNumber() && filter.properties().stream().allMatch(bound -> {
            int compared = Double.compare(value.doubleValue(), bound.getValue().doubleValue());
            return switch (bound.getKey()) {
                case "Eq" -> compared == 0;
                case "Gte" -> compared >= 0;
                case "Gt" -> compared > 0;
                case "Lte" -> compared <= 0;
                case "Lt" -> compared < 0;
                default -> true;
            };
        });
    }

    private static Predicate<JsonNode> date(String attribute, JsonNode filter, Instant now) {
        Instant start = bound(attribute, filter, "Start");
        Instant end = bound(attribute, filter, "End");
        JsonNode range = filter.path("DateRange");
        Instant since = range.has("Value") ? now.minus(Duration.ofDays(JsonNodes.asLong(range.get("Value"), 0)))
                : null;
        boolean older = "OLDER_THAN".equals(text(range, "Comparison"));
        return value -> {
            Instant time = time(JsonNodes.asText(value, "")).orElse(null);
            return time != null && (start == null || !time.isBefore(start)) && (end == null || !time.isAfter(end))
                    && (since == null || (older ? time.isBefore(since) : !time.isBefore(since) && !time.isAfter(now)));
        };
    }

    private static Instant bound(String attribute, JsonNode filter, String member) {
        String text = text(filter, member);
        return text == null ? null : time(text).orElseThrow(() -> invalid(attribute + "." + member
                + " must be an ISO 8601 timestamp."));
    }

    private static Optional<Instant> time(String text) {
        try {
            return Optional.of(OffsetDateTime.parse(text, TIMESTAMP).toInstant());
        } catch (DateTimeException notATimestamp) {
            return Optional.empty();
        }
    }

    private static Predicate<JsonNode> address(String attribute, JsonNode filter) {
        String cidr = Optional.ofNullable(text(filter, "Cidr")).orElse("");
        String network = CidrCanonicalizer.canonicalize(cidr)
                .orElseThrow(() -> invalid(attribute + " requires a valid Cidr."));
        String prefix = cidr.substring(cidr.indexOf('/'));
        // An address is in the network when the network of that size around it is the same one.
        return value -> CidrCanonicalizer.canonicalize(JsonNodes.asText(value, "") + prefix)
                .filter(network::equals).isPresent();
    }

    private static Predicate<JsonNode> keywords(String attribute, JsonNode filters) {
        List<String> keywords = conditions(attribute, filters, false).stream()
                .map(condition -> condition.value().toLowerCase(Locale.ROOT)).toList();
        return finding -> keywords.stream().anyMatch(keyword -> mentions(finding, keyword));
    }

    private static boolean mentions(JsonNode node, String keyword) {
        return node.isContainer() ? node.valueStream().anyMatch(child -> mentions(child, keyword))
                : JsonNodes.asText(node, "").toLowerCase(Locale.ROOT).contains(keyword);
    }

    @SuppressWarnings("unchecked")
    private static Comparable<Object> sortable(String attribute, String kind, JsonNode value) {
        if (value.isMissingNode()) {
            return null;
        }
        Object key = switch (kind) {
            case "NumberFilterList" -> value.isNumber() ? value.doubleValue() : null;
            case "DateFilterList" -> time(JsonNodes.asText(value, "")).orElse(null);
            default -> attribute.endsWith("SeverityLabel")
                    ? Integer.valueOf(SEVERITIES.indexOf(JsonNodes.asText(value, "")))
                    : value.isValueNode() ? JsonNodes.asText(value) : null;
        };
        return (Comparable<Object>) key;
    }

    private static JsonNode value(JsonNode finding, String attribute) {
        List<JsonNode> values = values(finding, attribute);
        return values.isEmpty() ? MissingNode.getInstance() : values.getFirst();
    }

    /** Every value the attribute has in the finding. */
    private static List<JsonNode> values(JsonNode finding, String attribute) {
        List<JsonNode> found = List.of(finding);
        for (String member : path(attribute)) {
            found = found.stream().map(node -> node.path(member))
                    .flatMap(node -> node.isArray() ? node.valueStream() : Stream.of(node))
                    .filter(node -> !node.isMissingNode() && !node.isNull()).toList();
        }
        return found;
    }

    private static List<String> path(String attribute) {
        String plain = PLAIN.get(attribute);
        if (plain != null) {
            return List.of(plain.split("\\."));
        }
        return PLACES.stream().filter(place -> attribute.length() > place.getKey().length()
                        && attribute.startsWith(place.getKey())).findFirst()
                .map(place -> List.of((place.getValue() + "." + attribute.substring(place.getKey().length()))
                        .split("\\.")))
                .orElse(List.of(attribute));
    }

    private static String text(JsonNode node, String member) {
        JsonNode value = node.path(member);
        return value.isString() ? value.stringValue() : null;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }
}
