package io.floci.aws.services.acm.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** What an Amazon N2 certificate authenticates, its Extended Key Usage. */
@RegisterForReflection
public enum CertificateUsage {
    CLIENT_AND_SERVER_AUTH,
    CLIENT_AUTH_ONLY
}
