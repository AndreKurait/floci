package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The resource policies of streams and registered consumers, set with {@code PutResourcePolicy}. IAM evaluates the
 * stored document of a stream or consumer for signed requests through {@link KinesisResourcePolicyProvider}.
 */
final class KinesisResourcePolicies {
    private static final Pattern RESOURCE = Pattern.compile(
            KinesisResourceType.STREAM.prefix() + "([A-Za-z0-9_.-]{1,128})("
                    + KinesisResourceType.CONSUMER.prefix() + "[A-Za-z0-9_.-]{1,128}:[0-9]+)?");
    private static final ObjectMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final StorageBackend<String, KinesisStream> streams;
    private final StorageBackend<String, KinesisConsumer> consumers;
    private final RegionResolver regions;
    private final Function<String, Object> locks;
    private final Clock clock;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    KinesisResourcePolicies(StorageBackend<String, KinesisStream> streams,
                            StorageBackend<String, KinesisConsumer> consumers,
                            RegionResolver regions, Function<String, Object> locks, Clock clock) {
        this.streams = streams;
        this.consumers = consumers;
        this.regions = regions;
        this.locks = locks;
        this.clock = clock;
    }

    void principals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    String get(String resourceArn, String region) {
        Target target = target(resourceArn, region);
        synchronized (locks.apply(target.key())) {
            String policy = policy(target, resolve(target, true, true));
            return policy == null ? "{}" : policy;
        }
    }

    void put(String resourceArn, String policy, String region) {
        validatePolicy(policy);
        Target target = target(resourceArn, region);
        synchronized (locks.apply(target.key())) {
            KinesisStream stream = resolve(target, true, true).stream();
            Map<String, String> policies = new HashMap<>(stream.getResourcePolicies());
            policies.put(resourceArn, policy);
            commit(target, stream.withResourcePolicies(policies));
            policyPrincipals.keep(resourceArn, policy);
        }
    }

    void delete(String resourceArn, String region) {
        Target target = target(resourceArn, region);
        synchronized (locks.apply(target.key())) {
            Resolved resolved = resolve(target, true, true);
            KinesisStream stream = resolved.stream();
            if (policy(target, resolved) == null) {
                throw new AwsException("ResourceNotFoundException",
                        "No resource policy found for resource ARN " + resourceArn + ".", 400);
            }
            Map<String, String> policies = new HashMap<>(stream.getResourcePolicies());
            if (legacyPolicy(resolved) == null) {
                policies.remove(resourceArn);
            } else {
                // Keep deletion atomic in the parent store even for an older separate consumer record.
                // Empty is an internal absence marker, never an accepted public policy document.
                policies.put(resourceArn, "");
            }
            commit(target, stream.withResourcePolicies(policies));
            policyPrincipals.keep(resourceArn, null);
        }
    }

    /**
     * The policy of the stream or consumer in the account its ARN names, whichever account the request is made in:
     * what IAM reads of a resource a request of another account acts on. A resource that does not exist has none.
     */
    String policyInArnAccount(String resourceArn, String region) {
        Target target = target(resourceArn, region, true);
        synchronized (locks.apply(target.key())) {
            return policy(target, resolve(target, false, false));
        }
    }

    private String policy(Target target, Resolved resolved) {
        Map<String, String> policies = resolved.stream().getResourcePolicies();
        String policy = policies.containsKey(target.arn()) ? policies.get(target.arn()) : legacyPolicy(resolved);
        return policy == null || policy.isEmpty() ? null : policyPrincipals.shown(target.arn(), policy);
    }

    private static String legacyPolicy(Resolved resolved) {
        return resolved.consumer() == null ? resolved.stream().getResourcePolicy() : resolved.consumer().getResourcePolicy();
    }

    Map<String, String> tags(String resourceArn, String region) {
        return tags(target(resourceArn, region, false));
    }

    /**
     * The tags of the resource in the account its ARN names, whichever account the request is made in: what IAM reads
     * of a resource a request of another account acts on.
     */
    Map<String, String> tagsInArnAccount(String resourceArn, String region) {
        return tags(target(resourceArn, region, true));
    }

