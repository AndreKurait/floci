package io.floci.aws.lifecycle;

import io.floci.aws.config.FidelityConfigSource;
import io.floci.aws.config.FlociVersion;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.ServiceRegistry;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.ConfigValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("/health")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class HealthController {

    /** The {@code cloud} this emulator names itself with in its health and info bodies. */
    static final String CLOUD = "aws";

    private final ServiceRegistry serviceRegistry;
    private final String version;

    @Inject
    public HealthController(ServiceRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
        this.version = FlociVersion.current();
    }

    @GET
    public Response health() {
        return Response.ok(body(serviceRegistry.getServices(), version)).build();
    }

    /**
     * The fidelity profile and the keys of it the user set elsewhere ({@code config/application.yml}, {@code .env}, an
     * environment variable or a system property), which win over the profile. Only the key names are reported, not
     * the values any key resolved to.
     */
    static Map<String, Object> fidelity() {
        return fidelity(FidelityConfigSource.activeProfile(), ConfigProvider.getConfig());
    }

    static Map<String, Object> fidelity(String profile, Config config) {
        List<String> overrides = new ArrayList<>();
        for (String key : FidelityConfigSource.AWS.keySet()) {
            ConfigValue value = config.getConfigValue(key);
            if (value.getValue() != null && value.getSourceOrdinal() > FidelityConfigSource.ORDINAL) {
                overrides.add(key);
            }
        }
        Map<String, Object> fidelity = new LinkedHashMap<>();
        fidelity.put("profile", profile);
        fidelity.put("overrides", overrides);
        return fidelity;
    }

    /**
     * The health body of the Floci control-plane contract, shared by bare {@code /health} and
     * {@code /_floci/health} so the two cannot drift. {@code status}, {@code cloud}, {@code services}
     * and {@code version} are the fields every Floci emulator serves; {@code edition} and
     * {@code original_edition} are this emulator's own and stay as they always were. Floci has no
     * failure signal of its own, so {@code status} is always {@code UP}.
     */
    static Map<String, Object> body(Map<String, String> services, String version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("cloud", CLOUD);
        body.put("services", services);
        body.put("edition", "community");
        body.put("original_edition", "floci-always-free");
        body.put("features", Map.of("lambda_container_readiness", 1, "ec2_native_peer_dependencies", 1));
        body.put("version", version);
        body.put("fidelity", fidelity());
        return body;
    }
}
