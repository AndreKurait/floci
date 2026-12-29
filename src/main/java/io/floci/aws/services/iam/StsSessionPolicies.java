package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** Resolves session policy statements before credentials become visible to any consumer. */
final class StsSessionPolicies {
    /** Keeps the source in an error's location, which is what makes the location a line and a column. */
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .build();

    private static final List<String> EFFECTS = List.of("Allow", "Deny");

    /** What an error's text gives in place of the policy, which it never repeats. */
    private static final String SOURCE_LEFT_OUT =
            "REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled)";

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
        List<String> arns = StsQueryHandler.managedSessionPolicyArns(params);
        int length = inline == null ? 0 : inline.length();
        for (String arn : arns) {
            if (arn.isBlank()) {
                throw new AwsException("ValidationError", "Session policy ARN must not be empty.", 400);
            }
            length += arn.length();
        }
        if (arns.size() > 10 || length > 2048) {
            throw new AwsException("ValidationError", "Session policies exceed the request size limit.", 400);
        }
        checkInline(inline);
        if (arns.isEmpty()) {
            return new Resolved(inline, List.of());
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
            statements(read(iamService.sessionPolicyDocument(accountId, arn)));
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

    /**
     * Refuses an inline session policy that is no policy, as AWS records it on the three operations assuming a role: a
     * text that is no JSON with its reader's own message, a document without a statement, and an effect that is none of
     * the two. A request without a policy passes.
     */
    static void checkInline(String document) {
        if (document == null) {
            return;
        }
        for (JsonNode statement : statements(read(document))) {
            JsonNode effect = statement.get("Effect");
            if (effect != null && !(effect.isString() && EFFECTS.contains(JsonNodes.asText(effect)))) {
                throw malformed("Invalid effect: " + JsonNodes.asText(effect));
            }
        }
    }

    /**
     * The same for GetFederationToken, which AWS records answering a policy that ends too early with a sentence of its
     * own, and any other text that is no JSON as the operations assuming a role do.
     */
    static void checkFederatedInline(String document) {
        if (document == null) {
            return;
        }
        try {
            MAPPER.readTree(document);
        } catch (UnexpectedEndOfInputException endsEarly) {
            throw malformed("Syntax errors in policy.");
        } catch (JacksonException unreadable) {
            throw notJson(unreadable);
        }
        checkInline(document);
    }

    private static JsonNode read(String document) {
        try {
            return MAPPER.readTree(document);
        } catch (JacksonException unreadable) {
            throw notJson(unreadable);
        }
    }

    /** The statements of a policy, its lone statement included. A document without any is refused. */
    private static List<JsonNode> statements(JsonNode policy) {
        JsonNode declared = policy.get("Statement");
        if (declared == null || !(declared.isObject() || declared.isArray())) {
            throw withoutStatement();
        }
        if (declared.isObject()) {
            return List.of(declared);
        }
        List<JsonNode> statements = declared.valueStream().toList();
        if (!statements.stream().allMatch(JsonNode::isObject)) {
            throw withoutStatement();
        }
        return statements;
    }

    /**
     * AWS's answer to a text its JSON reader stops at: the reader's message with the line and the column. It is the
     * reader Floci has, an earlier version of it, which calls a property a field.
     */
    private static AwsException notJson(JacksonException unreadable) {
        String message = unreadable.getMessage();
        TokenStreamLocation location = unreadable.getLocation();
        if (location != null) {
            message = message.replace(location.sourceDescription(), SOURCE_LEFT_OUT);
        }
        return malformed("Unexpected IOException: " + message.replace("to start property name", "to start field name"));
    }

    private static AwsException withoutStatement() {
        return malformed("Syntax error at position (-1,-1)");
    }

    private static AwsException malformed(String message) {
        return new AwsException("MalformedPolicyDocument", message, 400);
    }
}
