package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Resolves AppConfig names and configuration tokens to the resource IDs used by IAM. */
@ApplicationScoped
public class AppConfigResourceArns implements StoredResourceArns {
    private static final String HOSTED_VERSION_METADATA_TYPE = "hostedconfigurationversion";
    private static final Set<String> APPLICATION_TYPES = Set.of(
            AppConfigResourceType.APPLICATION.kind(), AppConfigResourceType.ENVIRONMENT.kind(),
            AppConfigResourceType.CONFIGURATION_PROFILE.kind(), HOSTED_VERSION_METADATA_TYPE,
            AppConfigResourceType.CONFIGURATION.kind(), AppConfigResourceType.DEPLOYMENT.kind());

    private final AppConfigService appConfig;
    private final AppConfigDataService data;
    private final RegionResolver regions;
    private final AppConfigRequestTargets targets;

    public AppConfigResourceArns(AppConfigService appConfig, AppConfigDataService data, RegionResolver regions,
                                 AppConfigRequestTargets targets) {
        this.appConfig = appConfig;
        this.data = data;
        this.regions = regions;
        this.targets = targets;
    }

    @Override
    public String namespace() {
        return "appconfig";
    }

    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return appConfig.storedArn(arn);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(appConfig.storedTags(arn));
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return AppConfigResourceType.APPLICATION.kind().equals(type) && names.size() == 1
                ? findByVariables(type, Map.of("ApplicationId", names.getFirst()), region) : Optional.empty();
    }

    @Override
    public Optional<String> findByVariables(String type, Map<String, String> variables, String region) {
        if (!region.equals(regions.getRegion())) {
            return Optional.empty();
        }
        try {
            if (AppConfigResourceType.DEPLOYMENT_STRATEGY.kind().equals(type)
                    && variables.containsKey("DeploymentStrategyId")) {
                String strategy = appConfig.getDeploymentStrategy(variables.get("DeploymentStrategyId")).getId();
                return Optional.of(regions.buildArn("appconfig", region, AppConfigResourceType.DEPLOYMENT_STRATEGY.resource(strategy)));
            }
            if (!APPLICATION_TYPES.contains(type) || !variables.containsKey("ApplicationId")) {
                return Optional.empty();
            }
            String application = targets.application(variables.get("ApplicationId"));
            String parent = AppConfigResourceType.APPLICATION.resource(application);
            AppConfigResourceType resourceType = HOSTED_VERSION_METADATA_TYPE.equals(type)
                    ? AppConfigResourceType.CONFIGURATION_PROFILE : AppConfigResourceType.forKind(type);
            String resource = switch (resourceType) {
                case APPLICATION -> parent;
                case ENVIRONMENT -> AppConfigResourceType.ENVIRONMENT.resource(application, environment(application, variables));
                case CONFIGURATION_PROFILE ->
                        AppConfigResourceType.CONFIGURATION_PROFILE.resource(application, profile(application, variables));
                case CONFIGURATION -> AppConfigResourceType.CONFIGURATION.resource(application, environment(application, variables),
                        profile(application, variables));
                case DEPLOYMENT -> variables.containsKey("DeploymentNumber")
                        ? AppConfigResourceType.DEPLOYMENT.resource(application, environment(application, variables),
                                deploymentNumber(variables.get("DeploymentNumber"))) : null;
                case null, default -> null;
            };
            return Optional.ofNullable(resource).map(value -> regions.buildArn("appconfig", region, value));
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public List<String> through(String member, String value, String region) {
        if (!"ConfigurationToken".equals(member) || !region.equals(regions.getRegion())) {
            return List.of();
        }
        Map<String, String> ids = data.configurationForToken(value);
        return List.of(regions.buildArn("appconfig", region,
                AppConfigResourceType.CONFIGURATION.resource(ids.get("ApplicationId"), ids.get("EnvironmentId"),
                        ids.get("ConfigurationProfileId"))));
    }

    private String environment(String application, Map<String, String> variables) {
        String identifier = variables.get("EnvironmentId");
        if (identifier == null) {
            throw new AwsException("ResourceNotFoundException", "Environment not named", 404);
        }
        return targets.environment(variables.get("ApplicationId"), identifier).environmentId();
    }

    private static String deploymentNumber(String value) {
        try {
            return Integer.toString(Integer.parseInt(value));
        } catch (NumberFormatException ignored) {
            // Keep an invalid path unresolved so the controller's integer binding still rejects it.
            return value;
        }
    }

    private String profile(String application, Map<String, String> variables) {
        String identifier = variables.get("ConfigurationProfileId");
        if (identifier == null) {
            throw new AwsException("ResourceNotFoundException", "Configuration profile not named", 404);
        }
        return targets.profile(variables.get("ApplicationId"), identifier).profileId();
    }
}
