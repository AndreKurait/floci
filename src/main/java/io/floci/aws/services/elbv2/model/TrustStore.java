package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The certificate authorities a listener's client certificates are checked against, and what they revoked.
 * {@code lastRevocationId} only grows, as a removed list's id is not given again. {@code version} differs after every
 * change.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record TrustStore(String trustStoreArn, String name, String caCertificatesBundle, int numberOfCaCertificates,
                         List<TrustStoreRevocation> revocations, long lastRevocationId, String version) {

    /** The status of every trust store, as none takes time to create. */
    public static final String ACTIVE = "ACTIVE";

    public TrustStore {
        revocations = revocations == null ? List.of() : List.copyOf(revocations);
    }

    public long totalRevokedEntries() {
        return revocations.stream().mapToLong(TrustStoreRevocation::numberOfRevokedEntries).sum();
    }

    public TrustStore withBundle(String bundle, int certificates, String newVersion) {
        return new TrustStore(trustStoreArn, name, bundle, certificates, revocations, lastRevocationId, newVersion);
    }

    public TrustStore withRevocations(List<TrustStoreRevocation> added, String newVersion) {
        List<TrustStoreRevocation> all = new ArrayList<>(revocations);
        all.addAll(added);
        return new TrustStore(trustStoreArn, name, caCertificatesBundle, numberOfCaCertificates, all,
                added.isEmpty() ? lastRevocationId : added.getLast().revocationId(), newVersion);
    }

    public TrustStore withoutRevocations(List<Long> removed, String newVersion) {
        return new TrustStore(trustStoreArn, name, caCertificatesBundle, numberOfCaCertificates,
                revocations.stream().filter(revocation -> !removed.contains(revocation.revocationId())).toList(),
                lastRevocationId, newVersion);
    }
}
