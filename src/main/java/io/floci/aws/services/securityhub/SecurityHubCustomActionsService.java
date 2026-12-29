package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** Custom actions, which the API calls action targets. Only the console sends findings to one. */
@ApplicationScoped
public class SecurityHubCustomActionsService {

    static final String ARN = "ActionTargetArn";
    private static final SecurityHubResourceType TYPE = SecurityHubResourceType.CUSTOM_ACTION;
    private static final int MAX_ACTIONS = 50;
    private static final int MAX_NAME = 20;

    private final SecurityHubService hub;
    private final SecurityHubResources resources;

    @Inject
    public SecurityHubCustomActionsService(SecurityHubService hub, SecurityHubResources resources) {
        this.hub = hub;
        this.resources = resources;
    }

    public synchronized String create(String region, JsonNode request) {
        hub.requireSubscribed(region);
        check("CreateActionTarget", request);
        String id = JsonNodes.asText(request.get("Id"));
        if (!id.matches("[A-Za-z0-9]{1,20}")) {
            throw invalid("Id can contain up to 20 alphanumeric characters.");
        }
        List<ObjectNode> actions = resources.list(region, TYPE, ARN);
        String arn = resources.arn(region, TYPE, id);
        if (actions.stream().anyMatch(action -> arn.equals(JsonNodes.asText(action.path(ARN))))) {
            throw new AwsException("ResourceConflictException", "Action with Id: " + id + " already exists", 409);
        }
        if (actions.size() >= MAX_ACTIONS) {
            throw new AwsException("LimitExceededException",
                    "The account has " + MAX_ACTIONS + " custom actions, the most it can have.", 429);
        }
        ObjectNode action = JacksonConfig.jsonMapper().createObjectNode().put(ARN, arn);
        action.set("Name", request.get("Name"));
        action.set("Description", request.get("Description"));
        resources.put(arn, action);
        return arn;
    }

    /** The custom actions named, or all. One that does not exist is left out. */
    public synchronized PaginatedResult<ObjectNode> actions(String region, JsonNode request) {
        hub.requireSubscribed(region);
        SecurityHubRequestShapes.check("DescribeActionTargets", request);
        return resources.page(region, TYPE, ARN, request, "ActionTargetArns",
                arn -> resources.find(region, TYPE, arn));
    }

    public ObjectNode action(String region, String arn) {
        hub.requireSubscribed(region);
        return resources.find(region, TYPE, arn).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Given Arn: " + arn + " does not exist", 404));
    }

    public synchronized void update(String region, String arn, JsonNode request) {
        ObjectNode action = action(region, arn);
        check("UpdateActionTarget", SecurityHubRequestShapes.withPathMember(request, ARN, arn));
        for (String setting : List.of("Name", "Description")) {
            if (request.hasNonNull(setting)) {
                action.set(setting, request.get(setting));
            }
        }
        resources.put(arn, action);
    }

    public synchronized void delete(String region, String arn) {
        action(region, arn);
        resources.delete(arn);
    }

    private static void check(String operation, JsonNode request) {
        SecurityHubRequestShapes.check(operation, request);
        if (JsonNodes.asText(request.path("Name"), "").length() > MAX_NAME) {
            throw invalid("Name can contain up to " + MAX_NAME + " characters.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }
}
