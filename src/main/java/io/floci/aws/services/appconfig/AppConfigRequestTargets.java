package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Environment;
import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/** Keeps name resolution stable between IAM resource selection and handler execution. */
@RequestScoped
public class AppConfigRequestTargets implements AppConfigService.Pins {
    private final AppConfigService service;
    private final Map<String, Resolution<String>> applications = new HashMap<>();
    private final Map<Selector, Resolution<EnvironmentTarget>> environments = new HashMap<>();
    private final Map<Selector, Resolution<ProfileTarget>> profiles = new HashMap<>();

    public AppConfigRequestTargets(AppConfigService service) {
        this.service = service;
    }

    public String application(String identifier) {
        return resolve(applications, identifier, value -> service.resolveApplication(value).getId());
    }

    public EnvironmentTarget environment(String application, String environment) {
        return resolve(environments, new Selector(application, environment), selector -> {
            String applicationId = application(selector.application());
            Environment selected = service.resolveEnvironment(applicationId, selector.member());
            return new EnvironmentTarget(applicationId, selected.getId());
        });
    }

    /**
     * The configuration profile a request names, resolved once: IAM and the handler then act on the same profile
     * even if it is renamed, or deleted and created again under the old name, in between.
     */
    public ProfileTarget profile(String application, String profile) {
        return resolve(profiles, new Selector(application, profile), selector -> {
            String applicationId = application(selector.application());
            ConfigurationProfile selected = service.resolveConfigurationProfile(applicationId, selector.member());
            return new ProfileTarget(applicationId, selected.getId());
        });
    }

    @Override
    public String applicationId(String application) {
        return application(application);
    }

    @Override
    public String environmentId(String application, String environment) {
        return environment(application, environment).environmentId();
    }

    @Override
    public String profileId(String application, String profile) {
        return profile(application, profile).profileId();
    }

    public Environment getEnvironment(String application, String environment) {
        EnvironmentTarget target = environment(application, environment);
        // By the pinned IDs, and with the State the deployments give it: the stored record alone says
        // ReadyForDeployment while one is running.
        return service.getEnvironmentById(target.applicationId(), target.environmentId());
    }

    private static <K, V> V resolve(Map<K, Resolution<V>> cache, K key, Function<K, V> lookup) {
        Resolution<V> resolution = cache.computeIfAbsent(key, value -> {
            try {
                return new Resolution<>(lookup.apply(value), null);
            } catch (AwsException failure) {
                if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                    throw failure;
                }
                return new Resolution<>(null, failure);
            }
        });
        if (resolution.failure() != null) {
            throw resolution.failure();
        }
        return resolution.value();
    }

    public record EnvironmentTarget(String applicationId, String environmentId) {}

    public record ProfileTarget(String applicationId, String profileId) {}

    private record Selector(String application, String member) {}

    private record Resolution<V>(V value, AwsException failure) {}
}
