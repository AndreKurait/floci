package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The unique id a resource's policy keeps each role or user it names by. The IAM User Guide says a role's ARN in a
 * {@code Principal} element "transforms to the role's unique principal ID when you save the policy", that it is shown
 * by "a reverse transformation back to the role ARN", and that once the principal is deleted "The policy no longer
 * applies, even if you recreate the role" and "the principal ID appears in resource-based policies because AWS can no
 * longer map it back to a valid ARN". AWS's evaluation suite records {@code GetBucketPolicy} answering so for a deleted
 * user, and {@code GetQueueAttributes} for a deleted user, a deleted role and a session of one. A user renamed is
 * mapped back to its new ARN, the guide saying "resource-based policies in Amazon S3 are automatically updated to use
 * the new name and path".
 */
public final class PolicyPrincipalIds {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private PolicyPrincipalIds() {
    }

    /**
     * The unique id {@code idOf} gives each principal of the {@code AWS} type a {@code Principal} element of
     * {@code policy} names that IAM resolves when the policy is saved ({@link StoredPolicyForm#resolvedOnSave}), by
     * its ARN; empty for a policy that is not JSON.
     */
    public static Map<String, String> kept(String policy, Function<String, Optional<String>> idOf) {
        return keptOfAll(policy, arn -> StoredPolicyForm.resolvedOnSave(arn) ? idOf.apply(arn) : Optional.empty());
    }

    /**
     * The unique id {@code iam} holds each role, user and role session under that a {@code Principal} element of
     * {@code policy} names, by its ARN, a session's being its role's with its name ({@link IamService#heldSessionId}).
     * Null, which a stored resource keeps as nothing, when it names none IAM holds and when there is no IAM.
     */
    public static Map<String, String> keptBy(IamService iam, String policy) {
        if (iam == null) {
            return null;
        }
        Map<String, String> kept = keptOfAll(policy, arn -> StoredPolicyForm.resolvedOnSave(arn)
                ? iam.heldPrincipalId(arn) : iam.heldSessionId(arn));
        return kept.isEmpty() ? null : kept;
    }

    /**
     * {@code policy} as it is shown and evaluated with the ids {@link #keptBy} gave ({@link #shown}): a principal IAM
     * holds no more, deleted or another made under its name, is written as its id, and so is each when there is no IAM.
     */
    public static String shownBy(IamService iam, String policy, Map<String, String> kept) {
        return shown(policy, kept, (arn, id) -> iam == null ? Optional.empty() : StoredPolicyForm.resolvedOnSave(arn)
                ? iam.heldPrincipalArnById(arn, id) : iam.heldSessionId(arn).filter(id::equals).map(held -> arn));
    }

    private static Map<String, String> keptOfAll(String policy, Function<String, Optional<String>> idOf) {
        Map<String, String> kept = new HashMap<>();
        Optional<JsonNode> document = read(policy);
        if (document.isEmpty()) {
            return kept;
        }
        for (Named named : awsPrincipals(statements(document.get()))) {
            String arn = named.arn();
            idOf.apply(arn).ifPresent(id -> kept.put(arn, id));
        }
        return kept;
    }

    /**
     * {@code policy} as it is shown and evaluated: each principal {@code kept} gives an id written as the ARN
     * {@code heldArn} gives that id from the ARN it was kept by, a user renamed since shown under its new name and
     * path, or as the id itself when {@code heldArn} gives none, the principal deleted; {@code policy} itself when each
     * is still held under the ARN it was kept by.
     */
    public static String shown(String policy, Map<String, String> kept,
                               BiFunction<String, String, Optional<String>> heldArn) {
        if (policy == null || kept == null || kept.isEmpty()) {
            return policy;
        }
        Map<String, String> rewritten = new HashMap<>();
        kept.forEach((arn, id) -> {
            String shownAs = heldArn.apply(arn, id).orElse(id);
            if (!shownAs.equals(arn)) {
                rewritten.put(arn, shownAs);
            }
        });
        if (rewritten.isEmpty()) {
            return policy;
        }
        Optional<JsonNode> document = read(policy);
        if (document.isEmpty()) {
            return policy;
        }
        for (Named named : awsPrincipals(statements(document.get()))) {
            String shownAs = rewritten.get(named.arn());
            if (shownAs != null) {
                named.rewrite().accept(shownAs);
            }
        }
        return StoredPolicyForm.compact(MAPPER, document.get());
    }

    /**
     * Whether {@code stored} is the statement {@code written}, which names each principal by its ARN; {@code stored}
     * may name one by its unique id, as a policy does that was stored again as it was shown.
     */
    public static boolean isStatement(JsonNode written, JsonNode stored) {
        JsonNode named = stored.deepCopy();
        List<Named> before = awsPrincipals(List.of(written));
        List<Named> now = awsPrincipals(List.of(named));
        for (int index = 0; index < Math.min(before.size(), now.size()); index++) {
            if (isUniqueId(now.get(index).arn())) {
                now.get(index).rewrite().accept(before.get(index).arn());
            }
        }
        return named.equals(written);
    }

    /** Whether {@code principal} is the unique id of a role or user, or of a role session. */
    private static boolean isUniqueId(String principal) {
        int session = principal.indexOf(':');
        return TrustPolicyPrincipalIds.isIdentityId(session < 0 ? principal : principal.substring(0, session));
    }

    private static Optional<JsonNode> read(String policy) {
        if (policy == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(StoredPolicyForm.readerKeepingDecimalScale(MAPPER).readTree(policy));
        } catch (JacksonException ignored) {
            // A policy is checked as JSON before it is stored, so one that is not has nothing kept to show.
            return Optional.empty();
        }
    }

    private static List<JsonNode> statements(JsonNode document) {
        JsonNode statement = document.get("Statement");
        if (statement instanceof ArrayNode list) {
            List<JsonNode> statements = new ArrayList<>();
            list.forEach(statements::add);
            return statements;
        }
        return statement == null ? List.of() : List.of(statement);
    }

    /** A principal of the {@code AWS} type a {@code Principal} element names, and how to write another in its place. */
    private record Named(String arn, Consumer<String> rewrite) {
    }

    /** Each principal of the {@code AWS} type the {@code Principal} elements of {@code statements} name, in order. */
    private static List<Named> awsPrincipals(List<JsonNode> statements) {
        List<Named> named = new ArrayList<>();
        for (JsonNode statement : statements) {
            if (!(statement.get("Principal") instanceof ObjectNode principal)) {
                continue;
            }
            JsonNode aws = principal.get("AWS");
            if (aws instanceof StringNode value) {
                named.add(new Named(value.stringValue(), arn -> principal.put("AWS", arn)));
            } else if (aws instanceof ArrayNode list) {
                for (int index = 0; index < list.size(); index++) {
                    if (list.get(index) instanceof StringNode value) {
                        int at = index;
                        named.add(new Named(value.stringValue(), arn -> list.set(at, StringNode.valueOf(arn))));
                    }
                }
            }
        }
        return named;
    }
}
