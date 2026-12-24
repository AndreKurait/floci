package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * The passwords of each update in flight, under the id its snapshot names: in memory, for the update alone, and
 * dropped with the snapshot at its commit or rollback. The snapshot is saved with the stack, so it never holds a
 * password itself, only a digest of each.
 */
final class HeldPasswords {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Map<String, Map<String, String>> HELD = new ConcurrentHashMap<>();

    private HeldPasswords() {
    }

    /** Holds {@code passwords}, and gives what the snapshot records of them. */
    static ObjectNode hold(Map<String, String> passwords) {
        String id = UUID.randomUUID().toString();
        HELD.put(id, Map.copyOf(passwords));
        ObjectNode recorded = MAPPER.createObjectNode().put("held", id);
        ObjectNode digests = recorded.putObject("digests");
        passwords.forEach((name, password) -> digests.put(name, Digests.sha256Hex(password)));
        return recorded;
    }

    /**
     * The passwords {@code recorded} names: the ones held for the update, or, when they are gone, the ones {@code now}
     * gives where the digest is the recorded one. A password that the update changed and that is no longer held cannot
     * be put back, so the rollback fails and says which of {@code resource} it is.
     */
    static Map<String, String> of(JsonNode recorded, UnaryOperator<String> now, String resource) {
        Map<String, String> held = HELD.getOrDefault(JsonNodes.asText(recorded.path("held")), Map.of());
        Map<String, String> passwords = new LinkedHashMap<>();
        recorded.path("digests").properties().forEach(digest -> {
            String name = digest.getKey();
            passwords.put(name, held.containsKey(name) ? held.get(name)
                    : unchanged(name, now.apply(name), JsonNodes.asText(digest.getValue()), resource));
        });
        return passwords;
    }

    private static String unchanged(String name, String password, String digest, String resource) {
        if (password == null || !Digests.sha256Hex(password).equals(digest)) {
            throw new AwsException("ValidationError", "The " + name + " of " + resource + " was changed by the "
                    + "update and is no longer held, so it cannot be put back", 400);
        }
        return password;
    }

    static void release(JsonNode recorded) {
        HELD.remove(JsonNodes.asText(recorded.path("held")));
    }
}
