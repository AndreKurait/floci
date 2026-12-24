package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.guardduty.GuardDutyListService.Kind;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** The calls for a detector's finding filters and for its lists of trusted and threatening addresses and entities. */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class GuardDutyListController {

    /** What a record has beside the members its Get call answers. */
    private static final List<String> OWN_MEMBERS = List.of("id", "arn", "clientToken");
    private static final List<String> TIMES = List.of("createdAt", "updatedAt");

    private final GuardDutyListService service;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    @Inject
    public GuardDutyListController(GuardDutyListService service, ObjectMapper objectMapper,
                                   RegionResolver regionResolver) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    @POST
    @Path("/detector/{detectorId}/filter")
    public Response createFilter(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                 String body) {
        return create(Kind.FILTER, headers, detectorId, body);
    }

    @GET
    @Path("/detector/{detectorId}/filter")
    public Response listFilters(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                @QueryParam("maxResults") String maxResults,
                                @QueryParam("nextToken") String nextToken) {
        return list(Kind.FILTER, headers, detectorId, maxResults, nextToken);
    }

    @GET
    @Path("/detector/{detectorId}/filter/{filterName}")
    public Response getFilter(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                              @PathParam("filterName") String id) {
        return get(Kind.FILTER, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/filter/{filterName}")
    public Response updateFilter(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                 @PathParam("filterName") String id, String body) {
        return update(Kind.FILTER, headers, detectorId, id, body);
    }

    @DELETE
    @Path("/detector/{detectorId}/filter/{filterName}")
    public Response deleteFilter(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                 @PathParam("filterName") String id) {
        return delete(Kind.FILTER, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/ipset")
    public Response createIPSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                String body) {
        return create(Kind.IP_SET, headers, detectorId, body);
    }

    @GET
    @Path("/detector/{detectorId}/ipset")
    public Response listIPSets(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                               @QueryParam("maxResults") String maxResults,
                               @QueryParam("nextToken") String nextToken) {
        return list(Kind.IP_SET, headers, detectorId, maxResults, nextToken);
    }

    @GET
    @Path("/detector/{detectorId}/ipset/{ipSetId}")
    public Response getIPSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                             @PathParam("ipSetId") String id) {
        return get(Kind.IP_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/ipset/{ipSetId}")
    public Response updateIPSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                @PathParam("ipSetId") String id, String body) {
        return update(Kind.IP_SET, headers, detectorId, id, body);
    }

    @DELETE
    @Path("/detector/{detectorId}/ipset/{ipSetId}")
    public Response deleteIPSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                @PathParam("ipSetId") String id) {
        return delete(Kind.IP_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/threatintelset")
    public Response createThreatIntelSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                         String body) {
        return create(Kind.THREAT_INTEL_SET, headers, detectorId, body);
    }

    @GET
    @Path("/detector/{detectorId}/threatintelset")
    public Response listThreatIntelSets(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                        @QueryParam("maxResults") String maxResults,
                                        @QueryParam("nextToken") String nextToken) {
        return list(Kind.THREAT_INTEL_SET, headers, detectorId, maxResults, nextToken);
    }

    @GET
    @Path("/detector/{detectorId}/threatintelset/{threatIntelSetId}")
    public Response getThreatIntelSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                      @PathParam("threatIntelSetId") String id) {
        return get(Kind.THREAT_INTEL_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/threatintelset/{threatIntelSetId}")
    public Response updateThreatIntelSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                         @PathParam("threatIntelSetId") String id, String body) {
        return update(Kind.THREAT_INTEL_SET, headers, detectorId, id, body);
    }

    @DELETE
    @Path("/detector/{detectorId}/threatintelset/{threatIntelSetId}")
    public Response deleteThreatIntelSet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                         @PathParam("threatIntelSetId") String id) {
        return delete(Kind.THREAT_INTEL_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/trustedentityset")
    public Response createTrustedEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                           String body) {
        return create(Kind.TRUSTED_ENTITY_SET, headers, detectorId, body);
    }

    @GET
    @Path("/detector/{detectorId}/trustedentityset")
    public Response listTrustedEntitySets(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        return list(Kind.TRUSTED_ENTITY_SET, headers, detectorId, maxResults, nextToken);
    }

    @GET
    @Path("/detector/{detectorId}/trustedentityset/{trustedEntitySetId}")
    public Response getTrustedEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                        @PathParam("trustedEntitySetId") String id) {
        return get(Kind.TRUSTED_ENTITY_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/trustedentityset/{trustedEntitySetId}")
    public Response updateTrustedEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                           @PathParam("trustedEntitySetId") String id, String body) {
        return update(Kind.TRUSTED_ENTITY_SET, headers, detectorId, id, body);
    }

    @DELETE
    @Path("/detector/{detectorId}/trustedentityset/{trustedEntitySetId}")
    public Response deleteTrustedEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                           @PathParam("trustedEntitySetId") String id) {
        return delete(Kind.TRUSTED_ENTITY_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/threatentityset")
    public Response createThreatEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                          String body) {
        return create(Kind.THREAT_ENTITY_SET, headers, detectorId, body);
    }

    @GET
    @Path("/detector/{detectorId}/threatentityset")
    public Response listThreatEntitySets(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                         @QueryParam("maxResults") String maxResults,
                                         @QueryParam("nextToken") String nextToken) {
        return list(Kind.THREAT_ENTITY_SET, headers, detectorId, maxResults, nextToken);
    }

    @GET
    @Path("/detector/{detectorId}/threatentityset/{threatEntitySetId}")
    public Response getThreatEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                       @PathParam("threatEntitySetId") String id) {
        return get(Kind.THREAT_ENTITY_SET, headers, detectorId, id);
    }

    @POST
    @Path("/detector/{detectorId}/threatentityset/{threatEntitySetId}")
    public Response updateThreatEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                          @PathParam("threatEntitySetId") String id, String body) {
        return update(Kind.THREAT_ENTITY_SET, headers, detectorId, id, body);
    }

    @DELETE
    @Path("/detector/{detectorId}/threatentityset/{threatEntitySetId}")
    public Response deleteThreatEntitySet(@Context HttpHeaders headers, @PathParam("detectorId") String detectorId,
                                          @PathParam("threatEntitySetId") String id) {
        return delete(Kind.THREAT_ENTITY_SET, headers, detectorId, id);
    }

    private Response create(Kind kind, HttpHeaders headers, String detectorId, String body) {
        ObjectNode item = service.create(kind, regionResolver.resolveRegion(headers), regionResolver.getAccountId(),
                detectorId, GuardDutyController.parse(objectMapper, body));
        return Response.ok(objectMapper.createObjectNode().set(kind == Kind.FILTER ? "name" : kind.idMember(),
                item.get("id"))).build();
    }

    private Response list(Kind kind, HttpHeaders headers, String detectorId, String maxResults, String nextToken) {
        GuardDutyService.Page<String> page = service.list(kind, regionResolver.resolveRegion(headers), detectorId,
                maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        page.items().forEach(response.putArray(kind.idMember() + "s")::add);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response get(Kind kind, HttpHeaders headers, String detectorId, String id) {
        ObjectNode item = service.get(kind, regionResolver.resolveRegion(headers), detectorId, id);
        item.remove(OWN_MEMBERS);
        if (kind != Kind.FILTER) {
            item.remove("version");
        }
        if (kind == Kind.IP_SET || kind == Kind.THREAT_INTEL_SET) {
            item.remove(TIMES);
        }
        return Response.ok(item).build();
    }

    private Response update(Kind kind, HttpHeaders headers, String detectorId, String id, String body) {
        ObjectNode item = service.update(kind, regionResolver.resolveRegion(headers), detectorId, id,
                GuardDutyController.parse(objectMapper, body));
        ObjectNode response = objectMapper.createObjectNode();
        if (kind == Kind.FILTER) {
            response.set("name", item.get("name"));
        }
        return Response.ok(response).build();
    }

    private Response delete(Kind kind, HttpHeaders headers, String detectorId, String id) {
        service.delete(kind, regionResolver.resolveRegion(headers), detectorId, id);
        return Response.ok(objectMapper.createObjectNode()).build();
    }
}
