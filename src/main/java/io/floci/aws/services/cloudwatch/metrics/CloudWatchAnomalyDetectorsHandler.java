package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The anomaly detector operations. Every protocol has the same members: a form is read as the JSON it stands for. */
@ApplicationScoped
public class CloudWatchAnomalyDetectorsHandler {

    private static final Set<String> OPERATIONS =
            Set.of("PutAnomalyDetector", "DescribeAnomalyDetectors", "DeleteAnomalyDetector");
    private static final Set<String> INTEGERS = Set.of("Period", "MaxResults");
    private static final Set<String> BOOLEANS = Set.of("ReturnData", "PeriodicSpikes");
    private static final Set<String> TIMES = Set.of("StartTime", "EndTime");
    private static final String MEMBER = "member.";
    /** The names in the longest path of a request, a dimension of a metric of a query. */
    private static final int LONGEST_PATH = 10;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchAnomalyDetectorsService service;

    public CloudWatchAnomalyDetectorsHandler(CloudWatchAnomalyDetectorsService service) {
        this.service = service;
    }

    static boolean handles(String operation) {
        return OPERATIONS.contains(operation);
    }

    Response json(String operation, JsonNode request, String region) {
        return Response.ok(result(operation, request, region)).build();
    }

    Response query(String operation, MultivaluedMap<String, String> parameters, String region) {
        Map<String, String> members = new LinkedHashMap<>();
        parameters.forEach((path, values) -> {
            if (path.split("\\.", LONGEST_PATH + 1).length <= LONGEST_PATH) {
                members.put(path, values.getFirst());
            }
        });
        XmlBuilder xml = new XmlBuilder();
        result(operation, structure(members), region).properties()
                .forEach(entry -> write(xml, entry.getKey(), entry.getValue()));
        return Response.ok(AwsQueryResponse.envelope(operation, AwsNamespaces.CW, xml.build())).build();
    }

    private ObjectNode result(String operation, JsonNode request, String region) {
        ObjectNode result = MAPPER.createObjectNode();
        switch (operation) {
            case "PutAnomalyDetector" ->
                    result.put(CloudWatchAnomalyDetectorsService.ID, service.put(request, region).id());
            case "DescribeAnomalyDetectors" -> {
                PaginatedResult<AnomalyDetector> page = service.describe(request, region);
                ArrayNode detectors = result.putArray("AnomalyDetectors");
                page.items().forEach(detector -> detectors.add(described(detector)));
                if (page.nextToken() != null) {
                    result.put("NextToken", page.nextToken());
                }
            }
            case "DeleteAnomalyDetector" -> service.delete(request, region);
            default -> throw new IllegalArgumentException("Unhandled operation " + operation);
        }
        return result;
    }

    /** A single metric is answered in its former members, too. */
    private static ObjectNode described(AnomalyDetector detector) {
        ObjectNode described = MAPPER.createObjectNode().put(CloudWatchAnomalyDetectorsService.ID, detector.id());
        if (detector.subject().get(CloudWatchAnomalyDetectorsService.SINGLE) instanceof ObjectNode metric) {
            described.setAll(metric);
        }
        return described.setAll(CloudWatchAnomalyDetectorsService.definition(detector))
                .put("StateValue", "PENDING_TRAINING");
    }

    /** The structure {@code members} stands for, whose names are the paths of its values: {@code A.member.1.B}. */
    private static ObjectNode structure(Map<String, String> members) {
        ObjectNode structure = MAPPER.createObjectNode();
        Map<String, Map<String, String>> nested = new LinkedHashMap<>();
        members.forEach((path, text) -> {
            int dot = path.indexOf('.');
            if (dot < 0) {
                structure.set(path, value(path, text));
            } else {
                nested.computeIfAbsent(path.substring(0, dot), name -> new LinkedHashMap<>())
                        .put(path.substring(dot + 1), text);
            }
        });
        nested.forEach((name, inner) -> structure.set(name,
                inner.keySet().stream().allMatch(path -> path.startsWith(MEMBER)) ? list(inner) : structure(inner)));
        return structure;
    }

    private static ArrayNode list(Map<String, String> members) {
        Map<Integer, Map<String, String>> entries = new TreeMap<>();
        members.forEach((path, text) -> {
            String[] indexed = path.substring(MEMBER.length()).split("\\.", 2);
            entries.computeIfAbsent(integer("The index of a list member", indexed[0]), index -> new LinkedHashMap<>())
                    .put(indexed.length == 1 ? "" : indexed[1], text);
        });
        ArrayNode list = MAPPER.createArrayNode();
        entries.values().forEach(entry -> {
            if (entry.containsKey("")) {
                list.add(entry.get(""));
            } else {
                list.add(structure(entry));
            }
        });
        return list;
    }

    private static int integer(String name, String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException malformed) {
            throw CloudWatchMetricsException.invalidParameterValue(name + " must be an integer.");
        }
    }

    private static JsonNode value(String name, String text) {
        if (INTEGERS.contains(name)) {
            return MAPPER.getNodeFactory().numberNode(integer(name, text));
        }
        if (BOOLEANS.contains(name)) {
            if (!Set.of("true", "false").contains(text)) {
                throw CloudWatchMetricsException.invalidParameterValue(name + " must be true or false.");
            }
            return MAPPER.getNodeFactory().booleanNode(Boolean.parseBoolean(text));
        }
        return MAPPER.getNodeFactory().stringNode(text);
    }

    private static void write(XmlBuilder xml, String name, JsonNode value) {
        if (value.isArray()) {
            xml.start(name);
            value.forEach(member -> write(xml, "member", member));
            xml.end(name);
        } else if (value.isObject()) {
            xml.start(name);
            value.properties().forEach(entry -> write(xml, entry.getKey(), entry.getValue()));
            xml.end(name);
        } else {
            xml.elem(name, TIMES.contains(name) ? Instant.ofEpochSecond(value.asLong()).toString() : value.asString());
        }
    }
}
