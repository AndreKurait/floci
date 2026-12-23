package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

@ApplicationScoped
public class CloudControlJsonHandler {

    private final CloudControlService service;
    private final ObjectMapper mapper;
    private final CfnOperationCaller operationCaller;

    @Inject
    public CloudControlJsonHandler(CloudControlService service, ObjectMapper mapper,
                                   CfnOperationCaller operationCaller) {
        this.service = service;
        this.mapper = mapper;
        this.operationCaller = operationCaller;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        return switch (action) {
            case "ListResources" -> listResources(request, region, accountId);
            case "GetResource" -> getResource(request, region, accountId);
            case "CreateResource" -> progressResponse(
                    service.createResource(region, accountId, required(request, "TypeName"),
                            JsonNodes.asText(request.path("DesiredState"), null),
                            asRequested(request, region, accountId)));
            case "DeleteResource" -> progressResponse(deleteResource(request, region, accountId));
            case "GetResourceRequestStatus" -> progressResponse(
                    service.requestStatus(accountId, requestToken(request)));
            default -> throw new AwsException("UnsupportedOperation",
                    "Operation " + action + " is not supported.", 400);
        };
    }

    private CloudControlService.ProgressEvent deleteResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String identifier = required(request, "Identifier");
        AtomicReference<CloudControlService.ProgressEvent> deleted = new AtomicReference<>();
        asRequested(request, region, accountId)
                .apply(() -> deleted.set(service.deleteResource(region, accountId, typeName, identifier))).run();
        return deleted.get();
    }

    /** Who the resource is made or deleted as: the role the request names, else its caller. */
    private UnaryOperator<Runnable> asRequested(JsonNode request, String region, String accountId) {
        try {
            return operationCaller.asRequested(JsonNodes.asText(request.path("RoleArn"), null), accountId, region);
        } catch (AwsException e) {
            throw new AwsException("InvalidCredentialsException", e.getMessage(), 400);
        }
    }

    private Response getResource(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        String identifier = required(request, "Identifier");
        CloudControlService.ResourceDescription resource = service.getResource(region, accountId, typeName, identifier);
        ObjectNode response = mapper.createObjectNode();
        response.put("TypeName", typeName);
        ObjectNode desc = response.putObject("ResourceDescription");
        desc.put("Identifier", resource.identifier());
        desc.put("Properties", resource.properties());
        return Response.ok(response).build();
    }

    private Response progressResponse(CloudControlService.ProgressEvent event) {
        ObjectNode response = mapper.createObjectNode();
        ObjectNode pe = response.putObject("ProgressEvent");
        pe.put("TypeName", event.typeName());
        pe.put("Identifier", event.identifier());
        pe.put("RequestToken", event.requestToken());
        pe.put("Operation", event.operation());
        pe.put("OperationStatus", event.operationStatus());
        if (event.statusMessage() != null) {
            pe.put("StatusMessage", event.statusMessage());
        }
        if (event.resourceModel() != null) {
            pe.put("ResourceModel", event.resourceModel());
        }
        return Response.ok(response).build();
    }

    /**
     * Compatibility entry point for direct callers that do not have request context.
     */
    public Response handle(String action, JsonNode request, String region) {
        return handle(action, request, region, "000000000000");
    }

    /**
     * InvalidRequestException is the code Cloud Control declares for a malformed request, so it is
     * what an SDK maps onto a typed exception. ValidationException is not in the service model.
     */
    private String required(JsonNode request, String field) {
        String value = JsonNodes.asText(request.path(field), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidRequestException", field + " is required.", 400);
        }
        return value;
    }

    /**
     * GetResourceRequestStatus declares only RequestTokenNotFoundException, so an absent token
     * reports that rather than the InvalidRequestException the other operations declare.
     */
    private String requestToken(JsonNode request) {
        String value = JsonNodes.asText(request.path("RequestToken"), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("RequestTokenNotFoundException", "RequestToken is required.", 404);
        }
        return value;
    }

    private Response listResources(JsonNode request, String region, String accountId) {
        String typeName = required(request, "TypeName");
        ObjectNode response = mapper.createObjectNode();
        response.put("TypeName", typeName);
        ArrayNode resources = response.putArray("ResourceDescriptions");
        for (CloudControlService.ResourceDescription resource : service.listResources(region, accountId, typeName)) {
            ObjectNode node = mapper.createObjectNode();
            node.put("Identifier", resource.identifier());
            node.put("Properties", resource.properties());
            resources.add(node);
        }
        return Response.ok(response).build();
    }
}
