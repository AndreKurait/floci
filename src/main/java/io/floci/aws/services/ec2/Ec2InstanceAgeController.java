package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SigV4CredentialScope;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * An opt-in call for tests that makes an instance older. A program can refuse to touch an instance until minutes after
 * its launch; with this call its test need not wait for them. It is signed as a request to EC2 is and finds the
 * instances of the account and Region it is signed for.
 */
@Path("/_floci/ec2/instances/{instanceId}/age")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class Ec2InstanceAgeController {
    private static final long MAX_SECONDS = Duration.ofDays(3650).toSeconds();
    private final Ec2Service ec2;
    private final RegionResolver regions;
    private final boolean enabled;

    @Inject
    public Ec2InstanceAgeController(Ec2Service ec2, RegionResolver regions, EmulatorConfig config) {
        this.ec2 = ec2;
        this.regions = regions;
        this.enabled = config.services().ec2().instanceAgeForTests();
    }

    @POST
    public Response age(@Context HttpHeaders headers, @PathParam("instanceId") String instanceId,
                        Map<String, Object> request) {
        if (!enabled) {
            return error(404, "InstanceAgeForTestsDisabled");
        }
        if (SigV4CredentialScope.serviceName(headers.getHeaderString(HttpHeaders.AUTHORIZATION))
                .filter("ec2"::equals).isEmpty()) {
            return error(403, "SignatureRequired");
        }
        Object seconds = request == null ? null : request.get("seconds");
        if (!(seconds instanceof Integer || seconds instanceof Long)
                || ((Number) seconds).longValue() < 1 || ((Number) seconds).longValue() > MAX_SECONDS) {
            return error(400, "SecondsRequired");
        }
        return ec2.ageInstance(regions.resolveRegion(headers), instanceId,
                        Duration.ofSeconds(((Number) seconds).longValue()))
                .map(launch -> Response.ok(Map.of("instanceId", instanceId,
                        "launchTime", launch.truncatedTo(ChronoUnit.MILLIS).toString())).build())
                .orElseGet(() -> error(404, "InvalidInstanceID.NotFound"));
    }

    private static Response error(int status, String code) {
        return Response.status(status).entity(Map.of("code", code)).build();
    }
}
