package io.floci.aws.config;

import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The managed listener's SNI key store. AWS endpoint names are spread over leaves instead of
 * making one certificate exceed a client's handshake-message limit. Each leaf repeats the
 * existing local names and IP addresses, so clients without DNS SNI keep reaching Floci.
 * The PEM certificate remains the complete configured and learned SAN inventory.
 */
final class TlsCertificateBundle {
    static final String FILE_NAME = "floci-server.p12";
    static final String PASSWORD = "changeit";
    private static final int SAN_WEIGHT = 12000;

    private TlsCertificateBundle() {}

    static Path write(Path directory, List<String> names, FlociCertificateAuthority ca,
                      TlsKeyAlgorithm algorithm, KeyPair keyPair) throws IOException {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            char[] password = PASSWORD.toCharArray();
            store.load(null, password);
            int index = 0;
            for (List<String> group : groups(names)) {
                TlsCertificateGenerator.GeneratedCertificate issued =
                        ca.issueServerCertificate("localhost", group, algorithm, keyPair);
                X509Certificate certificate = Pem.parseCertificate(issued.certificatePem());
                store.setKeyEntry("floci-" + index++, keyPair.getPrivate(), password,
                        new Certificate[]{certificate, ca.certificate()});
            }
            Path target = directory.resolve(FILE_NAME);
            Path temporary = Files.createTempFile(directory, "floci-server-", ".p12.tmp");
            try {
                FlociCertificateAuthority.restrictToOwnerOnly(temporary, "rw-------");
                try (OutputStream output = Files.newOutputStream(temporary)) {
                    store.store(output, password);
                }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return target.toAbsolutePath();
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot build the managed TLS certificate bundle", e);
        }
    }

    private static List<List<String>> groups(List<String> names) {
        Set<String> all = new LinkedHashSet<>(names);
        Set<String> common = new LinkedHashSet<>(all);
        common.removeAll(new AwsEndpointSpoofing().certificateSans(key ->
                AwsEndpointSpoofing.PROPERTY.equals(key) ? Optional.of("true") : Optional.empty()));
        int commonWeight = common.stream().mapToInt(name -> name.length() + 4).sum();
        int budget = Math.max(SAN_WEIGHT, commonWeight + 512);
        List<List<String>> groups = new ArrayList<>();
        List<String> group = new ArrayList<>(common);
        int weight = commonWeight;
        for (String name : all) {
            if (common.contains(name)) {
                continue;
            }
            int added = name.length() + 4;
            if (group.size() > common.size() && weight + added > budget) {
                groups.add(List.copyOf(group));
                group = new ArrayList<>(common);
                weight = commonWeight;
            }
            group.add(name);
            weight += added;
        }
        groups.add(List.copyOf(group));
        return groups;
    }
}
