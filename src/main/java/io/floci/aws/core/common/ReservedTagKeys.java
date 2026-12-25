package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The refusal of a tag key that begins with {@code aws:} in any letter case, which AWS reserves for its own use: the
 * "Tagging AWS Resources" guide gives the prefix to AWS, and a caller who could set
 * {@code aws:cloudformation:stack-name} could satisfy or dodge a condition on {@code aws:ResourceTag}. A request that
 * adds such a key, at the creation of what it tags or to a thing that exists, or removes one, is refused whole and
 * applies nothing, as AWS refuses it.
 *
 * <p>What a request tags is read where {@link TagOnCreate} reads it, from the table generated for IAM
 * ({@code aws/iam-tag-on-create.json}), so every operation of every service in that table is read once, here. The
 * answer is the one AWS gave the checks of its public evaluation suite, per service, in the vendored
 * {@code aws/reserved-tag-refusals.json}: a service whose answer the checks do not record gets the generic one, in a
 * code of the protocol the request is in. DynamoDB, EC2 and S3 Vectors refuse the key in their own code, with their own
 * message, and STS's tags are session tags; the table names them, and this check leaves them alone.
 *
 * <p>Only a request over HTTP is read. A resource a stack makes is tagged with the stack's own {@code aws:} tags by the
 * service layer, which nothing here reads, so no header or name a caller can send lets a key past this check or lets
 * CloudFormation's own write fail.
 *
 * <p>A missing or malformed table is a build defect, so loading fails with {@link IllegalStateException}.
 */
public final class ReservedTagKeys {

    static final String RESOURCE_NAME = "aws/reserved-tag-refusals.json";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The prefix AWS reserves, to be matched in any letter case. */
    private static final String PREFIX = "aws:";

    /** The answer a request is refused with. */
    public record Refusal(String code, int status, String message) {

        /** The same refusal as an exception, for a service layer to throw. */
        public AwsException toException() {
            return new AwsException(code, message, status);
        }
    }

    /** What a request does with its tags, which some services answer differently. */
    private enum Kind {
        CREATE, TAG, UNTAG
    }

    /** A code, status and messages, each null where the table leaves it to the next answer. */
    private record Answer(String code, Integer status, String message, String otherCaseMessage) {
    }

    private record Entry(Answer base, Map<Kind, Answer> kinds, Map<String, Answer> operations) {
    }

    private record Generic(String jsonCode, String xmlCode, int status, String message) {
    }

    private record Table(Set<String> exempt, Generic generic, Map<String, Entry> entries) {
    }

