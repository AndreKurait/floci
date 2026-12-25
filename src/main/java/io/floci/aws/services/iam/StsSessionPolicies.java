package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.regex.Pattern;

/** Resolves session policy statements before credentials become visible to any consumer. */
final class StsSessionPolicies {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Pattern ARN_MEMBER = Pattern.compile("PolicyArns\\.member\\.[0-9]+\\.arn");

    private StsSessionPolicies() {
    }

    record Resolved(String inline, List<String> managedArns) {
        Resolved {
            managedArns = List.copyOf(managedArns);
        }
    }

    static Resolved resolve(MultivaluedMap<String, String> params, String accountId, String partition,
                          IamService iamService) {
        String inline = params.getFirst("Policy");
        List<String> arns = params.keySet().stream().filter(key -> ARN_MEMBER.matcher(key).matches())
                .sorted().map(params::getFirst).toList();
        int length = inline == null ? 0 : inline.length();
        for (String arn : arns) {
            if (arn == null || arn.isBlank()) {
                throw new AwsException("ValidationError", "Session policy ARN must not be empty.", 400);
            }
            length += arn.length();
        }
        if (arns.size() > 10 || length > 2048) {
            throw new AwsException("ValidationError", "Session policies exceed the request size limit.", 400);
        }
        if (arns.isEmpty()) {
            return new Resolved(inline, List.of());
        }
        if (inline != null) {
            validate(inline);
        }
        for (String arn : arns) {
            AwsArnUtils.Arn parsed;
            try {
                parsed = AwsArnUtils.parse(arn);
            } catch (IllegalArgumentException malformed) {
                throw notAPolicyArn();
            }
            if (!"iam".equals(parsed.service()) || !parsed.region().isEmpty()
                    || !parsed.resource().startsWith(IamResourceType.POLICY.prefix())) {
                throw notAPolicyArn();
            }
            if (!partition.equals(parsed.partition())
                    || (!accountId.equals(parsed.accountId()) && !AwsManagedPolicies.isManagedPolicyArn(arn))) {
                throw noExistingPolicy();
            }
            String document = iamService.sessionPolicyDocument(accountId, arn);
            validate(document);
        }
        return new Resolved(inline, arns);
    }

    /** AWS's recorded answer to an ARN of something else than a policy. */
    private static AwsException notAPolicyArn() {
        return new AwsException("ValidationError", "At least one ARN in the request is not an IAM Managed Policy ARN.",
                400);
    }

    /** AWS's recorded answer to a policy ARN that no policy has. */
    static AwsException noExistingPolicy() {
        return new AwsException("ValidationError", "At least one Policy ARN in the PolicyArns parameter does not match "
                + "an existing IAM Managed Policy ARN.", 400);
    }

    private static void validate(String document) {
        try {
            JsonNode policy = MAPPER.readTree(document);
            JsonNode statements = policy == null ? null : policy.get("Statement");
            if (statements == null || (!statements.isObject() && !statements.isArray())) {
                throw new AwsException("MalformedPolicyDocument", "Session policy requires Statement.", 400);
            }
            if (statements.isArray()) {
                for (JsonNode statement : statements) {
                    if (!statement.isObject()) {
                        throw new AwsException("MalformedPolicyDocument", "Invalid session policy statement.", 400);
                    }
                }
            }
        } catch (JacksonException malformed) {
            throw new AwsException("MalformedPolicyDocument", "Invalid session policy document.", 400);
        }
    }
}
