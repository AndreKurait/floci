package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A certificate revocation list of a trust store, {@code content} being the PEM text it was read from. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record TrustStoreRevocation(long revocationId, String revocationType, long numberOfRevokedEntries,
                                   String content) {
}
