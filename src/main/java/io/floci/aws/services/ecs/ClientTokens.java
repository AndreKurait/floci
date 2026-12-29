package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ecs.model.ClientToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * What requests with a {@code clientToken} made, for a repeat of one to get that again instead of making more. The
 * caller holds a lock from looking a token up to putting what its request made. In memory only: tasks don't outlive a
 * restart either.
 */
final class ClientTokens {

    private final Map<Key, Made> made = new ConcurrentHashMap<>();

    /** @param scope the ARN of the cluster or service the token counts in */
    private record Key(String operation, String scope, String token) {
    }

    record Made(ClientToken token, List<String> arns, Instant at) {
        boolean isRepeatedBy(ClientToken other) {
            return token.equals(other);
        }
    }

    /** What the token made, or null when it is new or null. */
    Made find(String operation, String scope, ClientToken token) {
        return token == null ? null : made.get(new Key(operation, scope, token.value()));
    }

    void put(String operation, String scope, ClientToken token, List<String> arns, Instant at) {
        if (token != null) {
            made.put(new Key(operation, scope, token.value()), new Made(token, arns, at));
        }
    }

    void removeIf(String operation, Predicate<Made> expired) {
        made.entrySet().removeIf(entry -> entry.getKey().operation().equals(operation)
                && expired.test(entry.getValue()));
    }

    void forgetScope(String scope) {
        made.keySet().removeIf(key -> key.scope().equals(scope));
    }

    void forgetAccount(String accountId) {
        made.keySet().removeIf(key -> accountId.equals(AwsArnUtils.accountOrDefault(key.scope(), null)));
    }

    void clear() {
        made.clear();
    }
}