    private Map<String, String> tags(Target target) {
        synchronized (locks.apply(target.key())) {
            Resolved resolved = resolve(target, false, false);
            Map<String, String> tags = resolved.consumer() == null ? resolved.stream().getTags() : resolved.consumer().getTags();
            // A copy that keeps a tag stored without a value, which IAM's tag lookup reads as an empty one.
            return tags == null ? Map.of() : Collections.unmodifiableMap(new HashMap<>(tags));
        }
    }

    /**
     * The consumer a tag call names, called under {@link #consumerKey}'s monitor. A consumer record kept from an
     * older generation of its parent stream, one deleted and created again under the same name, names no consumer.
     * A write migrates a legacy record so it is stored once; a read leaves the store as it is.
     */
    KinesisConsumer consumerForTags(String resourceArn, String region, boolean write) {
        return resolve(target(resourceArn, region), write, false).consumer();
    }

    String consumerKey(String resourceArn, String region) {
        Target target = target(resourceArn, region);
        if (!target.consumer()) {
            throw invalid("ConsumerARN must name a consumer");
        }
        return target.key();
    }

    /** Called under the parent's lock before publishing or deleting a separate consumer record. */
    String clearConsumerPolicy(String consumerArn, String region) {
        Target target = target(consumerArn, region);
        Optional<KinesisStream> parent = parent(target, false);
        if (parent.isEmpty()) {
            return null;
        }
        KinesisStream stream = parent.get();
        boolean inlinePolicy = read(consumers, target.account(), target.region() + "::" + consumerArn,
                value -> consumerArn.equals(value.getConsumerArn()) && target.parentArn().equals(value.getStreamArn()), false)
                .map(KinesisConsumer::getResourcePolicy).filter(policy -> !policy.isEmpty()).isPresent();
        if (stream.getResourcePolicies().containsKey(consumerArn) || inlinePolicy) {
            // A successful parent write followed by a failed child write intentionally leaves no policy.
            // The two existing backends do not provide a cross-store transaction.
            stream = parent(target, true).orElseThrow(() -> missingStream(target));
            if (inlinePolicy) {
                Map<String, String> policies = new HashMap<>(stream.getResourcePolicies());
                policies.put(consumerArn, "");
                commit(target, stream.withResourcePolicies(policies));
            } else {
                clear(target, stream);
            }
            policyPrincipals.keep(consumerArn, null);
        }
        return generation(stream);
    }

    private void clear(Target target, KinesisStream stream) {
        Map<String, String> policies = new HashMap<>(stream.getResourcePolicies());
        policies.remove(target.arn());
        commit(target, stream.withResourcePolicies(policies));
    }

    private void commit(Target target, KinesisStream replacement) {
        if (streams instanceof AccountAwareStorageBackend<KinesisStream> scoped) {
            scoped.putAllAtomicallyForAccount(target.account(), Map.of(target.key(), replacement));
        } else {
            streams.putAllAtomically(Map.of(target.key(), replacement));
        }
    }

    /**
     * {@code policyCall}: for a resource policy operation, which needs an active resource and has a text of its own for
     * a missing consumer.
     */
    private Resolved resolve(Target target, boolean migrate, boolean policyCall) {
        KinesisStream stream = parent(target, migrate).orElseThrow(() -> missingStream(target));
        String status = stream.getStreamStatus(clock.instant());
        if (policyCall && !"ACTIVE".equals(status) && !"UPDATING".equals(status)) {
            throw new AwsException("ResourceInUseException", "Stream " + stream.getStreamName() + " under account "
                    + target.account() + " not ACTIVE or UPDATING, instead in state " + status, 400);
        }
        if (!target.consumer()) {
            return new Resolved(stream, null);
        }
        KinesisConsumer consumer = read(consumers, target.account(), target.region() + "::" + target.arn(),
                value -> target.arn().equals(value.getConsumerArn())
                        && target.parentArn().equals(value.getStreamArn()), migrate)
                .orElseThrow(() -> missingConsumer(target, policyCall));
        String recordedGeneration = consumer.getPolicyStreamGeneration();
        boolean legacy = recordedGeneration == null && stream.getResourcePolicyGeneration() == null
                && consumer.getConsumerCreationTimestamp() != null && stream.getStreamCreationTimestamp() != null
                && !consumer.getConsumerCreationTimestamp().isBefore(stream.getStreamCreationTimestamp());
        if (!legacy && !Objects.equals(generation(stream), recordedGeneration)) {
            throw missingConsumer(target, policyCall);
        }
        if (policyCall && !"ACTIVE".equals(consumer.getConsumerStatus())) {
            throw new AwsException("ResourceInUseException", "Consumer is not ACTIVE", 400);
        }
        return new Resolved(stream, consumer);
    }

