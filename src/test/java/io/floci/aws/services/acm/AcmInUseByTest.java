package io.floci.aws.services.acm;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.core.storage.InMemoryStorage;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.Security;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The {@code InUseBy} bookkeeping other services drive: a registered consumer blocks
 * {@code DeleteCertificate} with {@code ResourceInUseException}, as on AWS, until it is released.
 */
class AcmInUseByTest {

    private static final String REGION = "us-east-1";
    private static final String CONSUMER = "arn:aws:cloudfront::000000000000:distribution/E1234567890ABC";
    private static final String MISSING = "arn:aws:acm:us-east-1:000000000000:certificate/00000000-0000-0000-0000-000000000000";

    private static CertificateGenerator generator;
    private AcmService service;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void registerProvider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        generator = new CertificateGenerator();
    }

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        service = new AcmService(new InMemoryStorage<>(), generator,
                FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls")), regionResolver, 0);
    }

    private String requestCertificate() {
        return service.requestCertificate("auth.example.com", List.of(), ValidationMethod.DNS, null,
                KeyAlgorithm.RSA_2048, null, null, Map.of(), REGION).getArn();
    }

    @Test
    void addInUseByRecordsTheConsumerOnce() {
        String arn = requestCertificate();

        service.addInUseBy(arn, CONSUMER, REGION);
        service.addInUseBy(arn, CONSUMER, REGION);

        assertEquals(List.of(CONSUMER), service.describeCertificate(arn, REGION).getInUseBy());
    }

    @Test
    void aCertificateInUseCannotBeDeleted() {
        String arn = requestCertificate();
        service.addInUseBy(arn, CONSUMER, REGION);

        AwsException failure = assertThrows(AwsException.class, () -> service.deleteCertificate(arn, REGION));

        assertEquals("ResourceInUseException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals(List.of(CONSUMER), service.describeCertificate(arn, REGION).getInUseBy());
    }

    @Test
    void removeInUseByReleasesTheCertificateForDeletion() {
        String arn = requestCertificate();
        service.addInUseBy(arn, CONSUMER, REGION);

        service.removeInUseBy(arn, CONSUMER, REGION);

        assertEquals(List.of(), service.describeCertificate(arn, REGION).getInUseBy());
        assertDoesNotThrow(() -> service.deleteCertificate(arn, REGION));
    }

    @Test
    void aTagUnderTheChosenPrefixNamesAUserAndIsListedNowhereElse() {
        String arn = requestCertificate();
        String user = "arn:aws:example:us-east-1:000000000000:thing/one";
        Map<String, String> own = Map.of("team", "a");
        service.addTagsToCertificate(arn, Map.of("team", "a", "example:in-use-by:1", user), REGION);
        assertEquals(List.of(), service.certificateInUseBy(arn, REGION), "without the setting it is a tag as any other");
        assertEquals(2, service.listTagsForCertificate(arn, REGION).size());

        service.inUseByTagPrefix = Optional.of("example:in-use-by:");
        service.addInUseBy(arn, CONSUMER, REGION);

        assertEquals(List.of(CONSUMER, user), service.certificateInUseBy(arn, REGION));
        assertEquals(own, service.listTagsForCertificate(arn, REGION));
        assertEquals(List.of(own), service.getResources().stream().map(ExplorerResource::tags).toList());
        service.removeInUseBy(arn, CONSUMER, REGION);
        assertEquals("ResourceInUseException", assertThrows(AwsException.class,
                () -> service.deleteCertificate(arn, REGION)).getErrorCode());

        service.removeTagsFromCertificate(arn, List.of(Map.of("Key", "example:in-use-by:1")), REGION);

        assertEquals(own, service.listTagsForCertificate(arn, REGION));
        assertDoesNotThrow(() -> service.deleteCertificate(arn, REGION));
    }

    @Test
    void removeInUseByOnAMissingCertificateIsANoOp() {
        assertDoesNotThrow(() -> service.removeInUseBy(MISSING, CONSUMER, REGION));
    }

    @Test
    void addInUseByOnAMissingCertificateIsNotFound() {
        AwsException failure = assertThrows(AwsException.class, () -> service.addInUseBy(MISSING, CONSUMER, REGION));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
    }
}
