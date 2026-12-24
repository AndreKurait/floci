package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.ElbV2ClientTrust.UnusableFileException;
import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.elbv2.model.TrustStoreRevocation;
import io.floci.aws.testing.ClientCertificates.Identity;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.ClientCertificates.authority;
import static io.floci.aws.testing.ClientCertificates.bundle;
import static io.floci.aws.testing.ClientCertificates.client;
import static io.floci.aws.testing.ClientCertificates.intermediate;
import static io.floci.aws.testing.ClientCertificates.revocationList;
import static io.floci.aws.testing.ClientCertificates.root;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which client certificates a trust store admits, and which files it is made of. */
class ElbV2ClientTrustTest {

    private static final MutualAuthentication VERIFY = settings(false);
    private static final String ADMITTED = "";

    private static Identity root;
    private static Identity issuing;
    private static Identity client;

    @BeforeAll
    static void issue() throws Exception {
        root = root("Root");
        issuing = intermediate("Issuing", root);
        client = client("CN=client-1,OU=Payments,O=Example", issuing).names(
                new GeneralName(GeneralName.dNSName, "client.example.com"),
                new GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://example.com/client")).sign();
    }

    private static MutualAuthentication settings(boolean ignoreExpiry, ClientCertificateIdentityFilter... filters) {
        return new MutualAuthentication(MutualAuthentication.VERIFY, "arn", ignoreExpiry, "off", List.of(filters));
    }

    private static ClientCertificateIdentityFilter filter(String field, String match, String value) {
        return new ClientCertificateIdentityFilter(field, "accept", match, value);
    }

    private static ElbV2ClientTrust trust(String bundle, String... revocationLists) throws Exception {
        List<TrustStoreRevocation> revocations = new ArrayList<>();
        for (String list : revocationLists) {
            revocations.add(new TrustStoreRevocation(revocations.size() + 1, "CRL", 0, list));
        }
        return ElbV2ClientTrust.of(new TrustStore("arn", "name", bundle, 1, revocations, revocations.size(), "1"));
    }

    private static String decision(ElbV2ClientTrust trust, MutualAuthentication settings, Identity... presented) {
        List<X509Certificate> chain = Stream.of(presented).map(Identity::certificate).toList();
        return trust.refusal(chain, settings, Instant.now()).orElse(ADMITTED);
    }

    @Test
    void onlyACertificateThatLeadsToAnAuthorityOfTheStoreIsAdmitted() throws Exception {
        assertEquals(ADMITTED, decision(trust(bundle(root)), VERIFY, client, issuing));
        assertEquals(ADMITTED, decision(trust(bundle(root, issuing)), VERIFY, client));
        assertEquals(ADMITTED, decision(trust(bundle(issuing)), VERIFY, client), "An intermediate is trusted by itself");
        assertEquals("ClientCertUntrusted", decision(trust(bundle(root)), VERIFY, client), "Its issuer is not known");
        Identity namesake = root("Root");
        assertEquals("ClientCertUntrusted", decision(trust(bundle(namesake)), VERIFY, client, issuing, root));
        assertEquals("ClientCertUntrusted", decision(trust(bundle(root)), VERIFY,
                client("CN=client-1", namesake).sign()));
        assertEquals("ClientCertUntrusted", decision(trust(bundle(root)), VERIFY,
                client("CN=client-1", client).sign(), client, issuing), "A client's certificate issues none");
        assertEquals("ClientCertUntrusted", decision(trust(bundle(root)), VERIFY), "No certificate was presented");
    }

    @Test
    void aCertificateOfTheStoreMustItselfBeAnAuthorityInForce() throws Exception {
        assertEquals("ClientCertUntrusted", decision(trust(bundle(client)), VERIFY, client("CN=x", client).sign()),
                "A client's certificate in the bundle issues none either");
        assertEquals("ClientCertUntrusted", decision(trust(bundle(client)), VERIFY, client));
        Instant now = Instant.now();
        Identity expired = authority("Expired", null).valid(now.minus(Duration.ofHours(3)),
                now.minus(Duration.ofHours(1))).sign();
        assertEquals("ClientCertUntrusted", decision(trust(bundle(expired)), VERIFY, client("CN=x", expired).sign()));
        Identity lowest = authority("Lowest", root).pathLength(0).sign();
        Identity below = intermediate("Below", lowest);
        assertEquals(ADMITTED, decision(trust(bundle(lowest)), VERIFY, client("CN=x", lowest).sign()));
        assertEquals("ClientCertUntrusted", decision(trust(bundle(lowest)), VERIFY, client("CN=x", below).sign(), below));
    }

    @Test
    void theNamesThatAnAuthorityOfTheStoreMayIssueForAreTheOnlyOnes() throws Exception {
        Identity bound = authority("Bound", root).permitted("example.com").sign();
        Identity below = intermediate("Below bound", bound);
        Identity inside = client("CN=inside", below)
                .names(new GeneralName(GeneralName.dNSName, "client.example.com")).sign();
        Identity outside = client("CN=outside", below)
                .names(new GeneralName(GeneralName.dNSName, "client.example.org")).sign();
        for (String bundle : List.of(bundle(bound), bundle(root), bundle(bound, below))) {
            assertEquals(ADMITTED, decision(trust(bundle), VERIFY, inside, below, bound));
            assertEquals("ClientCertUntrusted", decision(trust(bundle), VERIFY, outside, below, bound));
        }
    }

    @Test
    void aCertificateMustBeForClientsAndOfASupportedKind() throws Exception {
        ElbV2ClientTrust trust = trust(bundle(root));
        assertEquals("ClientCertPurposeInvalid", decision(trust, VERIFY,
                client("CN=server", root).purpose(KeyPurposeId.id_kp_serverAuth).sign()));
        assertEquals("ClientCertPurposeInvalid", decision(trust, VERIFY,
                client("CN=signer", root).usage(KeyUsage.keyEncipherment).sign()));
        assertEquals(ADMITTED, decision(trust, VERIFY, client("CN=any", root).purpose(null).sign()));
        assertEquals("ClientCertTypeUnsupported", decision(trust, VERIFY, client("CN=ed", root).ed25519().sign()));
    }

    @Test
    void aClientSendsAtMostFourCertificates() throws Exception {
        Identity second = intermediate("Second", issuing);
        Identity third = intermediate("Third", second);
        assertEquals(ADMITTED, decision(trust(bundle(root)), VERIFY, client("CN=deep", second).sign(), second, issuing));
        assertEquals("ClientCertMaxChainDepthExceeded", decision(trust(bundle(root)), VERIFY,
                client("CN=deep", third).sign(), third, second, issuing, root));
        assertEquals(ADMITTED, decision(trust(bundle(root)), VERIFY,
                client("CN=deep", third).sign(), third, second, issuing), "The root in the trust store counts for none");
    }

    @Test
    void anExpiredCertificateIsAdmittedOnlyWhereExpiryIsIgnored() throws Exception {
        ElbV2ClientTrust trust = trust(bundle(root));
        Instant now = Instant.now();
        Identity expired = client("CN=old", root)
                .valid(now.minus(Duration.ofHours(3)), now.minus(Duration.ofHours(2))).sign();
        Identity early = client("CN=new", root)
                .valid(now.plus(Duration.ofHours(2)), now.plus(Duration.ofHours(3))).sign();

        assertEquals("ClientCertExpired", decision(trust, VERIFY, expired));
        assertEquals(ADMITTED, decision(trust, settings(true), expired));
        assertEquals("ClientCertUntrusted", decision(trust(bundle(root("Other"))), settings(true), expired));
        assertEquals("ClientCertExpired", decision(trust(bundle(root), revocationList(root, root, expired.certificate())),
                VERIFY, expired));
        assertEquals("ClientCertCrlHit", decision(trust(bundle(root), revocationList(root, root, expired.certificate())),
                settings(true), expired));
        assertEquals("ClientCertNotYetValid", decision(trust, settings(true), early));
    }

    @Test
    void aRevokedCertificateIsRefusedAndSoIsOneOfARevokedAuthority() throws Exception {
        Identity other = client("CN=client-2", issuing).sign();
        String revokesTheClient = revocationList(issuing, issuing, client.certificate());
        String revokesTheIssuer = revocationList(root, root, issuing.certificate());

        assertEquals("ClientCertCrlHit", decision(trust(bundle(root), revokesTheClient), VERIFY, client, issuing));
        assertEquals("ClientCertCrlHit", decision(trust(bundle(issuing), revokesTheClient), VERIFY, client));
        assertEquals(ADMITTED, decision(trust(bundle(root), revokesTheClient), VERIFY, other, issuing));
        assertEquals("ClientCertCrlHit", decision(trust(bundle(root), revokesTheIssuer), VERIFY, other, issuing));
        assertEquals("ClientCertCrlHit", decision(trust(bundle(issuing, root), revokesTheIssuer), VERIFY, other),
                "The issuer is trusted by itself, and revoked by the root above it");
        assertEquals("ClientCertCrlHit", decision(trust(bundle(root), revocationList(issuing, issuing),
                revokesTheClient), VERIFY, client, issuing), "Every list counts");
    }

    @Test
    void aRevocationListThatItsIssuerDidNotSignRefusesTheClient() throws Exception {
        assertEquals("ClientCertCrlProcessingError", decision(trust(bundle(root), revocationList(issuing, root)),
                VERIFY, client, issuing));
        Identity renewed = authority("Issuing", root).renewing(issuing).sign();
        assertEquals("ClientCertCrlHit", decision(trust(bundle(renewed), revocationList(issuing, issuing,
                client.certificate())), VERIFY, client), "The same key under another identifier");
        Identity rekeyed = intermediate("Issuing", root);
        assertEquals(ADMITTED, decision(trust(bundle(root), revocationList(rekeyed, rekeyed)), VERIFY, client, issuing),
                "A list of the issuer's other key");
        assertEquals(ADMITTED, decision(trust(bundle(root), revocationList(root("Other"), root("Other"))),
                VERIFY, client, issuing), "A list of an authority the client has nothing to do with");
    }

    @Test
    void oneOfTheIdentityFiltersMustMatch() throws Exception {
        ElbV2ClientTrust trust = trust(bundle(root));
        for (ClientCertificateIdentityFilter matching : List.of(
                filter("subject-cn", "exact", "client-1"), filter("subject-cn", "prefix", "client-"),
                filter("subject-ou", "exact", "Payments"), filter("san-dns", "exact", "client.example.com"),
                filter("san-uri", "prefix", "spiffe://example.com/"))) {
            assertEquals(ADMITTED, decision(trust, settings(false, filter("subject-cn", "exact", "nobody"), matching),
                    client, issuing), matching.toString());
        }
        for (ClientCertificateIdentityFilter other : List.of(
                filter("subject-cn", "exact", "client"), filter("subject-ou", "exact", "client-1"),
                filter("san-dns", "exact", "spiffe://example.com/client"), filter("san-uri", "prefix", "client."))) {
            assertEquals("ClientCertRejected", decision(trust, settings(false, other), client, issuing), other.toString());
        }
    }

    @Test
    void aBundleHoldsCertificatesInPemWithCommentsAndNoBlankLine() throws Exception {
        String certificate = root.pem();
        assertEquals(2, ElbV2ClientTrust.readAuthorities("# the root\n" + certificate + "# the other\n" + issuing.pem())
                .size());
        assertDoesNotThrow(() -> ElbV2ClientTrust.readAuthorities(certificate.replace("\n", "\r\n")));
        for (String unusable : List.of("", "text", "# only a comment", certificate + "\n" + certificate,
                "# a-comment\n" + certificate, "text\n" + certificate, certificate.replace("CERTIFICATE", "X509 CRL"),
                certificate.replaceFirst("[A-Za-z0-9+/]{20}", "AAAAAAAAAAAAAAAAAAAA"),
                certificate + certificate.substring(0, 200),
                client("CN=ed", root).ed25519().sign().pem())) {
            assertThrows(UnusableFileException.class, () -> ElbV2ClientTrust.readAuthorities(unusable), unusable);
        }
        assertEquals(1, ElbV2ClientTrust.readRevocationLists(revocationList(root, root)).size());
        assertThrows(UnusableFileException.class, () -> ElbV2ClientTrust.readRevocationLists(certificate));
    }
}
