package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.cloudwatch.logs.model.LogAnomalyDetector;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** The log anomaly detector operations, which {@link CloudWatchLogsHandler} routes here. */
@ApplicationScoped
public class CloudWatchLogsAnomalyDetectorHandler {

    private final CloudWatchLogsAnomalyDetectorService detectors;
    private final ObjectMapper mapper;

    @Inject
    public CloudWatchLogsAnomalyDetectorHandler(CloudWatchLogsAnomalyDetectorService detectors, ObjectMapper mapper) {
        this.detectors = detectors;
        this.mapper = mapper;
    }

    Response handle(String action, JsonNode request, String region, Caller caller) {
        ObjectNode response = mapper.createObjectNode();
        switch (action) {
            case "CreateLogAnomalyDetector" -> response.put("anomalyDetectorArn",
                    detectors.create(request, caller, region).anomalyDetectorArn());
            case "GetLogAnomalyDetector" -> {
                CloudWatchLogsRequestShapes.check(action, request);
                describe(response, detectors.get(arn(request), region));
            }
            case "UpdateLogAnomalyDetector" -> detectors.update(request, region);
            case "DeleteLogAnomalyDetector" -> {
                CloudWatchLogsRequestShapes.check(action, request);
                detectors.delete(arn(request), region);
            }
            case "ListLogAnomalyDetectors" -> {
                PaginatedResult<LogAnomalyDetector> page = detectors.list(request, region);
                ArrayNode listed = response.putArray("anomalyDetectors");
                for (LogAnomalyDetector detector : page.items()) {
                    describe(listed.addObject().put("anomalyDetectorArn", detector.anomalyDetectorArn()), detector);
                }
                if (page.nextToken() != null) {
                    response.put("nextToken", page.nextToken());
                }
            }
            case "ListAnomalies" -> {
                detectors.checkListAnomalies(request, region);
                response.putArray("anomalies");
            }
            default -> throw new IllegalStateException("Not an anomaly detector action: " + action);
        }
        return Response.ok(response).build();
    }

    Response listTags(String arn, String region) {
        ObjectNode response = mapper.createObjectNode();
        response.set("tags", mapper.valueToTree(detectors.get(arn, region).tags()));
        return Response.ok(response).build();
    }

    Response tag(String arn, Map<String, String> tags, String region) {
        detectors.tag(arn, tags, region);
        return Response.ok(mapper.createObjectNode()).build();
    }

    Response untag(String arn, List<String> tagKeys, String region) {
        detectors.untag(arn, tagKeys, region);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private static String arn(JsonNode request) {
        return request.path("anomalyDetectorArn").stringValue(null);
    }

    private static void describe(ObjectNode node, LogAnomalyDetector detector) {
        put(node, "detectorName", detector.detectorName());
        ArrayNode groups = node.putArray("logGroupArnList");
        detector.logGroupArnList().forEach(groups::add);
        put(node, "evaluationFrequency", detector.evaluationFrequency());
        put(node, "filterPattern", detector.filterPattern());
        node.put("anomalyDetectorStatus", detector.status());
        put(node, "kmsKeyId", detector.kmsKeyId());
        node.put("creationTimeStamp", detector.creationTimeStamp());
        node.put("lastModifiedTimeStamp", detector.lastModifiedTimeStamp());
        node.put("anomalyVisibilityTime", detector.anomalyVisibilityTime());
    }

    private static void put(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }
}