    private Optional<KinesisStream> parent(Target target, boolean migrate) {
        return read(streams, target.account(), target.key(), value -> target.parentArn().equals(value.getStreamArn())
                && (value.getAccountId() == null || target.account().equals(value.getAccountId())), migrate);
    }

    private static <T> Optional<T> read(StorageBackend<String, T> store, String account, String key,
                                       Predicate<T> owner, boolean migrate) {
        if (store instanceof AccountAwareStorageBackend<T> scoped) {
            if (migrate) {
                return scoped.getForAccountMigratingLegacy(account, key, owner).filter(owner);
            }
            return scoped.getForAccountIncludingLegacyReadOnly(account, key, owner).filter(owner);
        }
        return store.get(key).filter(owner);
    }

    private static String generation(KinesisStream stream) {
        return stream.getResourcePolicyGeneration() == null
                ? "legacy:" + stream.getStreamCreationTimestamp() : stream.getResourcePolicyGeneration();
    }

    private Target target(String resourceArn, String region) {
        return target(resourceArn, region, false);
    }

    /** {@code arnAccount}: the resource is read in the account the ARN names, not the account the request is in. */
    private Target target(String resourceArn, String region, boolean arnAccount) {
        if (resourceArn == null || resourceArn.isEmpty() || resourceArn.length() > 2048) {
            throw invalid("ResourceARN must name a stream or consumer");
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException expected) {
            throw invalid("ResourceARN must be a valid ARN");
        }
        Matcher match = RESOURCE.matcher(arn.resource());
        if (!"kinesis".equals(arn.service()) || !arn.accountId().matches("[0-9]{12}") || !match.matches()) {
            if (arn.resource().startsWith(KinesisResourceType.STREAM.prefix())
                    && arn.resource().indexOf('/', KinesisResourceType.STREAM.prefix().length()) >= 0) {
                KinesisConsumerArn.parse(resourceArn);
            }
            throw invalid("ResourceARN must name a stream or consumer");
        }
        String account = arnAccount ? arn.accountId() : regions.getAccountId();
        String parent = regions.buildArn("kinesis", region, account, KinesisResourceType.STREAM.prefix() + match.group(1));
        Target target = new Target(resourceArn, parent, region, account, region + "::" + match.group(1),
                match.group(2) != null);
        if (!account.equals(arn.accountId()) || !region.equals(arn.region())
                || !regions.partitionForRegion(region).equals(arn.partition())) {
            throw missingStream(target);
        }
        return target;
    }

    static String requiredString(JsonNode body, String name) {
        JsonNode value = body.path(name);
        if (!value.isString() || value.stringValue().isEmpty()) {
            throw invalid(name + " must be a nonempty string");
        }
        return value.stringValue();
    }

