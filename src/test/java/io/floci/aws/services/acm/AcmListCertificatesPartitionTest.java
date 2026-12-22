package io.floci.aws.services.acm;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.security.Security;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** ListCertificates lists the certificates of the Region asked for, whatever partition that Region is in. */
class AcmListCertificatesPartitionTest {

    private static final String ACCOUNT = "000000000000";
    private static CertificateGenerator generator;

    @BeforeAll
    static void provider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        generator = new CertificateGenerator();
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void aRegionListsItsOwnCertificatesAndNoOtherRegions(PartitionCase partitionCase, @TempDir Path dir) {
        AcmService acm = new AcmService(new InMemoryStorage<>(), generator,
                FlociCertificateAuthority.loadOrCreate(dir.resolve("tls")),
                new RegionResolver(partitionCase.region(), ACCOUNT), 0);
        Certificate here = acm.requestCertificate("here.example.com", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, null, Map.of(), partitionCase.region());
        acm.requestCertificate("elsewhere.example.com", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, null, Map.of(), "ap-southeast-4");

        List<String> listed = acm.listCertificates(null, null, partitionCase.region(), 100, null).certificates()
                .stream().map(Certificate::getArn).toList();

        assertEquals(List.of(here.getArn()), listed);
        assertEquals(partitionCase.partition(), AwsArnUtils.parse(here.getArn()).partition());
    }
}
