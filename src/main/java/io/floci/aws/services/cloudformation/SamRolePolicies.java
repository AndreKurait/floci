package io.floci.aws.services.cloudformation;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** The policies SAM adds to a role it generates. */
final class SamRolePolicies {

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
        ArrayNode policies = role.withObjectProperty("Properties").withArrayProperty("Policies");
        if (policies.valueStream().noneMatch(
                present -> present.path("PolicyDocument").equals(policy.path("PolicyDocument")))) {
            policies.add(policy);
        }
    }

    static void addManaged(ObjectNode role, String name) {
        ArrayNode arns = role.withObjectProperty("Properties").withArrayProperty("ManagedPolicyArns");
        String arn = SamTransformProcessor.awsServiceRolePolicyArn(name);
        if (arns.valueStream().noneMatch(present -> arn.equals(present.path("Fn::Sub").asString("")))) {
            arns.addObject().put("Fn::Sub", arn);
        }
    }
}
