package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A key-signing key of a hosted zone.
 *
 * @param publicKey        the point on the P-256 curve that a DNSKEY record gives, in Base64
 * @param status           what the key was last set to, {@code ACTIVE} or {@code INACTIVE}
 * @param createdDate      an ISO 8601 timestamp
 * @param lastModifiedDate an ISO 8601 timestamp
 */
@RegisterForReflection
public record KeySigningKey(String name, String kmsArn, String publicKey, String status, String createdDate,
                            String lastModifiedDate) {

    public static final String ACTIVE = "ACTIVE";
    public static final String INACTIVE = "INACTIVE";

    public boolean active() {
        return ACTIVE.equals(status);
    }

    public KeySigningKey withStatus(String changed, String at) {
        return new KeySigningKey(name, kmsArn, publicKey, changed, createdDate, at);
    }
}
