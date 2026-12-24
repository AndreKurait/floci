package io.floci.aws.testing;

import io.floci.aws.core.common.Pem;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.GeneralSubtree;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.NameConstraints;
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Certificate authorities, the client certificates they issue and what they revoke, for tests of mutual TLS. */
public final class ClientCertificates {

    private static final AtomicLong SERIAL = new AtomicLong(4096);

    private ClientCertificates() {
    }

    public record Identity(X509Certificate certificate, KeyPair keys) {

        public PrivateKey key() {
            return keys.getPrivate();
        }

        public String pem() {
            return ClientCertificates.pem(certificate);
        }
    }

    public static Identity root(String name) throws Exception {
        return authority(name, null).sign();
    }

    public static Identity intermediate(String name, Identity issuer) throws Exception {
        return authority(name, issuer).sign();
    }

    /** The certificate of an authority, its own root where {@code issuer} is null. */
    public static Issue authority(String name, Identity issuer) {
        Issue issue = new Issue("CN=" + name, issuer);
        issue.constraints = new BasicConstraints(true);
        return issue;
    }

    /** A certificate valid from yesterday to tomorrow, for clients, unless told otherwise. */
    public static Issue client(String subject, Identity issuer) {
        return new Issue(subject, issuer);
    }

    public static final class Issue {

        private final String subject;
        private final Identity issuer;
        private BasicConstraints constraints = new BasicConstraints(false);
        private Instant from = Instant.now().minus(Duration.ofDays(1));
        private Instant until = Instant.now().plus(Duration.ofDays(1));
        private KeyPurposeId purpose = KeyPurposeId.id_kp_clientAuth;
        private int usage = KeyUsage.digitalSignature;
        private GeneralName[] names = {};
        private String keys = "EC";
        private KeyPair renewed;
        private String permitted;

        private Issue(String subject, Identity issuer) {
            this.subject = subject;
            this.issuer = issuer;
        }

        public Issue pathLength(int value) {
            constraints = new BasicConstraints(value);
            return this;
        }

        public Issue valid(Instant first, Instant last) {
            from = first;
            until = last;
            return this;
        }

        public Issue purpose(KeyPurposeId value) {
            purpose = value;
            return this;
        }

        public Issue usage(int value) {
            usage = value;
            return this;
        }

        public Issue names(GeneralName... values) {
            names = values;
            return this;
        }

        /** Another certificate for the keys of {@code former}, which names them by another identifier. */
        public Issue renewing(Identity former) {
            renewed = former.keys();
            return this;
        }

        /** Allows an authority no DNS names but those in {@code domain}. */
        public Issue permitted(String domain) {
            permitted = domain;
            return this;
        }

        public Issue ed25519() {
            keys = "Ed25519";
            return this;
        }

        public Identity sign() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(keys);
            if ("EC".equals(keys)) {
                generator.initialize(new ECGenParameterSpec("secp256r1"));
            }
            KeyPair own = renewed == null ? generator.generateKeyPair() : renewed;
            X500Name name = new X500Name(subject);
            JcaX509v3CertificateBuilder certificate = new JcaX509v3CertificateBuilder(
                    issuer == null ? name : X500Name.getInstance(
                            issuer.certificate().getSubjectX500Principal().getEncoded()),
                    BigInteger.valueOf(SERIAL.incrementAndGet()), Date.from(from), Date.from(until), name,
                    own.getPublic());
            JcaX509ExtensionUtils extensions = new JcaX509ExtensionUtils();
            certificate.addExtension(Extension.subjectKeyIdentifier, false, renewed == null
                    ? extensions.createSubjectKeyIdentifier(own.getPublic())
                    : extensions.createTruncatedSubjectKeyIdentifier(own.getPublic()));
            if (permitted != null) {
                certificate.addExtension(Extension.nameConstraints, true, new NameConstraints(new GeneralSubtree[] {
                        new GeneralSubtree(new GeneralName(GeneralName.dNSName, permitted))}, null));
            }
            certificate.addExtension(Extension.basicConstraints, true, constraints);
            certificate.addExtension(Extension.keyUsage, true, new KeyUsage(constraints.isCA()
                    ? KeyUsage.keyCertSign | KeyUsage.cRLSign : usage));
            if (!constraints.isCA() && purpose != null) {
                certificate.addExtension(Extension.extendedKeyUsage, true, new ExtendedKeyUsage(purpose));
            }
            if (names.length > 0) {
                certificate.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
            }
            PrivateKey signer = issuer == null ? own.getPrivate() : issuer.key();
            return new Identity(new JcaX509CertificateConverter().getCertificate(certificate.build(
                    new JcaContentSignerBuilder("SHA256withECDSA").build(signer))), own);
        }
    }

    /** What {@code issuer} revoked, signed with {@code signer}'s key. */
    public static String revocationList(Identity issuer, Identity signer, X509Certificate... revoked) throws Exception {
        JcaX509v2CRLBuilder list = new JcaX509v2CRLBuilder(issuer.certificate().getSubjectX500Principal(),
                Date.from(Instant.now().minus(Duration.ofHours(1))));
        list.setNextUpdate(Date.from(Instant.now().plus(Duration.ofHours(1))));
        list.addExtension(Extension.authorityKeyIdentifier, false,
                new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(issuer.certificate()));
        for (X509Certificate certificate : revoked) {
            list.addCRLEntry(certificate.getSerialNumber(), new Date(), CRLReason.keyCompromise);
        }
        return pem("X509 CRL", new JcaX509CRLConverter().getCRL(list.build(
                new JcaContentSignerBuilder("SHA256withECDSA").build(signer.key()))).getEncoded());
    }

    /** A client that trusts {@code server} and presents {@code identities}, its own first, or no certificate. */
    public static SSLContext context(String server, Identity... identities) throws Exception {
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("server", Pem.parseCertificate(server));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(identities.length == 0 ? null : new KeyManager[] {new Presenting(identities)},
                trust.getTrustManagers(), null);
        return context;
    }

    /** Presents its certificates whatever authorities the server names: a client may ignore them. */
    private static final class Presenting extends X509ExtendedKeyManager {

        private final Identity[] identities;

        private Presenting(Identity[] identities) {
            this.identities = identities;
        }

        @Override
        public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
            return "client";
        }

        @Override
        public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, SSLEngine engine) {
            return "client";
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return Stream.of(identities).map(Identity::certificate).toArray(X509Certificate[]::new);
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return identities[0].key();
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[] {"client"};
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }
    }

    public static String bundle(Identity... authorities) {
        return Stream.of(authorities).map(Identity::pem).collect(Collectors.joining());
    }

    public static String pem(X509Certificate certificate) {
        try {
            return pem("CERTIFICATE", certificate.getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String type, byte[] encoded) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(encoded)
                + "\n-----END " + type + "-----\n";
    }
}
