package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** Whether DNSSEC signing is enabled for a hosted zone, and its key-signing keys, the oldest first. */
@RegisterForReflection
public record HostedZoneSigning(boolean enabled, List<KeySigningKey> keys) {

    public HostedZoneSigning {
        keys = keys == null ? List.of() : List.copyOf(keys);
    }
}
