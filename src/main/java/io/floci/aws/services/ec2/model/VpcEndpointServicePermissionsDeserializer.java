package io.floci.aws.services.ec2.model;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.services.organizations.OrganizationsResourceType;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads both inherited persisted permission shapes without discarding upstream permission ids. */
@RegisterForReflection
public class VpcEndpointServicePermissionsDeserializer extends ValueDeserializer<List<VpcEndpointServicePermission>> {
    @Override
    public List<VpcEndpointServicePermission> deserialize(JsonParser parser, DeserializationContext context) {
        JsonNode value = context.readTree(parser);
        List<VpcEndpointServicePermission> result = new ArrayList<>();
        if (value.isObject()) {
            for (Map.Entry<String, JsonNode> entry : value.properties()) {
                if (entry.getKey().isBlank()) {
                    throw new IllegalArgumentException("Stored PrivateLink principals must not be empty.");
                }
                String id = requiredString(entry.getValue());
                result.add(new VpcEndpointServicePermission(entry.getKey(), principalType(entry.getKey()), id));
            }
        } else if (value.isArray()) {
            for (JsonNode entry : value) {
                if (!entry.isObject()) {
                    throw new IllegalArgumentException("Stored PrivateLink permissions must be objects.");
                }
                String principal = requiredString(entry.path("principal"));
                String type = optionalString(entry.path("principalType"));
                result.add(new VpcEndpointServicePermission(principal, type == null ? principalType(principal) : type,
                        optionalString(entry.path("servicePermissionId"))));
            }
        } else {
            throw new IllegalArgumentException("Stored PrivateLink permissions must be a list or principal map.");
        }
        return result;
    }

    static List<VpcEndpointServicePermission> fromMap(Map<String, String> principals) {
        List<VpcEndpointServicePermission> result = new ArrayList<>();
        principals.forEach((principal, id) -> {
            if (principal == null || principal.isBlank() || id == null || id.isBlank()) {
                throw new IllegalArgumentException("Stored PrivateLink principals and permission ids must not be empty.");
            }
            result.add(new VpcEndpointServicePermission(principal, principalType(principal), id));
        });
        return result;
    }

    private static String requiredString(JsonNode value) {
        if (!value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("Stored PrivateLink permission values must be nonempty strings.");
        }
        return value.asString();
    }

    private static String optionalString(JsonNode value) {
        return value.isMissingNode() || value.isNull() ? null : requiredString(value);
    }

    private static String principalType(String principal) {
        if ("*".equals(principal)) {
            return "All";
        }
        if (!AwsArnUtils.isArn(principal)) {
            return null;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(principal);
        if ("iam".equals(arn.service())) {
            if (IamResourceType.ROOT.prefix().equals(arn.resource())) {
                return "Account";
            }
            if (arn.resource().startsWith(IamResourceType.ROLE.prefix())) {
                return "Role";
            }
            if (arn.resource().startsWith(IamResourceType.USER.prefix())) {
                return "User";
            }
        } else if ("organizations".equals(arn.service())
                && arn.resource().startsWith(OrganizationsResourceType.ORGANIZATIONAL_UNIT.prefix())) {
            return "OrganizationUnit";
        }
        return null;
    }
}
