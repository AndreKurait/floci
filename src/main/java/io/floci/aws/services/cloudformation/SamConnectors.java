package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The connectors of a SAM template: each {@code AWS::Serverless::Connector}, and each member of a resource's
 * {@code Connectors}, whose source is that resource. A connector lets its source read or write its destination by a
 * policy of a role, topic or queue, or by a Lambda permission. The policies are those of the "AWS SAM connector
 * reference" in the AWS SAM Developer Guide.
 */
final class SamConnectors {

    private static final String TYPE = "AWS::Serverless::Connector";
    private static final String RESOURCE_NAME = "cloudformation/sam-connectors.json";
    private static final JsonNode PROFILES = load();
    private static final Map<String, String> EXPANDED_TYPES = Map.of(
            "AWS::Serverless::Function", "AWS::Lambda::Function",
            "AWS::Serverless::StateMachine", "AWS::StepFunctions::StateMachine",
            "AWS::Serverless::Api", "AWS::ApiGateway::RestApi",
            "AWS::Serverless::HttpApi", "AWS::ApiGatewayV2::Api",
            "AWS::Serverless::SimpleTable", "AWS::DynamoDB::Table");

    /** One end of a connector: the resource of the template, or {@code null}, its type and what a policy says of it. */
    private record End(String logicalId, String type, Map<String, JsonNode> values) {
    }

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final Map<String, JsonNode> connectors = new LinkedHashMap<>();
    private final Map<String, String> writtenTypes = new HashMap<>();

    /** Takes the connectors out of {@code resources}, before anything is expanded. */
    SamConnectors(ObjectMapper mapper, ObjectNode resources) {
        this.mapper = mapper;
        this.resources = resources;
        for (String id : List.copyOf(resources.propertyNames())) {
            JsonNode resource = resources.get(id);
            writtenTypes.put(id, JsonNodes.asText(resource.path("Type"), ""));
            if (resource instanceof ObjectNode source && source.has("Connectors")) {
                requireMap(id, "Attribute 'Connectors'", source.path("Connectors")).properties().forEach(member -> {
                    SamTransformProcessor.requireUnused(resources, id, id + member.getKey(), TYPE);
                    connectors.put(id + member.getKey(), embedded(id, member.getKey(), member.getValue()));
                });
                source.remove("Connectors");
            }
        }
        for (String id : List.copyOf(resources.propertyNames())) {
            if (TYPE.equals(writtenTypes.get(id))) {
                connectors.put(id, resources.remove(id));
            }
        }
    }

    /** Adds a connector that the expansion of a resource needs. */
    void add(String id, JsonNode connector) {
        SamTransformProcessor.requireUnused(resources, id, id, TYPE);
        if (connectors.putIfAbsent(id, connector) != null) {
            throw invalid(id, "The template has a connector of this name that a resource of it needs too.");
        }
    }

    private static JsonNode embedded(String sourceId, String name, JsonNode declared) {
        JsonNode connector = requireMap(sourceId + name, "The connector '" + name + "'", declared).deepCopy();
        ObjectNode properties = (ObjectNode) requireMap(sourceId, "'Connectors." + name + ".Properties'",
                connector.path("Properties"));
        ObjectNode source = properties.putObject("Source").put("Id", sourceId);
        JsonNode reference = properties.remove("SourceReference");
        if (reference != null) {
            requireMap(sourceId, "'Connectors." + name + ".Properties.SourceReference'", reference);
            if (reference.has("Id")) {
                throw invalid(name, "'Id' shouldn't be defined in 'SourceReference'.");
            }
            source.setAll((ObjectNode) reference);
        }
        return connector;
    }

