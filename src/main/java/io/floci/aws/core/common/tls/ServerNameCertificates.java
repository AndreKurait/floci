package io.floci.aws.core.common.tls;

import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;

import java.util.Optional;

/**
 * A service that answers names of its customers over HTTPS with certificates that they gave it, as API Gateway answers a
 * custom domain. Floci's HTTPS listener presents them, chosen by the server name in the TLS handshake.
 */
public interface ServerNameCertificates {

    /**
     * The certificate that {@code host}, in lower case, is answered with, or empty for a name without one. Asked in the
     * handshake, on an event loop: an answer that waits stops every connection of that loop.
     */
    Optional<CertificateMaterial> certificateOf(String host);
}
