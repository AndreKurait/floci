package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.elbv2.model.TrustStoreRevocation;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.cert.CRLException;
import java.security.cert.CRLReason;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509CRLEntry;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A trust store's certificate authorities and revocation lists, read, and the decision about a client's certificate.
 * Every certificate of the bundle is trusted by itself, an intermediate authority without its root as well. What the
 * certificates may be is in the user guides ("Mutual authentication with TLS in Application Load Balancer", "Mutual
 * TLS" for Network Load Balancers), and so are the reasons a client is refused for ("Connection logs", "Error reason
 * codes"). The guides do not say what an expired revocation list counts for: it stays in force here.
 */
final class ElbV2ClientTrust {

    /** "Maximum certificate chain depth". */
    private static final int MAX_CHAIN_DEPTH = 4;
    /** "Maximum client certificate chain size". */
    private static final int MAX_CHAIN_BYTES = 16 * 1024;
    private static final String CLIENT_AUTHENTICATION = "1.3.6.1.5.5.7.3.2";
    private static final int DIGITAL_SIGNATURE = 0;
    private static final int KEY_AGREEMENT = 4;
    private static final int CERTIFICATE_SIGNATURE = 5;
    private static final int DNS_NAME = 2;
    private static final int URI_NAME = 6;
    private static final String SUBJECT_KEY_IDENTIFIER = "2.5.29.14";
    private static final String NAME_CONSTRAINTS = "2.5.29.30";
    private static final String AUTHORITY_KEY_IDENTIFIER = "2.5.29.35";
    private static final Pattern STRONG_DIGEST = Pattern.compile("SHA-?(256|384|512)(with.*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLOCK = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+)-----\\R[A-Za-z0-9+/=\\s]+?-----END \\1-----");

    private final List<X509Certificate> authorities;
    private final List<RevocationList> revocationLists;

    private ElbV2ClientTrust(List<X509Certificate> authorities, List<RevocationList> revocationLists) {
        this.authorities = authorities;
        this.revocationLists = revocationLists;
    }

    /** What a certificate file is refused for. */
    static final class UnusableFileException extends Exception {
        UnusableFileException(String message) {
            super(message);
        }
    }

    static ElbV2ClientTrust of(TrustStore store) throws UnusableFileException {
        List<RevocationList> lists = new ArrayList<>();
        for (TrustStoreRevocation revocation : store.revocations()) {
            readRevocationLists(revocation.content()).forEach(list -> lists.add(new RevocationList(list)));
        }
        return new ElbV2ClientTrust(readAuthorities(store.caCertificatesBundle()), List.copyOf(lists));
    }

    List<X509Certificate> authorities() {
        return authorities;
    }

    /** The certificates of a bundle in PEM: comments start with #, and there is no blank line. */
    static List<X509Certificate> readAuthorities(String bundle) throws UnusableFileException {
        List<X509Certificate> read = new ArrayList<>();
        for (String block : blocks(bundle, "CERTIFICATE")) {
            X509Certificate certificate;
            try {
                certificate = (X509Certificate) x509().generateCertificate(bytes(block));
            } catch (CertificateException e) {
                throw new UnusableFileException("A certificate cannot be read.");
            }
            if (!supported(certificate)) {
                throw new UnusableFileException("The certificate of " + certificate.getSubjectX500Principal()
                        + " has a version, a public key or a signature algorithm that is not supported.");
            }
            read.add(certificate);
        }
        return List.copyOf(read);
    }

    static List<X509CRL> readRevocationLists(String file) throws UnusableFileException {
        List<X509CRL> read = new ArrayList<>();
        for (String block : blocks(file, "X509 CRL")) {
            X509CRL list;
            try {
                list = (X509CRL) x509().generateCRL(bytes(block));
            } catch (CertificateException | CRLException e) {
                throw new UnusableFileException("A certificate revocation list cannot be read.");
            }
            if (!strongSignature(list.getSigAlgName(), list.getSigAlgParams())) {
                throw new UnusableFileException("The signature algorithm " + list.getSigAlgName()
                        + " of the certificate revocation list is not supported.");
            }
            read.add(list);
        }
        return List.copyOf(read);
    }

    private static List<String> blocks(String text, String type) throws UnusableFileException {
        String file = text.stripTrailing();
        List<String> blocks = new ArrayList<>();
        Matcher block = BLOCK.matcher(file);
        int end = 0;
        while (block.find()) {
            requireComments(file.substring(end, block.start()), blocks.isEmpty());
            if (!type.equals(block.group(1)) || block.group().lines().anyMatch(String::isBlank)) {
                throw new UnusableFileException("The file must hold " + type + " blocks in PEM, without blank lines.");
            }
            blocks.add(block.group());
            end = block.end();
        }
        requireComments(file.substring(end), blocks.isEmpty());
        if (blocks.isEmpty()) {
            throw new UnusableFileException("The file holds no " + type + " block in PEM.");
        }
        return blocks;
    }

    /** Requires {@code between}, what stands before, between or after the blocks, to be lines of comments alone. */
    private static void requireComments(String between, boolean first) throws UnusableFileException {
        String lines = first ? between : between.replaceFirst("^[ \\t]*(\\R|$)", "");
        if (lines.isEmpty()) {
            return;
        }
        for (String line : lines.lines().toList()) {
            if (!line.startsWith("#") || line.contains("-")) {
                throw new UnusableFileException("A line outside of the PEM blocks must be a comment, which starts "
                        + "with # and has no - in it.");
            }
        }
    }

    private static ByteArrayInputStream bytes(String block) {
        return new ByteArrayInputStream(block.getBytes(StandardCharsets.US_ASCII));
    }

    private static CertificateFactory x509() throws CertificateException {
        return CertificateFactory.getInstance("X.509");
    }

    private static boolean supported(X509Certificate certificate) {
        PublicKey key = certificate.getPublicKey();
        boolean supportedKey = switch (key) {
            case RSAPublicKey rsa -> rsa.getModulus().bitLength() >= 2048 && rsa.getModulus().bitLength() <= 8192;
            case ECPublicKey ec -> Set.of(256, 384, 521).contains(ec.getParams().getCurve().getField().getFieldSize());
            default -> false;
        };
        return certificate.getVersion() == 3 && supportedKey
                && strongSignature(certificate.getSigAlgName(), certificate.getSigAlgParams());
    }

    private static boolean strongSignature(String algorithm, byte[] encodedParameters) {
        if (!"RSASSA-PSS".equals(algorithm)) {
            return STRONG_DIGEST.matcher(algorithm).matches();
        }
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance(algorithm);
            parameters.init(encodedParameters);
            return STRONG_DIGEST.matcher(parameters.getParameterSpec(PSSParameterSpec.class).getDigestAlgorithm())
                    .matches();
        } catch (Exception unreadable) {
            return false;
        }
    }

    /**
     * Why a client presenting {@code chain}, its own certificate first, is refused, as one of AWS's reason codes, or
     * empty where it is admitted. That it holds the certificate's key is what the TLS handshake has shown.
     */
    Optional<String> refusal(List<X509Certificate> chain, MutualAuthentication settings, Instant now) {
        if (chain.isEmpty()) {
            return Optional.of("ClientCertUntrusted");
        }
        X509Certificate client = chain.getFirst();
        if (chain.size() > MAX_CHAIN_DEPTH) {
            return Optional.of("ClientCertMaxChainDepthExceeded");
        }
        if (tooLarge(chain)) {
            return Optional.of("ClientCertMaxSizeExceeded");
        }
        if (!supported(client)) {
            return Optional.of("ClientCertTypeUnsupported");
        }
        if (now.isBefore(client.getNotBefore().toInstant())) {
            return Optional.of("ClientCertNotYetValid");
        }
        boolean expired = now.isAfter(client.getNotAfter().toInstant());
        if (expired && !settings.ignoresExpiry()) {
            return Optional.of("ClientCertExpired");
        }
        if (!forClients(client)) {
            return Optional.of("ClientCertPurposeInvalid");
        }
        List<X509Certificate> path = path(chain, expired ? client.getNotAfter() : Date.from(now));
        if (path.isEmpty()) {
            return Optional.of("ClientCertUntrusted");
        }
        List<ClientCertificateIdentityFilter> filters = settings.clientCertificateIdentityFilters();
        if (filters != null && !filters.isEmpty() && filters.stream().noneMatch(filter -> matches(client, filter))) {
            return Optional.of("ClientCertRejected");
        }
        for (int i = 0; i + 1 < path.size(); i++) {
            for (RevocationList list : revocationLists) {
                Optional<String> refusal = list.refusal(path.get(i), path.get(i + 1));
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
        }
        return Optional.empty();
    }

    private static boolean tooLarge(List<X509Certificate> chain) {
        int bytes = 0;
        for (X509Certificate certificate : chain) {
            try {
                bytes += certificate.getEncoded().length;
            } catch (CertificateException unreadable) {
                return true;
            }
        }
        return bytes > MAX_CHAIN_BYTES;
    }

    /** An absent extension restricts nothing. */
    private static boolean forClients(X509Certificate certificate) {
        List<String> purposes;
        try {
            purposes = certificate.getExtendedKeyUsage();
        } catch (CertificateException unreadable) {
            return false;
        }
        boolean[] uses = certificate.getKeyUsage();
        return (purposes == null || purposes.contains(CLIENT_AUTHENTICATION))
                && (uses == null || uses[DIGITAL_SIGNATURE] || uses[KEY_AGREEMENT]);
    }

    /** The client's certificate, those that lead from it to an authority of the trust store and that one; or empty. */
    private List<X509Certificate> path(List<X509Certificate> chain, Date at) {
        Set<TrustAnchor> anchors = new HashSet<>();
        authorities.stream().filter(authority -> mayIssue(authority, at))
                .forEach(authority -> anchors.add(new TrustAnchor(authority, null)));
        if (anchors.isEmpty()) {
            return List.of();
        }
        X509CertSelector client = new X509CertSelector();
        client.setCertificate(chain.getFirst());
        try {
            PKIXBuilderParameters parameters = new PKIXBuilderParameters(anchors, client);
            parameters.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters(chain)));
            parameters.setRevocationEnabled(false);
            parameters.setDate(at);
            PKIXCertPathBuilderResult built = (PKIXCertPathBuilderResult) CertPathBuilder.getInstance("PKIX")
                    .build(parameters);
            List<X509Certificate> path = new ArrayList<>();
            for (Certificate certificate : built.getCertPath().getCertificates()) {
                path.add((X509Certificate) certificate);
            }
            int below = path.size();
            path.add(built.getTrustAnchor().getTrustedCert());
            upToItsRoot(path);
            for (int i = below; i < path.size(); i++) {
                if (!allows(path.get(i), path.subList(0, i))) {
                    return List.of();
                }
            }
            return path;
        } catch (CertPathBuilderException untrusted) {
            return List.of();
        } catch (InvalidAlgorithmParameterException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot check a client certificate", e);
        }
    }

    /** The JDK checks this and {@link #allows} of the certificates below one of the trust store, not of that one. */
    private static boolean mayIssue(X509Certificate authority, Date at) {
        boolean[] uses = authority.getKeyUsage();
        return authority.getBasicConstraints() >= 0 && (uses == null || uses[CERTIFICATE_SIGNATURE])
                && !at.before(authority.getNotBefore()) && !at.after(authority.getNotAfter());
    }

    /** Whether {@code authority} lets the chain {@code below} it be that long and have those names. */
    private static boolean allows(X509Certificate authority, List<X509Certificate> below) {
        if (authority.getBasicConstraints() >= 0 && below.size() - 1 > authority.getBasicConstraints()) {
            return false;
        }
        byte[] constraints = authority.getExtensionValue(NAME_CONSTRAINTS);
        if (constraints == null) {
            return true;
        }
        X509CertSelector names = new X509CertSelector();
        try {
            names.setNameConstraints(ASN1OctetString.getInstance(constraints).getOctets());
        } catch (IOException | IllegalArgumentException unreadable) {
            return false;
        }
        // An authority's own new key, issued in its own name, is exempt (RFC 5280, section 6.1.3).
        return below.stream().allMatch(certificate -> names.match(certificate) || certificate != below.getFirst()
                && certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal()));
    }

    /** Adds the authorities above the last one of {@code path} in the trust store: they may have revoked it. */
    private void upToItsRoot(List<X509Certificate> path) {
        List<X509Certificate> above = new ArrayList<>(authorities);
        while (above.removeIf(path.getLast()::equals)) {
            X509Certificate last = path.getLast();
            above.stream().filter(authority -> issued(authority, last)).findFirst().ifPresent(path::add);
        }
    }

    private static boolean issued(X509Certificate authority, X509Certificate certificate) {
        if (!authority.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
            return false;
        }
        try {
            certificate.verify(authority.getPublicKey());
            return true;
        } catch (GeneralSecurityException unverified) {
            return false;
        }
    }

    private static boolean matches(X509Certificate certificate, ClientCertificateIdentityFilter filter) {
        List<String> values = switch (filter.field()) {
            case "subject-cn" -> subject(certificate, "CN");
            case "subject-ou" -> subject(certificate, "OU");
            case "san-dns" -> alternativeNames(certificate, DNS_NAME);
            case "san-uri" -> alternativeNames(certificate, URI_NAME);
            default -> List.of();
        };
        return values.stream().anyMatch("prefix".equals(filter.matchType())
                ? value -> value.startsWith(filter.value()) : value -> value.equals(filter.value()));
    }

    private static List<String> subject(X509Certificate certificate, String type) {
        try {
            List<String> values = new ArrayList<>();
            for (Rdn name : new LdapName(certificate.getSubjectX500Principal().getName()).getRdns()) {
                if (type.equalsIgnoreCase(name.getType())) {
                    values.add(name.getValue().toString());
                }
            }
            return values;
        } catch (InvalidNameException unreadable) {
            return List.of();
        }
    }

    private static List<String> alternativeNames(X509Certificate certificate, int type) {
        try {
            Collection<List<?>> names = certificate.getSubjectAlternativeNames();
            return names == null ? List.of() : names.stream().filter(name -> Integer.valueOf(type).equals(name.get(0)))
                    .map(name -> String.valueOf(name.get(1))).toList();
        } catch (CertificateException unreadable) {
            return List.of();
        }
    }

    /** One revocation list, and which keys it was found to be signed with. */
    private static final class RevocationList {

        private final X509CRL list;
        private final Map<PublicKey, Boolean> signedBy = new ConcurrentHashMap<>();

        private RevocationList(X509CRL list) {
            this.list = list;
        }

        /** A list in the issuer's name that does not verify refuses the client, as nobody can tell what it revokes. */
        private Optional<String> refusal(X509Certificate certificate, X509Certificate issuer) {
            if (!list.getIssuerX500Principal().equals(certificate.getIssuerX500Principal())) {
                return Optional.empty();
            }
            if (!signedBy.computeIfAbsent(issuer.getPublicKey(), this::verifies)) {
                return ofAnotherKey(issuer) ? Optional.empty() : Optional.of("ClientCertCrlProcessingError");
            }
            X509CRLEntry entry = list.getRevokedCertificate(certificate);
            return entry == null || entry.getRevocationReason() == CRLReason.REMOVE_FROM_CRL ? Optional.empty()
                    : Optional.of("ClientCertCrlHit");
        }

        private boolean verifies(PublicKey key) {
            try {
                list.verify(key);
                return true;
            } catch (GeneralSecurityException unverified) {
                return false;
            }
        }

        /** Whether the list and the issuer's certificate both name a key, and not the same one: an authority's old key. */
        private boolean ofAnotherKey(X509Certificate issuer) {
            byte[] signer = keyIdentifier(list.getExtensionValue(AUTHORITY_KEY_IDENTIFIER),
                    value -> AuthorityKeyIdentifier.getInstance(value).getKeyIdentifierOctets());
            byte[] key = keyIdentifier(issuer.getExtensionValue(SUBJECT_KEY_IDENTIFIER),
                    value -> SubjectKeyIdentifier.getInstance(value).getKeyIdentifier());
            return signer != null && key != null && !Arrays.equals(signer, key);
        }

        private static byte[] keyIdentifier(byte[] extension, Function<ASN1Primitive, byte[]> read) {
            if (extension == null) {
                return null;
            }
            try {
                return read.apply(JcaX509ExtensionUtils.parseExtensionValue(extension));
            } catch (IOException | IllegalArgumentException unreadable) {
                return null;
            }
        }
    }
}