    static Map<String, String> consumerTags(JsonNode body) {
        JsonNode tags = body.path("Tags");
        if (tags.isMissingNode()) {
            return Map.of();
        }
        if (!tags.isObject() || tags.size() > 50) {
            throw invalid("Tags must be a map containing at most 50 tags");
        }
        Map<String, String> result = new HashMap<>();
        tags.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (key.isEmpty() || key.codePointCount(0, key.length()) > 128 || !value.isString()
                    || value.stringValue().codePointCount(0, value.stringValue().length()) > 256) {
                throw invalid("Invalid consumer tag");
            }
            result.put(key, value.stringValue());
        });
        return result;
    }

    private static void validatePolicy(String policy) {
        if (policy == null || policy.isEmpty()) {
            throw invalid("Policy must be a nonempty string");
        }
        if (policy.getBytes(StandardCharsets.UTF_8).length > 20 * 1024) {
            throw invalid("Policy must not exceed 20 KB");
        }
        JsonNode document;
        try {
            document = JSON.readTree(policy);
        } catch (JacksonException expected) {
            throw invalid("Policy validation error: This policy contains invalid Json");
        }
        if (document == null || !document.isObject()) {
            throw invalid("Policy must be a JSON object");
        }
        JsonNode statements = document.path("Statement");
        if (statements.isObject()) {
            validateStatement(statements);
        } else if (statements.isArray() && !statements.isEmpty()) {
            statements.forEach(KinesisResourcePolicies::validateStatement);
        } else {
            throw invalid("Policy must contain a Statement");
        }
    }

    private static void validateStatement(JsonNode statement) {
        if (!statement.isObject() || !("Allow".equals(JsonNodes.asText(statement.path("Effect")))
                || "Deny".equals(JsonNodes.asText(statement.path("Effect"))))) {
            throw invalid("Policy statement Effect must be Allow or Deny");
        }
        JsonNode principal = exclusive(statement, "Principal", "NotPrincipal");
        if (principal.isObject()) {
            if (principal.size() != 1 || !principal.has("AWS")) {
                throw invalid("Policy principals must use the AWS principal type");
            }
            principal = principal.path("AWS");
        }
        if (!strings(principal)) {
            throw invalid("Policy statement must name a principal");
        }
        if (principal.isString() ? principal.stringValue().contains("*")
                : principal.valueStream().anyMatch(value -> value.stringValue().contains("*"))) {
            throw invalid("Policy principals must not contain wildcards");
        }
        JsonNode actions = exclusive(statement, "Action", "NotAction");
        if (!strings(actions)) {
            throw invalid("Policy statement must name an action");
        }
        if (actions.isString() ? actions.stringValue().contains("*")
                : actions.valueStream().anyMatch(value -> value.stringValue().contains("*"))) {
            throw invalid("Policy actions must not contain wildcards");
        }
        if ((statement.has("Resource") || statement.has("NotResource"))
                && !strings(exclusive(statement, "Resource", "NotResource"))) {
            throw invalid("Invalid policy statement resource");
        }
    }

    private static JsonNode exclusive(JsonNode node, String positive, String negative) {
        if (node.has(positive) && node.has(negative)) {
            throw invalid("Policy statement cannot contain both " + positive + " and " + negative);
        }
        return node.has(negative) ? node.path(negative) : node.path(positive);
    }

    private static boolean strings(JsonNode node) {
        if (node.isString()) {
            return !node.stringValue().isEmpty();
        }
        return node.isArray() && !node.isEmpty()
                && node.valueStream().allMatch(value -> value.isString() && !value.stringValue().isEmpty());
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgumentException", message, 400);
    }

    /** Names the stream with the account of the ARN the request gives, which may be another than the caller's. */
    private static AwsException missingStream(Target target) {
        return KinesisNotFound.stream(AwsArnUtils.parse(target.parentArn()).resourceId(),
                AwsArnUtils.parse(target.arn()).accountId());
    }

    private static AwsException missingConsumer(Target target, boolean policyCall) {
        KinesisConsumerArn arn = KinesisConsumerArn.parse(target.arn());
        return policyCall ? KinesisNotFound.consumerOfAPolicy(arn)
                : KinesisNotFound.consumerNamed(arn.streamArn(), arn.consumerName());
    }

    private record Target(String arn, String parentArn, String region, String account, String key, boolean consumer) {}
    private record Resolved(KinesisStream stream, KinesisConsumer consumer) {}
}
