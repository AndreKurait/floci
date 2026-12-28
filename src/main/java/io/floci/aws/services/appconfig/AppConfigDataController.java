package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.appconfig.AppConfigDataService.ConfigurationData;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppConfigDataController {
    private static final Logger LOG = Logger.getLogger(AppConfigDataController.class);

    private final AppConfigDataService service;
    private final ObjectMapper objectMapper;
    private final AppConfigRequestTargets targets;

    @Inject
    public AppConfigDataController(AppConfigDataService service, ObjectMapper objectMapper,
                                   AppConfigRequestTargets targets) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.targets = targets;
    }

    /** A controller whose sessions name their resources as the request wrote them, with no IAM resolution to follow. */
    public AppConfigDataController(AppConfigDataService service, ObjectMapper objectMapper) {
        this(service, objectMapper, null);
    }

    @POST
    @Path("/configurationsessions")
    public Response startConfigurationSession(String body) throws IOException {
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        // The application, environment and profile IAM resolved, by ID from here on.
        String token = service.startConfigurationSession(request, targets);
        return Response.status(201).entity(Map.of("InitialConfigurationToken", token)).build();
    }

    // Bound to an internal path rather than the public "/configuration" so that
    // an S3 bucket named "configuration" is not shadowed by this route (issue
    // #1294). AppConfigConfigurationRouteFilter rewrites genuine GetLatestConfiguration
    // requests (those carrying a configuration_token) onto this path; requests
    // without a token fall through to S3's /{bucket} handler.
    @GET
    @Path(AppConfigConfigurationRouteFilter.INTERNAL_PATH)
    public Response getLatestConfiguration(@QueryParam("configuration_token") String token,
                                           @HeaderParam("Accept") String accept,
                                           @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        ConfigurationData data = service.getLatestConfiguration(token, accept,
                Caller.signer(IamEnforcementFilter.requestAuthorization(
                        headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters())));
        Response.ResponseBuilder response = Response.ok(data.content())
                .header("Content-Type", data.contentType())
                .header("Next-Poll-Configuration-Token", data.nextPollConfigurationToken())
                .header("Next-Poll-Interval-In-Seconds", data.nextPollIntervalInSeconds());
        if (data.versionLabel() != null) {
            response.header("Version-Label", data.versionLabel());
        }
        return response.build();
    }
}
