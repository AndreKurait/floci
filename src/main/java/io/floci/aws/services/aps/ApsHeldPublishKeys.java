package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The key each tenant's alert manager definition in Cortex publishes with ({@link ApsPublishKeys}), by tenant. A
 * definition handed to Cortex gets a new key, and the one it replaces is retired once Cortex holds the new one; a key
 * Cortex never took is retired at once; and a definition no longer in Cortex, or a Cortex that is gone, has its keys
 * retired. Kept in this process alone: Cortex is handed every definition again, with new keys, when it is next used,
 * and until then a key from before a restart publishes nothing.
 */
final class ApsHeldPublishKeys {

    private static final String MASK = "<secret>";

    private final ApsPublishKeys keys;
    private final Map<String, ApsPublishKeys.Key> held = new HashMap<>();

    ApsHeldPublishKeys(ApsPublishKeys keys) {
        this.keys = keys;
    }

    /** A new key for the workspace, not yet held: {@link #hold} it once Cortex takes it, or {@link #retire} it. */
    ApsPublishKeys.Key mint(String workspaceArn, String accountId) {
        return keys.mint(workspaceArn, accountId);
    }

    /** Retires a key Cortex did not take. */
    void retire(ApsPublishKeys.Key key) {
        keys.retire(key);
    }

    /** Has {@code key} be the one the tenant's definition in Cortex publishes with, retiring the one it replaces. */
    synchronized void hold(String tenant, ApsPublishKeys.Key key) {
        ApsPublishKeys.Key replaced = held.put(tenant, key);
        if (replaced != null && !replaced.equals(key)) {
            keys.retire(replaced);
        }
    }

    /** Retires the key of a tenant whose definition Cortex no longer holds. */
    synchronized void release(String tenant) {
        ApsPublishKeys.Key released = held.remove(tenant);
        if (released != null) {
            keys.retire(released);
        }
    }

    /** Retires every held key, when the Cortex that held the definitions is gone or replaced. */
    synchronized void releaseAll() {
        List<ApsPublishKeys.Key> released = new ArrayList<>(held.values());
        held.clear();
        released.forEach(keys::retire);
    }

    /**
     * {@code body}, a reply Cortex gave for the tenant, with the secret of the key its definition publishes with
     * replaced, as Alertmanager itself renders a secret, should the reply hold it.
     */
    synchronized byte[] redact(String tenant, byte[] body) {
        ApsPublishKeys.Key key = held.get(tenant);
        if (body == null || key == null) {
            return body;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        String redacted = redact(key, text);
        return redacted.equals(text) ? body : redacted.getBytes(StandardCharsets.UTF_8);
    }

    /** {@code text}, given for the tenant, with the secret of the key its definition publishes with replaced. */
    synchronized String redact(String tenant, String text) {
        return redact(held.get(tenant), text);
    }

    /** {@code text}, such as Cortex's reason for refusing a definition, with {@code key}'s secret replaced. */
    static String redact(ApsPublishKeys.Key key, String text) {
        if (text == null || key == null || key.secretAccessKey().isEmpty()) {
            return text;
        }
        return text.replace(key.secretAccessKey(), MASK);
    }

    /**
     * {@code e} with {@code key}'s secret replaced in its message, or {@code e} itself when it holds none. A refusal of
     * the definition stays one of its {@code data}, whose field list repeats the message.
     */
    static RuntimeException redact(ApsPublishKeys.Key key, RuntimeException e) {
        String message = e.getMessage();
        String redacted = redact(key, message);
        if (redacted == null || redacted.equals(message)) {
            return e;
        }
        if (e instanceof AwsException aws && "ValidationException".equals(aws.getErrorCode())) {
            return ApsRequestShapes.invalidField("data", redacted);
        }
        return e instanceof AwsException aws
                ? new AwsException(aws.getErrorCode(), redacted, aws.getHttpStatus())
                : new IllegalStateException(redacted);
    }
}
