package io.floci.aws.services.acm.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The root an Amazon N2 certificate chains to, and the days such a certificate is valid for.
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/API_RequestCertificate.html">AWS ACM RequestCertificate</a>
 */
@RegisterForReflection
public enum RootHierarchyType {
    N2_AMAZON_MANAGED(395),
    /** Cross-signed by Starfield G2. */
    N2_SFG2_AMAZON_MANAGED(98);

    private final int validityDays;

    RootHierarchyType(int validityDays) {
        this.validityDays = validityDays;
    }

    public int validityDays() {
        return validityDays;
    }
}