    /** Adds what the connectors generate, when the resources that they connect are expanded. */
    void expand() {
        Map<String, Set<String>> generatedBy = new LinkedHashMap<>();
        connectors.forEach((id, connector) -> {
            JsonNode properties = connector.path("Properties");
            for (String property : List.of("Source", "Destination", "Permissions")) {
                if (!properties.hasNonNull(property)) {
                    throw invalid(id, "Missing required property '" + property + "'.");
                }
            }
            JsonNode source = properties.path("Source");
            JsonNode destination = properties.path("Destination");
            if (destination.isArray() && destination.isEmpty()) {
                throw invalid(id, "'Destination' is an empty list");
            }
            Set<String> generated = new TreeSet<>();
            for (int index = 0; index < (destination.isArray() ? destination.size() : 1); index++) {
                JsonNode target = destination.isArray() ? destination.get(index) : destination;
                End from = end(id, source, target);
                End to = end(id, target, source);
                Map<String, ObjectNode> added = connect(id, properties.path("Permissions"), from, to,
                        destination.isArray() ? "Destination" + index : "");
                added.forEach((addedId, resource) -> {
                    SamTransformProcessor.requireUnused(resources, id, addedId,
                            JsonNodes.asText(resource.path("Type")));
                    connector.properties().stream()
                            .filter(attribute -> !Set.of("Type", "Properties", "Metadata").contains(attribute.getKey()))
                            .forEach(attribute -> resource.set(attribute.getKey(), attribute.getValue().deepCopy()));
                    ObjectNode metadata = resource.putObject("Metadata");
                    if (connector.path("Metadata") instanceof ObjectNode written) {
                        metadata.setAll(written);
                    }
                    ObjectNode ends = metadata.withObjectProperty("aws:sam:connectors").putObject(id);
                    ends.putObject("Source").put("Type", writtenType(from));
                    ends.putObject("Destination").put("Type", writtenType(to));
                    resources.set(addedId, resource);
                });
                generated.addAll(added.keySet());
            }
            generatedBy.put(id, generated);
        });
        // At the end, as what a connector generates has its DependsOn, which can name any other connector.
        generatedBy.forEach(this::replaceDependency);
    }

    private String writtenType(End end) {
        return end.logicalId() == null ? end.type() : writtenTypes.getOrDefault(end.logicalId(), end.type());
    }

    private Map<String, ObjectNode> connect(String id, JsonNode permissions, End source, End destination,
                                            String suffix) {
        JsonNode profile = PROFILES.path(source.type()).path(destination.type());
        String pair = "from " + source.type() + " to " + destination.type();
        if (profile.isMissingNode()) {
            throw invalid(id, "Unable to create connector " + pair
                    + "; it's not supported or the template is invalid.");
        }
        Set<String> wanted = wanted(id, permissions, profile, pair);
        JsonNode access = fill(id, profile.path("access"), source, destination);
        String type = JsonNodes.asText(profile.path("type"));
        if ("AWS::Lambda::Permission".equals(type)) {
            Map<String, ObjectNode> added = new LinkedHashMap<>();
            wanted.forEach(name -> {
                ObjectNode permission = mapper.createObjectNode().put("Type", type);
                ((ObjectNode) permission.putObject("Properties").setAll((ObjectNode) access.path(name)))
                        .set("FunctionName", value(id, destination, "Destination", "Arn", "Lambda function ARN"));
                added.put(id + name + "LambdaPermission" + suffix, permission);
            });
            return added;
        }
        ObjectNode policy = mapper.createObjectNode().put("Type", type);
        ObjectNode properties = policy.putObject("Properties");
        ArrayNode statements = properties.putObject("PolicyDocument").put("Version", "2012-10-17")
                .putArray("Statement");
        wanted.forEach(name -> statements.addAll((ArrayNode) access.path(name)));
        String policyId = id + switch (type) {
            case "AWS::SNS::TopicPolicy" -> {
                properties.putArray("Topics").add(value(id, destination, "Destination", "Arn", "SNS topic ARN"));
                yield "TopicPolicy";
            }
            case "AWS::SQS::QueuePolicy" -> {
                properties.putArray("Queues").add(value(id, destination, "Destination", "QueueUrl", "SQS queue URL"));
                yield "QueuePolicy";
            }
            default -> {
                String side = JsonNodes.asText(profile.path("role"));
                properties.putArray("Roles").add(value(id, "Source".equals(side) ? source : destination, side,
                        "RoleName", "IAM role name"));
                yield "Policy";
            }
        } + suffix;
        dependents(JsonNodes.asText(profile.path("dependent"), ""), source, destination)
                .forEach(dependent -> dependOn(dependent, policyId));
        return Map.of(policyId, policy);
    }

    private static Set<String> wanted(String id, JsonNode permissions, JsonNode profile, String pair) {
        Set<String> valid = new TreeSet<>(profile.path("access").propertyNames());
        Set<String> wanted = new TreeSet<>();
        permissions.forEach(permission -> wanted.add(JsonNodes.asText(permission)));
        if (!permissions.isArray() || wanted.isEmpty()) {
            throw invalid(id, "'Permissions' cannot be empty; valid values are: " + String.join(", ", valid) + ".");
        }
        if (!valid.containsAll(wanted)) {
            throw invalid(id, "Unsupported 'Permissions' provided for connector " + pair + "; valid values are: "
                    + String.join(", ", valid) + ".");
        }
        List<List<String>> combinations = new ArrayList<>();
        profile.path("combinations").forEach(names ->
                combinations.add(names.valueStream().map(JsonNodes::asText).toList()));
        if (!combinations.isEmpty() && !combinations.contains(List.copyOf(wanted))) {
            throw invalid(id, "Unsupported 'Permissions' provided for connector " + pair + "; valid combinations are: "
                    + String.join(", ", combinations.stream().map(names -> String.join(" + ", names)).toList()) + ".");
        }
        return wanted;
    }

