package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path(ResourceGroupsRouteFilter.INTERNAL_PREFIX)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ResourceGroupsController {
    private final ResourceGroupsService service;
    private final RegionResolver regions;
    private final RequestContext context;
    private final ObjectMapper mapper;
    private final IamEnforcementFilter enforcement;

    @Inject
    public ResourceGroupsController(ResourceGroupsService service, RegionResolver regions,
                                    RequestContext context, ObjectMapper mapper, IamEnforcementFilter enforcement) {
        this.service = service;
        this.regions = regions;
        this.context = context;
        this.mapper = mapper;
        this.enforcement = enforcement;
    }

    @POST
    @Path("/groups")
    public Response createGroup(@Context HttpHeaders headers, String body) {
        ResourceGroup group = service.create(regions.resolveRegion(headers), context.getAccountId(), parse(body));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Group", groupMetadata(group));
        response.put("Tags", group.tags());
        if (group.resourceQuery() != null) {
            response.put("ResourceQuery", group.resourceQuery());
        } else {
            response.put("GroupConfiguration",
                    Map.of("Configuration", group.configuration(), "Status", "UPDATE_COMPLETE"));
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/groups-list")
    public Response listGroups(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                               @QueryParam("nextToken") String nextToken, String body) {
        JsonNode request = parse(body);
        if (request instanceof ObjectNode object) {
            // MaxResults and NextToken are members of the query string, so the body's are not read.
            object.remove("MaxResults");
            object.remove("NextToken");
        }
        ResourceGroupsService.GroupPage page = service.groups(regions.resolveRegion(headers), context.getAccountId(),
                request, maxResults, nextToken);
        List<Map<String, Object>> identifiers = page.groups().stream().map(group -> {
            Map<String, Object> identifier = new LinkedHashMap<>();
            identifier.put("GroupName", group.name());
            identifier.put("GroupArn", group.arn());
            if (group.description() != null) {
                identifier.put("Description", group.description());
            }
            return identifier;
        }).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("GroupIdentifiers", identifiers);
        response.put("Groups", page.groups().stream().map(this::groupMetadata).toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/get-group-query")
    public Response getGroupQuery(@Context HttpHeaders headers, String body) {
        ResourceGroup group = service.query(regions.resolveRegion(headers), context.getAccountId(), parse(body));
        return Response.ok(Map.of("GroupQuery",
                Map.of("GroupName", group.name(), "ResourceQuery", group.resourceQuery()))).build();
    }

    @POST
    @Path("/get-group")
    public Response getGroup(@Context HttpHeaders headers, String body) {
        return Response.ok(Map.of("Group", groupMetadata(
                service.get(regions.resolveRegion(headers), context.getAccountId(), parse(body))))).build();
    }

    @POST
    @Path("/delete-group")
    public Response deleteGroup(@Context HttpHeaders headers, String body) {
        return Response.ok(Map.of("Group", groupMetadata(
                service.delete(regions.resolveRegion(headers), context.getAccountId(), parse(body))))).build();
    }

    @POST
    @Path("/group-resources")
    public Response groupResources(@Context HttpHeaders headers, String body) {
        return Response.ok(service.add(regions.resolveRegion(headers), context.getAccountId(), parse(body))).build();
    }

    @POST
    @Path("/list-group-resources")
    public Response listGroupResources(@Context HttpHeaders headers, @Context UriInfo uri, String body) {
        return Response.ok(service.list(regions.resolveRegion(headers), context.getAccountId(), parse(body),
                () -> authorizeTheTagRead(headers, uri))).build();
    }

    /**
     * A tag query is answered from the Resource Groups Tagging API with the caller's own permissions: the API
     * reference lists {@code tag:GetResources} among the minimum permissions of ListGroupResources, and the user
     * guide says "Resource Groups does not have or use service roles". The action has no resource type, so it is
     * checked on every resource, for the caller the request's own action was checked for, and a refusal is answered
     * as this service answers one of its own actions. Nothing is checked with IAM enforcement off.
     */
    private void authorizeTheTagRead(HttpHeaders headers, UriInfo uri) {
        String caller = IamEnforcementFilter.requestAuthorization(headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                uri.getQueryParameters());
        try {
            enforcement.authorizeAdditionalResource(caller, "tag:GetResources", "*");
        } catch (AwsException refused) {
            if (!"AccessDenied".equals(refused.getErrorCode())) {
                throw refused;
            }
            throw new AwsException("AccessDeniedException", refused.getMessage(), 403);
        }
    }

    private Map<String, Object> groupMetadata(ResourceGroup group) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("GroupArn", group.arn());
        result.put("Name", group.name());
        if (group.description() != null) {
            result.put("Description", group.description());
        }
        return result;
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException error) {
            throw new AwsException("BadRequestException", "The request must contain a JSON object.", 400);
        }
    }
}
