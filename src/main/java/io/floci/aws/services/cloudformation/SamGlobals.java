package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * What the {@code Globals} of a SAM template may set: the sections and properties of {@code globals.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>. "Any
 * resources and properties that are not included in the previous list are not supported"
 * (<a href="https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-template-anatomy-globals.html">Globals</a>).
 */
final class SamGlobals {

    private static final Set<String> MICROVM_IMAGE = Set.of("BuildRoleArn", "BaseImageArn", "BaseImageVersion",
            "Logging", "EgressNetworkConnectors", "CpuConfigurations", "Resources", "AdditionalOsCapabilities", "Hooks",
            "EnvironmentVariables", "Tags", "PropagateTags");

    private static final Map<String, Set<String>> SECTIONS = new TreeMap<>(Map.ofEntries(
            Map.entry("Function", Set.of("Handler", "Runtime", "CodeUri", "DeadLetterQueue", "Description",
                    "MemorySize", "Timeout", "VpcConfig", "Environment", "Tags", "PropagateTags", "Tracing",
                    "KmsKeyArn", "AutoPublishAlias", "AutoPublishAliasAllProperties", "Layers",
                    "DeploymentPreference", "RolePath", "PermissionsBoundary", "ReservedConcurrentExecutions",
                    "ProvisionedConcurrencyConfig", "AssumeRolePolicyDocument", "EventInvokeConfig",
                    "FileSystemConfigs", "CodeSigningConfigArn", "Architectures", "SnapStart", "EphemeralStorage",
                    "FunctionUrlConfig", "RuntimeManagementConfig", "RuntimeConfig", "LoggingConfig",
                    "RecursiveLoop", "SourceKMSKeyArn", "TenancyConfig", "DurableConfig", "AcceleratorConfig",
                    "CapacityProviderConfig", "FunctionScalingConfig", "PublishToLatestPublished",
                    "VersionDeletionPolicy")),
            Map.entry("Api", Set.of("Auth", "Name", "DefinitionUri", "CacheClusterEnabled", "CacheClusterSize",
                    "MergeDefinitions", "Variables", "EndpointConfiguration", "MethodSettings", "BinaryMediaTypes",
                    "MinimumCompressionSize", "Cors", "GatewayResponses", "AccessLogSetting", "CanarySetting",
                    "TracingEnabled", "OpenApiVersion", "Domain", "AlwaysDeploy", "PropagateTags", "SecurityPolicy",
                    "EndpointAccessMode")),
            Map.entry("HttpApi", Set.of("Auth", "AccessLogSettings", "StageVariables", "Tags", "CorsConfiguration",
                    "DefaultRouteSettings", "Domain", "RouteSettings", "FailOnWarnings", "PropagateTags")),
            Map.entry("WebSocketApi", Set.of("AccessLogSettings", "ApiKeySelectionExpression", "DefaultRouteSettings",
                    "DisableExecuteApiEndpoint", "DisableSchemaValidation", "Domain", "FailOnWarnings",
                    "IpAddressType", "PropagateTags", "RouteSelectionExpression", "RouteSettings", "StageVariables",
                    "Tags")),
            Map.entry("WebFunction", Set.of("Runtime", "Timeout", "EnvironmentVariables", "ExecutionRoleArn",
                    "AuthType", "KmsKeyArn", "LoggingConfig", "ScalingConfig", "ThrottleConfig",
                    "MaxConcurrencyPerEnvironment", "EgressNetworkConnectorArn", "EndpointType",
                    "AutoDeploymentMode", "ReplicaRegions", "Tags")),
            Map.entry("SimpleTable", Set.of("SSESpecification")),
            Map.entry("StateMachine", Set.of("PropagateTags")),
            Map.entry("LayerVersion", Set.of("PublishLambdaVersion")),
            Map.entry("CapacityProvider", Set.of("VpcConfig", "OperatorRole", "Tags", "InstanceRequirements",
                    "ScalingConfig", "KmsKeyArn", "PropagateTags", "LoggingConfig", "ManagedResourceTags")),
            Map.entry("NetworkConnector", Set.of("OperatorRole", "Tags", "PropagateTags")),
            // SAM's code and the page of the Globals section spell this one differently.
            Map.entry("MicroVMImage", MICROVM_IMAGE),
            Map.entry("MicrovmImage", MICROVM_IMAGE)));

    private SamGlobals() {
    }

    /**
     * Refuses a section or property SAM doesn't take, whose settings no resource would have.
     *
     * @throws AwsException {@code ValidationError}
     */
    static void check(JsonNode globals) {
        if (!globals.isObject()) {
            throw invalid("It must be a non-empty dictionary");
        }
        globals.properties().forEach(section -> {
            Set<String> supported = SECTIONS.get(section.getKey());
            if (supported == null) {
                throw invalid("'" + section.getKey() + "' is not supported. Must be one of the following values - "
                        + SECTIONS.keySet().stream().collect(Collectors.joining("', '", "['", "']")));
            }
            if (!section.getValue().isObject()) {
                throw invalid("Value of '" + section.getKey() + "' must be a dictionary");
            }
            section.getValue().propertyNames().forEach(property -> {
                if (!supported.contains(property)) {
                    throw invalid("'" + property + "' is not a supported property of '" + section.getKey() + "'.");
                }
            });
        });
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", "'Globals' section is invalid. " + message, 400);
    }
}
