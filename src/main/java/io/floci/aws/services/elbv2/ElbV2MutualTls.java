package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.ElbV2ClientCertificates.Request;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.vertx.core.MultiMap;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.security.auth.x500.X500Principal;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Whether a listener admits a connection by its client's certificate, and the headers that tell a target about it
 * ("Mutual authentication with TLS in Application Load Balancer", "HTTP headers and mutual TLS"). What cannot be decided
 * is refused.
 */
final class ElbV2MutualTls {

    private static final Logger LOG = Logger.getLogger(ElbV2MutualTls.class);
    private static final String CHAIN = "X-Amzn-Mtls-Clientcert";
    private static final String SERIAL_NUMBER = CHAIN + "-Serial-Number";
    private static final String ISSUER = CHAIN + "-Issuer";
    private static final String SUBJECT = CHAIN + "-Subject";
    private static final String VALIDITY = CHAIN + "-Validity";
    private static final String LEAF = CHAIN + "-Leaf";
    private static final List<String> HEADERS = List.of(CHAIN, SERIAL_NUMBER, ISSUER, SUBJECT, VALIDITY, LEAF);

    private final ElbV2TrustStores trustStores;

    /** {@code trustStores} is null for the unit tests that wire the data plane without any: none is found then. */
    ElbV2MutualTls(ElbV2TrustStores trustStores) {
        this.trustStores = trustStores;
    }

    /** What the server of listeners with these settings asks its clients for. */
    Request wanted(List<MutualAuthentication> listeners) {
        List<MutualAuthentication> asking = listeners.stream().filter(ElbV2MutualTls::asks).toList();
        if (asking.isEmpty()) {
            return Request.NONE;
        }
        List<X509Certificate> advertised = new ArrayList<>();
        // One that names no authority would lose clients to the names of another's.
        if (trustStores != null && asking.stream().allMatch(MutualAuthentication::advertisesCaNames)) {
            asking.forEach(listener -> trustStores.trust(listener.trustStoreArn())
                    .ifPresent(trust -> advertised.addAll(trust.authorities())));
        }
        return new Request(true, List.copyOf(advertised));
    }

    /** Whether the listener with these settings admits the client of the TLS session {@code tls}. */
    boolean admits(String listenerArn, MutualAuthentication settings, SSLSession tls) {
        if (!asks(settings) || settings.passesThrough()) {
            return true;
        }
        Optional<String> refusal;
        try {
            refusal = trustStores == null || tls == null ? Optional.of("ClientCertUntrusted")
                    : trustStores.trust(settings.trustStoreArn())
                            .map(trust -> trust.refusal(presented(tls), settings, Instant.now()))
                            .orElse(Optional.of("ClientCertUntrusted"));
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "ELBv2 listener {0} cannot check a client certificate and refuses the client: {1}",
                    listenerArn, failure.getMessage());
            return false;
        }
        refusal.ifPresent(reason -> LOG.debugv("ELBv2 listener {0} refuses a client: {1}", listenerArn, reason));
        return refusal.isEmpty();
    }

    /** Sets the headers about the client's certificate, in place of any the client sent itself. */
    static void describe(MultiMap headers, MutualAuthentication settings, SSLSession tls) {
        HEADERS.forEach(headers::remove);
        List<X509Certificate> chain = presented(tls);
        if (chain.isEmpty()) {
            return;
        }
        if (settings.passesThrough()) {
            StringBuilder certificates = new StringBuilder();
            chain.forEach(certificate -> certificates.append(pem(certificate)));
            headers.set(CHAIN, certificates.toString());
            return;
        }
        X509Certificate client = chain.getFirst();
        String serial = client.getSerialNumber().toString(16).toUpperCase(Locale.ROOT);
        headers.set(SERIAL_NUMBER, serial.length() % 2 == 0 ? serial : "0" + serial);
        headers.set(ISSUER, name(client.getIssuerX500Principal()));
        headers.set(SUBJECT, name(client.getSubjectX500Principal()));
        headers.set(VALIDITY, "NotBefore=" + client.getNotBefore().toInstant().truncatedTo(ChronoUnit.SECONDS)
                + ";NotAfter=" + client.getNotAfter().toInstant().truncatedTo(ChronoUnit.SECONDS));
        headers.set(LEAF, pem(client));
    }

    static boolean asks(MutualAuthentication settings) {
        return settings != null && settings.asksForCertificate();
    }

    /** The certificates the client sent, its own first; none where it sent none. */
    private static List<X509Certificate> presented(SSLSession tls) {
        List<X509Certificate> chain = new ArrayList<>();
        try {
            for (Certificate certificate : tls == null ? new Certificate[0] : tls.getPeerCertificates()) {
                chain.add((X509Certificate) certificate);
            }
        } catch (SSLPeerUnverifiedException none) {
            return List.of();
        }
        return chain;
    }

    /** The name as RFC 2253 writes it, all but printable ASCII as the hex pairs that it allows for. */
    private static String name(X500Principal principal) {
        StringBuilder name = new StringBuilder();
        for (byte octet : principal.getName(X500Principal.RFC2253).getBytes(StandardCharsets.UTF_8)) {
            if (octet >= ' ' && octet < 0x7f) {
                name.append((char) octet);
            } else {
                name.append('\\').append(HexFormat.of().withUpperCase().toHexDigits(octet));
            }
        }
        return name.toString();
    }

    /** The certificate in PEM, URL-encoded "with +=/ as safe characters". */
    private static String pem(X509Certificate certificate) {
        try {
            String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate.getEncoded());
            return ("-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n")
                    .replace(" ", "%20").replace("\n", "%0A");
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException("Cannot encode a client certificate", e);
        }
    }
}