    /** What must wait for the policy: the only event source mapping between both ends, or the source. */
    private List<String> dependents(String dependent, End source, End destination) {
        if (source.logicalId() == null || dependent.isEmpty()) {
            return List.of();
        }
        if ("Source".equals(dependent)) {
            return List.of(source.logicalId());
        }
        List<String> mappings = resources.properties().stream()
                .filter(resource -> "AWS::Lambda::EventSourceMapping".equals(
                        JsonNodes.asText(resource.getValue().path("Type"), "")))
                .filter(resource -> {
                    JsonNode properties = resource.getValue().path("Properties");
                    return source.logicalId().equals(resourceOf(properties.path("EventSourceArn")))
                            && resourceOf(properties.path("FunctionName")) != null
                            && resourceOf(properties.path("FunctionName")).equals(destination.logicalId());
                }).map(Map.Entry::getKey).toList();
        return mappings.size() == 1 ? mappings : List.of();
    }

    private void dependOn(String id, String dependency) {
        List<String> present = dependencies(resources.path(id));
        if (!present.contains(dependency)) {
            present.add(dependency);
        }
        setDependencies(id, present);
    }

    private void replaceDependency(String connectorId, Set<String> generated) {
        for (String id : List.copyOf(resources.propertyNames())) {
            List<String> present = dependencies(resources.path(id));
            if (present.remove(connectorId)) {
                generated.stream().filter(added -> !present.contains(added)).forEach(present::add);
                setDependencies(id, present);
            }
        }
    }

    private static List<String> dependencies(JsonNode resource) {
        JsonNode dependsOn = resource.path("DependsOn");
        List<String> present = new ArrayList<>();
        if (dependsOn.isString()) {
            present.add(JsonNodes.asText(dependsOn));
        }
        dependsOn.forEach(dependency -> present.add(JsonNodes.asText(dependency)));
        return present;
    }

    private void setDependencies(String id, List<String> dependencies) {
        dependencies.forEach(((ObjectNode) resources.get(id)).putArray("DependsOn")::add);
    }

    private End end(String connectorId, JsonNode reference, JsonNode other) {
        boolean named = reference.has("Id");
        if (!reference.isObject() || named == reference.propertyNames().stream()
                .anyMatch(name -> !Set.of("Id", "Qualifier").contains(name))) {
            throw invalid(connectorId, "Must provide 'Id' (with optional 'Qualifier') or a supported combination of "
                    + "other properties.");
        }
        String type = JsonNodes.asText(reference.path("Type"), "");
        if (!named) {
            if (type.isEmpty()) {
                throw invalid(connectorId, "'Type' is missing or not a string.");
            }
            Map<String, JsonNode> values = new HashMap<>();
            reference.properties().stream().filter(value -> !value.getValue().isNull())
                    .forEach(value -> values.put(value.getKey(), value.getValue()));
            return new End(null, EXPANDED_TYPES.getOrDefault(type, type), values);
        }
        String id = reference.path("Id").isString() ? JsonNodes.asText(reference.path("Id")) : "";
        if (id.isEmpty()) {
            throw invalid(connectorId, "'Id' is missing or not a string.");
        }
        if (!resources.has(id)) {
            throw invalid(connectorId, "Unable to find resource with logical ID '" + id + "'.");
        }
        String expandedType = JsonNodes.asText(resources.path(id).path("Type"), "");
        Map<String, JsonNode> values = values(id, expandedType, other);
        if (reference.hasNonNull("Qualifier")) {
            values.put("Qualifier", reference.get("Qualifier"));
        }
        return new End(id, expandedType, values);
    }

    /** What a policy can say of the resource {@code id}. A role counts only as another resource of the template. */
    private Map<String, JsonNode> values(String id, String type, JsonNode other) {
        ObjectNode ref = mapper.createObjectNode().put("Ref", id);
        JsonNode properties = resources.path(id).path("Properties");
        Map<String, JsonNode> values = new HashMap<>();
        values.put("Arn", Set.of("AWS::StepFunctions::StateMachine", "AWS::SNS::Topic", "AWS::AppSync::GraphQLApi",
                "AWS::AppSync::DataSource").contains(type) ? ref : attribute(id, "Arn"));
        JsonNode role = switch (type) {
            case "AWS::Lambda::Function" -> properties.path("Role");
            case "AWS::StepFunctions::StateMachine" -> {
                values.put("Name", attribute(id, "Name"));
                yield properties.path("RoleArn");
            }
            case "AWS::AppSync::DataSource" -> properties.path("ServiceRoleArn");
            case "AWS::Events::Rule" -> ruleRole(properties, other);
            case "AWS::SQS::Queue" -> {
                values.put("QueueUrl", ref);
                yield null;
            }
            case "AWS::ApiGateway::RestApi", "AWS::ApiGatewayV2::Api" -> {
                values.put("ResourceId", ref);
                values.put("Qualifier", mapper.getNodeFactory().stringNode("*"));
                yield null;
            }
            case "AWS::AppSync::GraphQLApi" -> {
                values.put("ResourceId", attribute(id, "ApiId"));
                yield null;
            }
            default -> null;
        };
        String roleId = resourceOf(role);
        if (roleId != null) {
            values.put("RoleName", mapper.createObjectNode().put("Ref", roleId));
        }
        return values;
    }

