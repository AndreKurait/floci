package io.floci.aws.services.inspectorscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** Amazon Inspector Scan (REST JSON, signing name {@code inspector-scan}). */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InspectorScanController {
    private final InspectorScanService service;
    private final ObjectMapper objectMapper;

    @Inject
    public InspectorScanController(InspectorScanService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/scan/sbom")
    public Response scanSbom(String body) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("sbom", service.scanSbom(parse(body)));
        return Response.ok(response).build();
    }

    private JsonNode parse(String body) {
        try {
            JsonNode node = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
            if (!node.isObject()) {
                throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
            }
            return node;
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
