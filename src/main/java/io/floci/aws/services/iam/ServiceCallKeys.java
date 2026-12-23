package io.floci.aws.services.iam;

import java.security.SecureRandom;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The service-call keys ({@link ServiceCallKey}) Floci minted, by access key id, held in this process alone. */
final class ServiceCallKeys {

    private static final String ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    private final Map<String, ServiceCallKey> keys = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** Mints a key for {@code service}'s calls for {@code sourceArn}, held until {@link #retire}. */
    ServiceCallKey mint(String service, String signingService, Set<String> actions, String sourceArn,
                        String sourceAccount) {
        ServiceCallKey key = new ServiceCallKey("AKIA" + random(ID_CHARS, 16), random(SECRET_CHARS, 40), service,
                signingService, actions, sourceArn, sourceAccount);
        keys.put(key.accessKeyId(), key);
        return key;
    }

    /** The key {@code accessKeyId} names while it is held, or empty for any other key. */
    Optional<ServiceCallKey> find(String accessKeyId) {
        return accessKeyId == null ? Optional.empty() : Optional.ofNullable(keys.get(accessKeyId));
    }

    /**
     * The secret of the key {@code accessKeyId} names, for a request signed for {@code signingService}: only the
     * service the key's calls are signed for, and only with no session token.
     */
    Optional<String> secretFor(String accessKeyId, String sessionToken, String signingService) {
        return find(accessKeyId).filter(key -> sessionToken == null && key.signingService().equals(signingService))
                .map(ServiceCallKey::secretAccessKey);
    }

    void retire(String accessKeyId) {
        if (accessKeyId != null) {
            keys.remove(accessKeyId);
        }
    }

    private String random(String chars, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(chars.charAt(random.nextInt(chars.length())));
        }
        return value.toString();
    }
}
