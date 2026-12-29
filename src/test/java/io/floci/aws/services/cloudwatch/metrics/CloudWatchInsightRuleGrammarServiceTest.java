package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Report;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchInsightRuleGrammarServiceTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String GROUP = "/example/service";
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final String SIMPLE = """
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},
             "LogGroupNames":["/example/service"],"LogFormat":"JSON",
             "Contribution":{"Keys":["$.client"],"Filters":[]},"AggregateOn":"Count"}
            """;
    private static final String MULTI = """
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},
             "LogGroupNames":["/example/service*"],"LogFormat":"JSON",
             "Contribution":{
               "Keys":["$.request.headers[0].name","$.request.status","$.tenant","$.zone"],
               "Filters":[
                 {"Match":"$.request.status","StartsWith":["4","5","x0","x1","x2","x3","x4","x5","x6","x7"]},
                 {"Match":"$.request.method","StartsWith":["GET","POST"]},
                 {"Match":"$.stage","StartsWith":["prod"]},
                 {"Match":"$.request.path","StartsWith":["/api"]}]},
             "AggregateOn":"Count"}
            """;
    private static final String MATCH = """
            {"request":{"headers":[{"name":"agent"},{"name":"other"}],
                        "status":500,"method":"GET","path":"/api/items"},
             "tenant":"example","zone":"west","stage":"production"}
            """;

    @Test
    void fourKeysFourAndFiltersAndTenOrPrefixesCountNestedArrayCombinations() {
        InsightRuleService service = service(new InMemoryStorage<>(), ACCOUNT);
        service.put("rule", "ENABLED", MULTI, false, Map.of(), REGION);
        ingest(service, GROUP, List.of(MATCH, MATCH.replace("\"status\":500", "\"status\":400")));
        Report before = report(service);
        assertEquals(2, before.aggregateValue());
        assertEquals(2, before.uniqueCount());
        assertEquals(Set.of(List.of("agent", "400", "example", "west"),
                        List.of("agent", "500", "example", "west")),
                Set.copyOf(before.contributors().stream().map(InsightRuleReportService.Contributor::keys).toList()));
        ingest(service, GROUP, List.of(
                MATCH.replace("\"status\":500", "\"status\":200"),
                MATCH.replace("\"GET\"", "\"get\""),
                MATCH.replace("\"production\"", "\"staging\""),
                MATCH.replace("\"/api/items\"", "\"/health\""),
                MATCH.replace("\"headers\"", "\"Headers\""),
                MATCH.replace("[{\"name\":\"agent\"},{\"name\":\"other\"}]", "[]")));
        ingest(service, "/example/unselected", List.of(MATCH));
        assertEquals(before, report(service));
        ingest(service, GROUP + "/child", List.of(MATCH));
        assertEquals(3, report(service).aggregateValue());
        assertEquals(2, report(service).uniqueCount());
        assertEquals(List.of("agent", "500", "example", "west"),
                report(service).contributors().getFirst().keys());
    }

    @Test
    void referencedNumericBoundsAndMissingFieldsExcludeOnlyIneligibleEvents() {
        InsightRuleService service = service(new InMemoryStorage<>(), ACCOUNT);
        service.put("rule", "ENABLED", SIMPLE, false, Map.of(), REGION);
        ingest(service, GROUP, List.of(
                "{\"client\":-1000000000}", "{\"client\":1000000000}", "{\"client\":0}",
                "{\"client\":\"1000000001\"}"));
        Report before = report(service);
        assertEquals(4, before.aggregateValue());
        assertEquals(4, before.uniqueCount());
        assertEquals(Set.of("-1000000000", "0", "1000000000", "1000000001"),
                Set.copyOf(before.contributors().stream().map(contributor -> contributor.keys().getFirst()).toList()));
        ingest(service, GROUP, List.of(
                "{\"client\":-1000000001}", "{\"client\":1000000001}",
                "{}", "{\"CLIENT\":\"wrong-case\"}", "{\"client\":null}", "{\"client\":true}",
                "{\"client\":[]}", "{\"client\":{}}", "null", "[]", "{",
                "{\"client\":\"trailing-document\"} {}"));
        assertEquals(before, report(service));
        ingest(service, GROUP, List.of("{\"client\":\"next-valid\"}"));
        assertEquals(5, report(service).aggregateValue());
    }

    @Test
    void asciiKeysAtOneKilobyteCoalesceOnlyAfterTheDocumentedTruncationBoundary() {
        InsightRuleService service = service(new InMemoryStorage<>(), ACCOUNT);
        service.put("rule", "ENABLED", SIMPLE, false, Map.of(), REGION);
        String boundary = "a".repeat(1024);
        String shorter = "a".repeat(1023);
        ingest(service, GROUP, List.of(message(boundary), message(boundary + "suffix"), message(shorter)));
        Report report = report(service);
        assertEquals(3, report.aggregateValue());
        assertEquals(2, report.uniqueCount());
        assertEquals(List.of(boundary), report.contributors().getFirst().keys());
        assertEquals(2, report.contributors().getFirst().value());
        assertEquals(List.of(shorter), report.contributors().get(1).keys());
        assertEquals(1, report.contributors().get(1).value());
    }

    @Test
    void unevaluatedAndOverLimitRulesPreserveEveryStoredRuleTagAndContribution() throws Exception {
        InMemoryStorage<String, InsightRule> backend = new InMemoryStorage<>();
        InsightRuleService service = service(backend, ACCOUNT);
        InsightRuleService other = service(backend, OTHER_ACCOUNT);
        service.put("rule", "ENABLED", SIMPLE, false, Map.of("owner", "first"), REGION);
        service.put("rule", "DISABLED", SIMPLE, false, Map.of("owner", "other-region"), OTHER_REGION);
        other.put("rule", "DISABLED", SIMPLE, false, Map.of("owner", "other-account"), REGION);
        ingest(service, GROUP, List.of(message("original")));
        Map<String, InsightRule> before = snapshot(backend);
        Report original = report(service);
        List<String> unsupported = new ArrayList<>();
        unsupported.add(SIMPLE.replace("\"Count\"", "\"Sum\"").replace("\"Filters\"", "\"ValueOf\":\"$.bytes\",\"Filters\""));
        unsupported.add(SIMPLE.replace("\"JSON\"", "\"CLF\""));
        unsupported.add(SIMPLE.replace("\"LogGroupNames\"", "\"LogGroupARNs\""));
        unsupported.add(SIMPLE.replace("$.client", "$.client_name"));
        for (String definition : unsupported) {
            assertRefused(service, backend, before, original, definition, "UnsupportedOperation");
        }
        List<String> invalid = new ArrayList<>(List.of(
                "{", SIMPLE + "{}", SIMPLE.replace("\"Version\":1", "\"Version\":2"),
                SIMPLE.replace("/example/service", "/example/*/service"), SIMPLE.replace("\"Count\"", "\"Sum\""),
                SIMPLE.replace(",\"Filters\":[]", "")));
        ObjectNode tooManyKeys = (ObjectNode) MAPPER.readTree(SIMPLE);
        ((ObjectNode) tooManyKeys.path("Contribution")).putArray("Keys")
                .add("$.one").add("$.two").add("$.three").add("$.four").add("$.five");
        invalid.add(tooManyKeys.toString());
        ObjectNode tooManyFilters = (ObjectNode) MAPPER.readTree(MULTI);
        ((ObjectNode) tooManyFilters.path("Contribution")).withArray("Filters")
                .add(tooManyFilters.path("Contribution").path("Filters").get(0).deepCopy());
        invalid.add(tooManyFilters.toString());
        ObjectNode tooManyPrefixes = (ObjectNode) MAPPER.readTree(MULTI);
        ((ObjectNode) tooManyPrefixes.path("Contribution").path("Filters").get(0))
                .withArray("StartsWith").add("eleventh");
        invalid.add(tooManyPrefixes.toString());
        for (String definition : invalid) {
            assertRefused(service, backend, before, original, definition, "InvalidParameterValue");
        }
        ingest(service, GROUP, List.of(message("after-refusals")));
        assertEquals(2, report(service).aggregateValue());
        assertEquals(Map.of("owner", "first"), service.listTagsForResource(service.arn("rule", REGION), REGION));
        assertEquals(before.get(OTHER_ACCOUNT + "/" + REGION + "::rule"),
                snapshot(backend).get(OTHER_ACCOUNT + "/" + REGION + "::rule"));
        assertEquals(before.get(ACCOUNT + "/" + OTHER_REGION + "::rule"),
                snapshot(backend).get(ACCOUNT + "/" + OTHER_REGION + "::rule"));
    }

    /** One event of each kind of status: the filter decides which of them count. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"In\":[\"500\",\"text\"]     | number text",
            "\"NotIn\":[\"500\",\" \"]      | text small",
            "\"StartsWith\":[\"5\",\"te\"]  | number text",
            "\"GreaterThan\":499          | number",
            "\"GreaterThan\":500          | ''",
            "\"LessThan\":500             | small",
            "\"EqualTo\":500.0            | number",
            "\"NotEqualTo\":500           | small",
            "\"IsPresent\":true           | number text small flag",
            "\"IsPresent\":false          | none null"})
    void aFilterSelectsEventsByItsOperator(String operator, String expected) {
        InsightRuleService service = service(new InMemoryStorage<>(), ACCOUNT);
        service.put("rule", "ENABLED", SIMPLE.replace("\"Filters\":[]",
                        "\"Filters\":[{\"Match\":\"$.http.status\"," + operator + "}]"), false, Map.of(), REGION);

        ingest(service, GROUP, List.of(
                "{\"client\":\"number\",\"http\":{\"status\":500}}", "{\"client\":\"text\",\"http\":{\"status\":\"text\"}}",
                "{\"client\":\"small\",\"http\":{\"status\":-0.5}}", "{\"client\":\"flag\",\"http\":{\"status\":true}}",
                "{\"client\":\"null\",\"http\":{\"status\":null}}", "{\"client\":\"none\"}",
                "{\"client\":\"object\",\"http\":{\"status\":{\"code\":500}}}"));

        assertEquals(expected.isEmpty() ? Set.of() : Set.of(expected.split(" ")), report(service).contributors().stream()
                .map(contributor -> contributor.keys().getFirst()).collect(Collectors.toSet()));
    }

    private static void assertRefused(InsightRuleService service,
                                      InMemoryStorage<String, InsightRule> backend,
                                      Map<String, InsightRule> before, Report original,
                                      String definition, String code) {
        AwsException failure = assertThrows(AwsException.class,
                () -> service.put("rule", "ENABLED", definition, false, Map.of("owner", "changed"), REGION));
        assertEquals(code, failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals(before, snapshot(backend));
        assertEquals(original, report(service));
    }

    private static String message(String value) {
        return MAPPER.createObjectNode().put("client", value).toString();
    }

    private static void ingest(InsightRuleService service, String group, List<String> messages) {
        List<LogEvent> events = new ArrayList<>();
        for (String message : messages) {
            LogEvent event = new LogEvent();
            event.setMessage(message);
            event.setTimestamp(BASE.plusSeconds(30).toEpochMilli());
            events.add(event);
        }
        service.ingest(new LogEventsIngested(ACCOUNT, REGION, group, "events", events));
    }

    private static Report report(InsightRuleService service) {
        return InsightRuleReports.report(service, "rule", BASE, BASE.plusSeconds(120), 60, 100, "Sum",
                List.of("SampleCount"), REGION);
    }

    private static InsightRuleService service(InMemoryStorage<String, InsightRule> backend, String account) {
        return InsightRuleReports.service(backend, account, BASE.plusSeconds(180));
    }

    private static Map<String, InsightRule> snapshot(InMemoryStorage<String, InsightRule> backend) {
        Map<String, InsightRule> result = new HashMap<>();
        backend.keys().forEach(key -> result.put(key, backend.get(key).orElseThrow()));
        assertTrue(result.size() >= 3);
        return result;
    }
}
