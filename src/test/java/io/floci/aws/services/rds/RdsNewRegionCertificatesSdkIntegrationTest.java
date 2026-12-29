package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Certificate;
import software.amazon.awssdk.services.rds.model.DescribeCertificatesResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsNewRegionCertificatesSdkIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "me-west-1, 901efb46996fb172a441903441268420914fa0b4",
            "sa-west-1, c505958b099f3a50f99e9a925c5c48ee6d363302"
    })
    void newRegionsExposeTheirPublishedCaRatherThanAnEmptyCatalog(String region, String thumbprint) {
        try (RdsClient client = AwsTestClients.create(RdsClient.builder(), "000000000000", Region.of(region))) {
            DescribeCertificatesResponse response = client.describeCertificates(request ->
                    request.certificateIdentifier("rds-ca-rsa2048-g1"));

            assertEquals("rds-ca-rsa2048-g1", response.defaultCertificateForNewLaunches());
            assertEquals(1, response.certificates().size());
            Certificate certificate = response.certificates().getFirst();
            assertEquals("rds-ca-rsa2048-g1", certificate.certificateIdentifier());
            assertEquals(thumbprint, certificate.thumbprint());
            assertEquals("arn:aws:rds:" + region + "::cert:rds-ca-rsa2048-g1", certificate.certificateArn());
            assertNotNull(certificate.validFrom());
            assertNotNull(certificate.validTill());
            assertFalse(certificate.customerOverride());
        }
    }
}
