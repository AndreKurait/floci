package io.floci.aws.services.rdsdata;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.WILDCARD)
public class RdsDataController {

    private static final Logger LOG = Logger.getLogger(RdsDataController.class);

    private final RdsDataService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public RdsDataController(RdsDataService service, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/Execute")
    public Response executeStatement(@Context HttpHeaders headers, @Context UriInfo uriInfo, String body) {
        return handle(headers, uriInfo, body, (request, region, caller) ->
                Response.ok(service.executeStatement(request, region, caller)).build());
    }

    @POST
    @Path("/ExecuteSql")
    public Response executeSql() {
        return error(400, "BadRequestException",
                "ExecuteSql is not supported by this local RDS Data API implementation.");
    }

    @POST
    @Path("/BeginTransaction")
    public Response beginTransaction(@Context HttpHeaders headers, @Context UriInfo uriInfo, String body) {
        return handle(headers, uriInfo, body, (request, region, caller) ->
                Response.ok(service.beginTransaction(request, region, caller)).build());
    }

    @POST
    @Path("/BatchExecute")
    public Response batchExecuteStatement(@Context HttpHeaders headers, @Context UriInfo uriInfo, String body) {
        return handle(headers, uriInfo, body, (request, region, caller) ->
                Response.ok(service.batchExecuteStatement(request, region, caller)).build());
    }

    @POST
    @Path("/CommitTransaction")
    public Response commitTransaction(@Context HttpHeaders headers, @Context UriInfo uriInfo, String body) {
        return handle(headers, uriInfo, body, (request, region, caller) ->
                Response.ok(service.commitTransaction(request, region, caller)).build());
    }

    @POST
    @Path("/RollbackTransaction")
    public Response rollbackTransaction(@Context HttpHeaders headers, @Context UriInfo uriInfo, String body) {
        return handle(headers, uriInfo, body, (request, region, caller) ->
                Response.ok(service.rollbackTransaction(request, region, caller)).build());
    }

    private Response handle(HttpHeaders headers, UriInfo uriInfo, String body, Handler handler) {
        try {
            JsonNode request = body == null || body.isBlank()
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(body);
            Caller caller = Caller.signer(IamEnforcementFilter.requestAuthorization(
                    headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters()));
            return handler.handle(request, regionResolver.resolveRegion(headers), caller);
        } catch (AwsException e) {
            return error(e.getHttpStatus(), e.getErrorCode(), e.getMessage());
        } catch (JacksonException e) {
            return error(400, "BadRequestException", "Malformed JSON request body.");
        } catch (Exception e) {
            LOG.error("Error processing RDS Data API request", e);
            return error(500, "InternalFailure", e.getMessage());
        }
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON)
                .header("X-Amzn-Errortype", code)
                .header("x-amzn-query-error", code + ";" + (status < 500 ? "Sender" : "Receiver"))
                .entity(new AwsErrorResponse(code, message))
                .build();
    }

    @FunctionalInterface
    private interface Handler {
        Response handle(JsonNode request, String region, Caller caller);
    }
}
