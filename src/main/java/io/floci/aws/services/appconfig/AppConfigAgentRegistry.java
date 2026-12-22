package io.floci.aws.services.appconfig;

import jakarta.enterprise.context.ApplicationScoped;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The functions the AWS AppConfig agent serves, by an unguessable token. A function with the agent layer reaches the
 * agent on {@code localhost:2772}; the relay in its network namespace puts the function's token on the path it
 * forwards, so Floci answers for the account and region that function runs in, with no credentials on the request.
 */
@ApplicationScoped
public class AppConfigAgentRegistry {

    /** Whose agent a token is: the account and region the function runs in. */
    public record Scope(String accountId, String region) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Scope> scopes = new ConcurrentHashMap<>();

    /** A new token for the agent of a function in {@code accountId} and {@code region}. */
    public String register(String accountId, String region) {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        scopes.put(token, new Scope(accountId, region));
        return token;
    }

    /** Stops serving {@code token}, as when its function's container is gone. */
    public void unregister(String token) {
        if (token != null) {
            scopes.remove(token);
        }
    }

    public Optional<Scope> find(String token) {
        return Optional.ofNullable(token == null ? null : scopes.get(token));
    }
}
