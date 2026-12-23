package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AwsManagedPolicies;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.UnaryOperator;

/** The policies of a role that SAM generates. */
final class SamRolePolicies {

    private static final String AWS_POLICY = ":iam::aws:" + IamResourceType.POLICY.stem();

    private enum Kind { MANAGED, DOCUMENT, TEMPLATE, UNKNOWN }

    private final ObjectMapper mapper;

    SamRolePolicies(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    ObjectNode allow(String action, JsonNode resource) {
        ObjectNode statement = mapper.createObjectNode();
        statement.put("Action", action);
        statement.put("Effect", "Allow");
        statement.set("Resource", resource.deepCopy());
        return statement;
    }

    ObjectNode allow(List<String> actions, JsonNode resource) {
        ObjectNode statement = mapper.createObjectNode();
        actions.forEach(statement.putArray("Action")::add);
        statement.put("Effect", "Allow");
        statement.set("Resource", resource.deepCopy());
        return statement;
    }

    ObjectNode policy(String name, List<ObjectNode> statements) {
        ObjectNode policy = mapper.createObjectNode();
        policy.putObject("PolicyDocument").putArray("Statement").addAll(statements);
        policy.put("PolicyName", name);
        return policy;
    }

    /** The trust policy of a role that {@code service} assumes. */
    ObjectNode trust(String service) {
        ObjectNode trust = mapper.createObjectNode().put("Version", "2012-10-17");
        ObjectNode statement = trust.putArray("Statement").addObject().put("Effect", "Allow");
        statement.putObject("Principal").put("Service", ServicePrincipals.of(service));
        statement.put("Action", "sts:AssumeRole");
        return trust;
    }

    /** What delivering to a destination of {@code type} takes, one of SQS, SNS, EventBridge, Lambda and S3. */
    ObjectNode delivery(String type, String logicalId, JsonNode destination) {
        return policy(logicalId + type + "Policy", switch (type) {
            case "SQS" -> List.of(allow("sqs:SendMessage", destination));
            // SAM's own policy template spells the action in lower case.
            case "SNS" -> List.of(allow("sns:publish", destination));
            case "EventBridge" -> List.of(allow("events:PutEvents", destination));
            case "Lambda" -> List.of(allow("lambda:InvokeFunction", destination));
            default -> {
                ObjectNode objects = mapper.createObjectNode();
                objects.putArray("Fn::Join").add("/").addArray().add(destination.deepCopy()).add("*");
                yield List.of(allow("s3:PutObject", objects), allow("s3:ListBucket", destination));
            }
        });
    }

    /** Adds an inline policy, unless the role has one with the same document. */
    static void addInline(ObjectNode role, ObjectNode policy) {
        ArrayNode policies = inline(role);
        if (policies.valueStream().noneMatch(
                present -> present.path("PolicyDocument").equals(policy.path("PolicyDocument")))) {
            policies.add(policy);
        }
    }

    static ArrayNode inline(ObjectNode role) {
        return role.withObjectProperty("Properties").withArrayProperty("Policies");
    }

    /** Attaches the AWS managed policy {@code name} of the path {@code /service-role/}. */
    static void addManaged(ObjectNode role, String name) {
        addManaged(role, "/service-role/", name);
    }

    static void addManaged(ObjectNode role, String path, String name) {
        addManaged(role, awsPolicyArn(path + name));
    }

    /** Attaches a managed policy, unless the role has it. */
    private static void addManaged(ObjectNode role, JsonNode arn) {
        ArrayNode arns = role.withObjectProperty("Properties").withArrayProperty("ManagedPolicyArns");
        String name = awsPolicy(arn);
        if (arns.valueStream().noneMatch(present -> present.equals(arn)
                || name != null && name.equals(awsPolicy(present)))) {
            arns.add(arn);
        }
    }

    private static ObjectNode awsPolicyArn(String policy) {
        return JsonNodeFactory.instance.objectNode()
                .put("Fn::Sub", SamTransformProcessor.awsManagedPolicyArn(policy));
    }

    /** The path and name of the AWS managed policy that an ARN names in any partition, or {@code null}. */
    private static String awsPolicy(JsonNode arn) {
        String text = JsonNodes.asText(arn.isObject() ? arn.path("Fn::Sub") : arn, "");
        int start = text.indexOf(AWS_POLICY);
        return start < 0 ? null : text.substring(start + AWS_POLICY.length());
    }

    /**
     * Adds what the {@code Policies} of a function or a state machine declare: one or a list of managed policies, by
     * ARN or by the name of an AWS managed policy, policy documents and AWS SAM policy templates. What is none of these
     * is refused, as in SAM.
     */
    void addDeclared(ObjectNode role, String resourceId, JsonNode declared) {
        if (!SamTransformProcessor.isTruthy(declared)) {
            return;
        }
        List<JsonNode> policies = declared.isArray() ? declared.valueStream().toList() : List.of(declared);
        for (int index = 0; index < policies.size(); index++) {
            JsonNode policy = policies.get(index);
            String name = resourceId + "RolePolicy" + index;
            switch (kind(resourceId, policy)) {
                case MANAGED -> addManaged(role, inBranches(policy, SamRolePolicies::managedArn));
                case DOCUMENT -> inline(role).add(inBranches(policy, document -> named(name, document.deepCopy())));
                case TEMPLATE -> inline(role).add(inBranches(policy, template -> {
                    String templateName = template.propertyNames().iterator().next();
                    return named(name, SamPolicyTemplates.document(resourceId, templateName,
                            template.get(templateName)));
                }));
                case UNKNOWN -> throw SamTransformProcessor.invalidResource(resourceId,
                        "Policy at index " + index + " in the 'Policies' property is not valid");
            }
        }
    }

    private static Kind kind(String resourceId, JsonNode policy) {
        if (policy.isString()) {
            return Kind.MANAGED;
        }
        if (isChoice(policy)) {
            JsonNode choice = policy.get("Fn::If");
            if (choice.size() != 3) {
                throw SamTransformProcessor.invalidResource(resourceId, "Fn::If requires 3 arguments");
            }
            Kind first = kind(resourceId, choice.get(1));
            Kind second = kind(resourceId, choice.get(2));
            if (first == second || SamTransformProcessor.isNoValue(choice.get(2))) {
                return first;
            }
            if (SamTransformProcessor.isNoValue(choice.get(1))) {
                return second;
            }
            throw SamTransformProcessor.invalidResource(resourceId,
                    "Different policy types within the same Fn::If statement is unsupported. "
                            + "Separate different policy types into different Fn::If statements");
        }
        if (SamTransformProcessor.isIntrinsicObject(policy)) {
            return Kind.MANAGED;
        }
        if (policy.has("Statement")) {
            return Kind.DOCUMENT;
        }
        return policy.isObject() && policy.size() == 1
                && SamPolicyTemplates.has(policy.propertyNames().iterator().next()) ? Kind.TEMPLATE : Kind.UNKNOWN;
    }

    private static boolean isChoice(JsonNode policy) {
        return policy.isObject() && policy.size() == 1 && policy.path("Fn::If").isArray();
    }

    /** What {@code change} makes of the policy, or of the policy in each branch of an {@code Fn::If}. */
    private JsonNode inBranches(JsonNode policy, UnaryOperator<JsonNode> change) {
        if (SamTransformProcessor.isNoValue(policy)) {
            return policy.deepCopy();
        }
        if (!isChoice(policy)) {
            return change.apply(policy);
        }
        JsonNode choice = policy.get("Fn::If");
        ObjectNode changed = mapper.createObjectNode();
        changed.putArray("Fn::If").add(choice.get(0).deepCopy()).add(inBranches(choice.get(1), change))
                .add(inBranches(choice.get(2), change));
        return changed;
    }

    private ObjectNode named(String name, JsonNode document) {
        ObjectNode policy = mapper.createObjectNode().put("PolicyName", name);
        policy.set("PolicyDocument", document);
        return policy;
    }

    /** An AWS managed policy given by its name as an ARN, and anything else as it is. */
    private static JsonNode managedArn(JsonNode policy) {
        return policy.isString() ? AwsManagedPolicies.path(JsonNodes.asText(policy))
                .<JsonNode>map(path -> awsPolicyArn(path + JsonNodes.asText(policy))).orElse(policy)
                : policy.deepCopy();
    }
}