    /** The role with which a rule calls the other end of the connector. */
    private static JsonNode ruleRole(JsonNode rule, JsonNode other) {
        for (JsonNode target : rule.path("Targets")) {
            String id = resourceOf(target.path("Arn"));
            if (id != null && id.equals(JsonNodes.asText(other.path("Id"), null))
                    || other.hasNonNull("Arn") && other.path("Arn").equals(target.path("Arn"))) {
                return target.path("RoleArn");
            }
        }
        return null;
    }

    private ObjectNode attribute(String id, String name) {
        ObjectNode attribute = mapper.createObjectNode();
        attribute.putArray("Fn::GetAtt").add(id).add(name);
        return attribute;
    }

    /** The logical ID in a {@code Ref} or an {@code Fn::GetAtt} of one attribute, or {@code null}. */
    private static String resourceOf(JsonNode value) {
        if (value == null || !SamTransformProcessor.isIntrinsicObject(value)) {
            return null;
        }
        if (value.path("Ref").isString()) {
            return JsonNodes.asText(value.path("Ref"));
        }
        JsonNode attribute = value.path("Fn::GetAtt");
        List<String> parts = attribute.isString() ? List.of(JsonNodes.asText(attribute).split("\\."))
                : attribute.valueStream().map(part -> JsonNodes.asText(part, "")).toList();
        return parts.size() == 2 ? parts.getFirst() : null;
    }

    private static JsonNode value(String connectorId, End end, String side, String name, String description) {
        JsonNode value = end.values().get(name);
        if (value == null) {
            throw invalid(connectorId, "Unable to get " + description + " from '" + side + "' resource.");
        }
        return value.deepCopy();
    }

    private JsonNode fill(String connectorId, JsonNode node, End source, End destination) {
        if (node.isObject()) {
            ObjectNode filled = mapper.createObjectNode();
            node.properties().forEach(member -> filled.set(member.getKey(),
                    fill(connectorId, member.getValue(), source, destination)));
            return filled;
        }
        if (node.isArray()) {
            ArrayNode filled = mapper.createArrayNode();
            node.forEach(item -> filled.add(fill(connectorId, item, source, destination)));
            return filled;
        }
        String text = JsonNodes.asText(node);
        ObjectNode variables = mapper.createObjectNode();
        for (Map.Entry<String, End> side : List.of(Map.entry("Source", source),
                Map.entry("Destination", destination))) {
            for (String name : List.of("Arn", "ResourceId", "Name", "Qualifier")) {
                String variable = "%{" + side.getKey() + "." + name + "}";
                if (!text.contains(variable)) {
                    continue;
                }
                JsonNode value = side.getValue().values().get(name);
                if (value == null) {
                    throw invalid(connectorId, side.getKey() + "." + name + " is missing.");
                }
                if (text.equals(variable)) {
                    return value.deepCopy();
                }
                text = text.replace(variable, "${" + side.getKey() + name + "}");
                variables.set(side.getKey() + name, value.deepCopy());
            }
        }
        if (!text.contains("${")) {
            return mapper.getNodeFactory().stringNode(text);
        }
        ObjectNode substituted = mapper.createObjectNode();
        if (variables.isEmpty()) {
            return substituted.put("Fn::Sub", text);
        }
        substituted.putArray("Fn::Sub").add(text).add(variables);
        return substituted;
    }

    private static JsonNode requireMap(String id, String what, JsonNode value) {
        if (!value.isObject()) {
            throw invalid(id, what + " should be a map.");
        }
        return value;
    }

    private static RuntimeException invalid(String id, String reason) {
        return SamTransformProcessor.invalidResource(id, reason);
    }

    private static JsonNode load() {
        try (InputStream in = SamConnectors.class.getClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException("Resource not found on the classpath: " + RESOURCE_NAME);
            }
            return JacksonConfig.jsonMapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + RESOURCE_NAME, e);
        }
    }
}
