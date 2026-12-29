package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The encryption context a request gives for the requests its service makes to AWS KMS, beside the pairs the service
 * sends itself. {@code floci.services.kms.forwarded-encryption-contexts} names where it stands in an operation's
 * request, as {@code <service>:<Operation>=<member>[.<member>...]} entries. Empty by default, and then no request gives
 * one.
 *
 * <p>AWS KMS decrypts only with the context it encrypted with, so what a request that encrypts gives is kept for the
 * resource it does so for, and goes with each later request for that resource, or for one below it that nothing was
 * encrypted for. Encrypting again replaces it, with none where the new request gives none, and
 * {@code <service>:Delete<Name>} drops what {@code <service>:Create<Name>} gave. While a request is served, only that
 * request sees what it encrypted with; a request that fails changes nothing ({@link #answered}).
 */
@ApplicationScoped
public class ForwardedEncryptionContexts {

    private static final Pattern OPERATION = Pattern.compile("[a-z0-9-]+:[A-Za-z0-9]+");
    private static final Pattern MEMBERS = Pattern.compile("\\w+(\\.\\w+)*");
    private static final String CREATES = ":Create";
    private static final String DELETES = ":Delete";

    /**
     * The pairs the request being served gives, the namespace of the service it is for, null where it gives none, and
     * the context of each resource it encrypted something for, by ARN.
     */
    public record Given(String namespace, Map<String, String> pairs, Map<String, Map<String, String>> pending) {

        public Given(String namespace, Map<String, String> pairs) {
            this(namespace, pairs, new ConcurrentHashMap<>());
        }

        /** A request the setting names no member of. */
        public static Given nothing() {
            return new Given(null, Map.of());
        }
    }

    private final Map<String, List<String>> members;
    private final Supplier<Given> served;
    /** The context each resource was encrypted with, by its ARN in its account; null without a setting. */
    private final AccountAwareStorageBackend<Map<String, String>> kept;

    @Inject
    public ForwardedEncryptionContexts(EmulatorConfig config, RequestContext request, StorageFactory storage) {
        this(config.services().kms().forwardedEncryptionContexts().orElse(List.of()),
                () -> inRequest() ? request.getGivenEncryptionContext() : null,
                () -> storage.create("kms", "kms-forwarded-encryption-contexts.json", new TypeReference<>() {}));
    }

    ForwardedEncryptionContexts(List<String> entries, Supplier<Given> served,
                                Supplier<AccountAwareStorageBackend<Map<String, String>>> store) {
        Map<String, List<String>> parsed = new HashMap<>();
        for (String raw : entries) {
            String entry = raw.strip();
            if (entry.isEmpty()) {
                continue;
            }
            int separator = entry.indexOf('=');
            String operation = separator < 0 ? "" : entry.substring(0, separator);
            String path = separator < 0 ? "" : entry.substring(separator + 1);
            if (!OPERATION.matcher(operation).matches() || !MEMBERS.matcher(path).matches()
                    || parsed.putIfAbsent(operation, List.of(path.split("\\."))) != null) {
                throw new IllegalArgumentException("floci.services.kms.forwarded-encryption-contexts requires one "
                        + "<service>:<Operation>=<member>[.<member>...] entry per operation: " + entry);
            }
        }
        this.members = Map.copyOf(parsed);
        this.served = served;
        this.kept = members.isEmpty() ? null : store.get();
    }

    /** No setting: no request gives a context. */
    static ForwardedEncryptionContexts none() {
        return new ForwardedEncryptionContexts(List.of(), () -> null, () -> null);
    }

    private static boolean inRequest() {
        ArcContainer container = Arc.container();
        return container != null && container.isRunning() && container.requestContext().isActive();
    }

    /** Whether no operation is configured, so that nothing has to be read. */
    public boolean isEmpty() {
        return members.isEmpty();
    }

    /** Whether the setting names where a request for {@code operation} gives a context. */
    public boolean reads(String operation) {
        return members.containsKey(operation);
    }

    /** Whether {@code operation} deletes what one the setting names creates. */
    public boolean deletes(String operation) {
        return operation != null && operation.contains(DELETES) && reads(operation.replace(DELETES, CREATES));
    }

    /**
     * What {@code request}, one for {@code operation}, gives: the pairs of the map of strings the setting names in it.
     * A blank value is no pair.
     */
    public Given read(String operation, JsonNode request) {
        Map<String, String> pairs = new HashMap<>();
        JsonNode context = request;
        for (String member : members.getOrDefault(operation, List.of())) {
            context = context == null ? null : context.path(member);
        }
        if (context != null && reads(operation)) {
            for (Map.Entry<String, JsonNode> pair : context.properties()) {
                String value = pair.getValue().isString() ? JsonNodes.asText(pair.getValue(), "") : "";
                if (!value.isBlank()) {
                    pairs.put(pair.getKey(), value);
                }
            }
        }
        return new Given(operation.substring(0, operation.indexOf(':')), Map.copyOf(pairs));
    }

    /** The pairs that go with {@code uses} for the resource {@code holderArn}, beside those its service sends. */
    Map<String, String> of(List<Forwarded> uses, String holderArn) {
        if (isEmpty() || !AwsArnUtils.isArn(holderArn)) {
            return Map.of();
        }
        if (!encrypt(uses)) {
            return keptFor(holderArn).orElse(Map.of());
        }
        Given given = served.get();
        return given == null || !AwsArnUtils.parse(holderArn).service().equals(given.namespace()) ? Map.of()
                : given.pairs();
    }

    /**
     * Keeps {@code pairs}, which went with {@code uses} for {@code holderArn}, if they encrypted something for it: once
     * the request being served is {@link #answered}, or at once for work no request waits for.
     */
    void keep(List<Forwarded> uses, String holderArn, Map<String, String> pairs) {
        if (!isEmpty() && AwsArnUtils.isArn(holderArn) && encrypt(uses)
                && !(pairs.isEmpty() && keptFor(holderArn).isEmpty())) {
            Given given = served.get();
            if (given == null) {
                put(holderArn, pairs);
            } else {
                given.pending().put(holderArn, pairs);
            }
        }
    }

    /** Keeps what the request that gave {@code given} encrypted with, now that it has succeeded. */
    public void answered(Given given) {
        given.pending().forEach(this::put);
    }

    private void put(String arn, Map<String, String> pairs) {
        kept.putForAccount(AwsArnUtils.parse(arn).accountId(), arn, pairs);
    }

    /** Drops what was kept for {@code arn}, a deleted resource, and for those below it. */
    public void forget(String arn) {
        if (!isEmpty() && AwsArnUtils.isArn(arn)) {
            String account = AwsArnUtils.parse(arn).accountId();
            kept.keysForAccount(account).stream().filter(key -> key.equals(arn) || key.startsWith(arn + "/"))
                    .forEach(key -> kept.deleteForAccount(account, key));
        }
    }

    /**
     * What the resource {@code arn} was encrypted with, or else the nearest one above it, by the request being served
     * or by an earlier one.
     */
    public Optional<Map<String, String>> keptFor(String arn) {
        String account = AwsArnUtils.parse(arn).accountId();
        Given given = served.get();
        Map<String, Map<String, String>> pending = given == null ? Map.of() : given.pending();
        for (String at = arn; AwsArnUtils.isArn(at); at = at.substring(0, at.lastIndexOf('/'))) {
            String resource = at;
            Optional<Map<String, String>> pairs = Optional.ofNullable(pending.get(at))
                    .or(() -> kept.getForAccount(account, resource));
            if (pairs.isPresent() || at.lastIndexOf('/') < 0) {
                return pairs;
            }
        }
        return Optional.empty();
    }

    private static boolean encrypt(List<Forwarded> uses) {
        return uses.stream().map(Forwarded::action)
                .anyMatch(action -> action.startsWith("kms:GenerateDataKey") || action.equals("kms:Encrypt"));
    }
}