    /** Loads the table on first use, not in the static initializer of the class. */
    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "reserved tag refusal table",
                in -> parse(MAPPER.readTree(in)));
    }

    private ReservedTagKeys() {
    }

    /** Whether a tag key is one AWS reserves: it begins with {@code aws:}, in any letter case. */
    public static boolean isReserved(String key) {
        return key != null && key.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
    }

    /** Whether the table of tags a request carries reads {@code operation}, and this check does not leave it alone. */
    static boolean reads(String operation) {
        return operation != null && operation.indexOf(':') > 0
                && !Holder.TABLE.exempt().contains(namespace(operation)) && TagOnCreateMembers.of(operation) != null;
    }

    /**
     * The refusal of an HTTP request for {@code operation}, as {@code <namespace>:<Operation>}, empty where it carries
     * no reserved key. {@code restXml} reads its body as XML ({@link TagOnCreate#of(String,
     * ContainerRequestContext, boolean)}), and {@code xml} answers an operation the table gives no code in the code of
     * an XML protocol rather than a JSON one. Throws what reading the request throws, which the caller refuses with.
     */
    static Optional<Refusal> of(String operation, ContainerRequestContext ctx, boolean restXml, boolean xml) {
        if (!reads(operation)) {
            return Optional.empty();
        }
        return TagOnCreate.of(operation, ctx, restXml).flatMap(tagging -> of(operation, tagging, xml));
    }

    /**
     * The refusal of a request for {@code operation} that a service takes in its form, as the Query request a state
     * machine's task makes to its integrated service, empty where it carries no reserved key.
     */
    public static Optional<Refusal> ofForm(String operation, Map<String, String> form) {
        if (!reads(operation)) {
            return Optional.empty();
        }
        return TagOnCreate.ofForm(operation, form).flatMap(tagging -> of(operation, tagging, true));
    }

    /**
     * The refusal of a request for {@code operation} that a service takes as JSON, as the one an API Gateway
     * integration or a state machine's task makes to its integrated service, empty where it carries no reserved key.
     */
    public static Optional<Refusal> ofBody(String operation, JsonNode body) {
        if (!reads(operation) || body == null) {
            return Optional.empty();
        }
        return TagOnCreate.ofBody(operation, body, header -> null).flatMap(tagging -> of(operation, tagging, false));
    }

    private static Optional<Refusal> of(String operation, TagOnCreate.Tagging tagging, boolean xml) {
        List<String> added = new ArrayList<>();
        tagging.checked().forEach(set -> added.addAll(set.tags().keySet()));
        tagging.scoped().forEach(scoped -> scoped.sets().forEach(set -> added.addAll(set.tags().keySet())));
        List<String> removed = new ArrayList<>();
        tagging.tagKeys().forEach(removed::addAll);
        return ofKeys(operation, added, removed, xml);
    }

    /**
     * The refusal of a request for {@code operation} that adds the tags {@code added}, in the order the request gives
     * them, and removes those {@code removed}, empty where none of them is reserved. For an operation the table of tags
     * a request carries does not read, whose handler has the keys.
     */
    public static Optional<Refusal> ofKeys(String operation, Collection<String> added, Collection<String> removed,
                                           boolean xml) {
        Table table = Holder.TABLE;
        if (table.exempt().contains(namespace(operation))) {
            return Optional.empty();
        }
        List<String> adding = new ArrayList<>(new LinkedHashSet<>(added));
        String key = adding.stream().filter(ReservedTagKeys::isReserved).findFirst()
                .or(() -> removed.stream().filter(ReservedTagKeys::isReserved).findFirst()).orElse(null);
        if (key == null) {
            return Optional.empty();
        }
        return Optional.of(answer(table, operation, key, Math.max(adding.indexOf(key) + 1, 1), xml));
    }

    /**
     * As {@link #ofKeys(String, Collection, Collection, boolean)}, for a handler that refuses with what it throws.
     *
     * @throws AwsException the refusal, where one of the keys is reserved
     */
    public static void requireNone(String operation, Collection<String> added, Collection<String> removed,
                                   boolean xml) {
        Optional<Refusal> refusal = ofKeys(operation, added, removed, xml);
        if (refusal.isPresent()) {
            throw refusal.get().toException();
        }
    }

    private static Refusal answer(Table table, String operation, String key, int index, boolean xml) {
        Entry entry = table.entries().get(namespace(operation));
        List<Answer> answers = new ArrayList<>();
        if (entry != null) {
            Optional.ofNullable(entry.operations().get(operation)).ifPresent(answers::add);
            Optional.ofNullable(entry.kinds().get(kindOf(operation))).ifPresent(answers::add);
            answers.add(entry.base());
        }
        Generic generic = table.generic();
        String code = answers.stream().map(Answer::code).filter(found -> found != null).findFirst()
                .orElse(xml ? generic.xmlCode() : generic.jsonCode());
        int status = answers.stream().map(Answer::status).filter(found -> found != null).findFirst()
                .orElse(generic.status());
        String message = answers.stream().map(Answer::message).filter(found -> found != null).findFirst()
                .orElse(generic.message());
        if (!key.startsWith(PREFIX)) {
            message = answers.stream().map(Answer::otherCaseMessage).filter(found -> found != null).findFirst()
                    .orElse(message);
        }
        return new Refusal(code, status, message.replace("{key}", key).replace("{index}", Integer.toString(index)));
    }

    /** What an operation does with its tags, by its name: {@code UntagResource}, {@code RemoveTags} or the like. */
    private static Kind kindOf(String operation) {
        String name = operation.substring(operation.indexOf(':') + 1);
        if (name.startsWith("Untag") || name.startsWith("RemoveTags") || name.startsWith("DeleteTags")) {
            return Kind.UNTAG;
        }
        return name.contains("Tag") ? Kind.TAG : Kind.CREATE;
    }

    private static String namespace(String operation) {
        int colon = operation.indexOf(':');
        return colon < 0 ? operation : operation.substring(0, colon);
    }

    private static Table parse(JsonNode document) {
        JsonNode generic = document.path("generic");
        JsonNode namespaces = document.path("namespaces");
        if (!namespaces.isObject() || namespaces.isEmpty() || !generic.isObject()) {
            throw new IllegalStateException("The reserved tag refusal table holds no namespaces or no generic answer");
        }
        Set<String> exempt = new LinkedHashSet<>();
        document.path("serviceChecked").path("namespaces").valueStream().map(JsonNodes::asText).forEach(exempt::add);
        document.path("notResourceTags").path("namespaces").valueStream().map(JsonNodes::asText).forEach(exempt::add);
        Map<String, Entry> entries = new LinkedHashMap<>();
        namespaces.properties().forEach(namespace -> entries.put(namespace.getKey(), entry(namespace.getValue())));
        return new Table(Set.copyOf(exempt),
                new Generic(JsonNodes.asText(generic.path("code").path("json"), ""),
                        JsonNodes.asText(generic.path("code").path("xml"), ""),
                        JsonNodes.asInt(generic.path("status"), 400), JsonNodes.asText(generic.path("message"), "")),
                Map.copyOf(entries));
    }

    private static Entry entry(JsonNode node) {
        Answer base = answer(node);
        if (base.code() == null) {
            throw new IllegalStateException("A namespace of the reserved tag refusal table gives no code: " + node);
        }
        Map<Kind, Answer> kinds = new EnumMap<>(Kind.class);
        for (Kind kind : Kind.values()) {
            JsonNode override = node.path(kind.name().toLowerCase(Locale.ROOT));
            if (override.isObject()) {
                kinds.put(kind, answer(override));
            }
        }
        Map<String, Answer> operations = new LinkedHashMap<>();
        node.path("operations").properties().forEach(operation ->
                operations.put(operation.getKey(), answer(operation.getValue())));
        return new Entry(base, Map.copyOf(kinds), Map.copyOf(operations));
    }

    private static Answer answer(JsonNode node) {
        return new Answer(JsonNodes.asText(node.path("code"), null),
                node.path("status").isMissingNode() ? null : JsonNodes.asInt(node.path("status"), 400),
                JsonNodes.asText(node.path("message"), null), JsonNodes.asText(node.path("otherCaseMessage"), null));
    }
}
