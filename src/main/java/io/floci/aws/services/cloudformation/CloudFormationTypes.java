package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The resource types this deployment can provision, as {@code ListTypes} and {@code DescribeType} report them: every
 * type a provisioner serves whose service is enabled, plus the {@code AWS::Serverless::} types of the SAM transform.
 * They are public, activated, fully mutable resource types, so a client asks what it can deploy rather than keeping
 * a list of its own.
 */
@ApplicationScoped
public class CloudFormationTypes {

    /** The types the SAM transform expands, which no provisioner serves as such. */
    static final List<String> TRANSFORM_TYPES = List.of("AWS::Serverless::Api", "AWS::Serverless::Application",
            "AWS::Serverless::Connector", "AWS::Serverless::Function", "AWS::Serverless::GraphQLApi",
            "AWS::Serverless::HttpApi", "AWS::Serverless::LayerVersion", "AWS::Serverless::SimpleTable",
            "AWS::Serverless::StateMachine", "AWS::Serverless::WebFunction", "AWS::Serverless::WebSocketApi");

    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 100;

    /** One resource type as the two operations describe it. */
    public record TypeInfo(String typeName, String description) {
    }

    private final CloudFormationResourceRegistry registry;

    @Inject
    public CloudFormationTypes(CloudFormationResourceRegistry registry) {
        this.registry = registry;
    }

    /**
     * One page of the types, in name order. Only the public resource types exist here, so a request for another
     * visibility, a module or a hook, or a deprecated type, lists none, as the service does for a category it has
     * nothing in.
     */
    public PaginatedResult<TypeInfo> list(String visibility, String type, String deprecatedStatus,
                                           String provisioningType, Integer maxResults, String nextToken) {
        requireOneOf("Visibility", visibility, "PUBLIC", "PRIVATE");
        requireOneOf("Type", type, "RESOURCE", "MODULE", "HOOK");
        requireOneOf("DeprecatedStatus", deprecatedStatus, "LIVE", "DEPRECATED");
        requireOneOf("ProvisioningType", provisioningType, "NON_PROVISIONABLE", "IMMUTABLE", "FULLY_MUTABLE");
        boolean matches = (visibility == null || "PUBLIC".equals(visibility))
                && (type == null || "RESOURCE".equals(type))
                && (deprecatedStatus == null || "LIVE".equals(deprecatedStatus))
                && (provisioningType == null || "FULLY_MUTABLE".equals(provisioningType));
        List<TypeInfo> all = matches ? all() : List.of();
        return Pagination.paginate(all, TypeInfo::typeName, maxResults, nextToken, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE,
                "ValidationError", "NextToken");
    }

    /** The type named {@code typeName}, or {@code TypeNotFoundException} for one this deployment does not provision. */
    public TypeInfo describe(String type, String typeName) {
        requireOneOf("Type", type, "RESOURCE", "MODULE", "HOOK");
        if (typeName == null || typeName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Either TypeName or Arn must be specified.", 400);
        }
        if (type != null && !"RESOURCE".equals(type)) {
            throw notFound(typeName);
        }
        return all().stream().filter(info -> info.typeName().equals(typeName)).findFirst()
                .orElseThrow(() -> notFound(typeName));
    }

    private List<TypeInfo> all() {
        TreeSet<String> names = new TreeSet<>(registry.registeredTypes());
        names.removeIf(registry::isServiceDisabled);
        names.addAll(TRANSFORM_TYPES);
        List<TypeInfo> types = new ArrayList<>(names.size());
        for (String name : names) {
            types.add(new TypeInfo(name, "The " + name + " resource type"));
        }
        return types;
    }

    /** The resource provider schema of {@code info}: its name and description, and that it takes any property. */
    public static String schema(TypeInfo info) {
        return "{\"typeName\":\"" + info.typeName() + "\",\"description\":\"" + info.description()
                + "\",\"additionalProperties\":true,\"properties\":{}}";
    }

    /** The ARN {@code ListTypes} and {@code DescribeType} give a public type, in {@code region}'s partition. */
    public static String arn(String region, String typeName) {
        return AwsArnUtils.Arn.of("cloudformation", region, "", "type/resource/" + typeName.replace("::", "-"))
                .toString();
    }

    private static AwsException notFound(String typeName) {
        return new AwsException("TypeNotFoundException",
                "The type '" + typeName + "' cannot be found.", 404);
    }

    private static void requireOneOf(String name, String value, String... allowed) {
        if (value == null) {
            return;
        }
        for (String candidate : allowed) {
            if (candidate.equals(value)) {
                return;
            }
        }
        throw new AwsException("ValidationError", "Value '" + value + "' at '" + Character.toLowerCase(name.charAt(0))
                + name.substring(1) + "' failed to satisfy constraint: Member must satisfy enum value set: "
                + List.of(allowed), 400);
    }
}
