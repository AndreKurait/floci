package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a TLS handshake for a custom domain is given, by the services that hold the certificates. */
class ApiGatewayDomainCertificatesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String DOMAIN = "api.shop.example";

    @TempDir
    Path directory;

    private final CertificateGenerator generator = new CertificateGenerator();
    private AcmService acm;
    private IamService iam;
    private ApiGatewayService apiGateway;
    private ApiGatewayDomainCertificates certificates;

    @BeforeEach
    void openServices() {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().cloudfront().domainSuffix()).thenReturn(Optional.empty());
        StorageFactory storage = StorageFactories.open(config, "memory");
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        acm = new AcmService(storage, generator, null, config, regions);
        iam = new IamService(storage, config, regions, Clock.systemUTC());
        apiGateway = new ApiGatewayService(storage, config, mock(TlsCertificateManager.class), regions);
        certificates = new ApiGatewayDomainCertificates(apiGateway, new CertificateReferenceResolver(iam, acm));
    }

    /** A load balancer holds ACM's certificates while its listeners start, and a handshake runs on an event loop. */
    @Test
    void aHandshakeDoesNotWaitForAServiceThatHoldsAcmCertificates() throws Exception {
        CertificateGenerator.GeneratedCertificate pair = pair();
        String arn = acm.importCertificate(pair.certificatePem(), pair.privateKeyPem(), null, null, null, REGION)
                .getArn();
        createDomain(arn);

        assertAnsweredWhile(held -> acm.supplyWithCertificatesHeld(() -> {
            held.run();
            return null;
        }), new CertificateMaterial(arn, pair.certificatePem(), pair.privateKeyPem(), null));
    }

    @Test
    void aHandshakeDoesNotWaitForAServiceThatHoldsIamCertificates() throws Exception {
        CertificateGenerator.GeneratedCertificate pair = pair();
        String arn = iam.uploadServerCertificate("shop", "/", pair.certificatePem(), pair.privateKeyPem(), null,
                Map.of()).getArn();
        createDomain(arn);

        assertAnsweredWhile(iam::runWithServerCertificatesHeld,
                new CertificateMaterial(arn, pair.certificatePem(), pair.privateKeyPem(), null));
    }

    private CertificateGenerator.GeneratedCertificate pair() {
        return generator.generateSelfSignedCertificate(DOMAIN, List.of(), KeyAlgorithm.EC_prime256v1);
    }

    private void createDomain(String certificateArn) {
        apiGateway.createDomainName(REGION, Map.of("domainName", DOMAIN, "regionalCertificateArn", certificateArn,
                "endpointConfiguration", Map.of("types", List.of("REGIONAL"))));
    }

    /**
     * Asks for the domain's certificate while another thread runs inside {@code holding}. That thread leaves as soon as
     * this one has its answer or is seen waiting for it, so neither outcome takes any time.
     */
    private void assertAnsweredWhile(Consumer<Runnable> holding, CertificateMaterial expected) throws Exception {
        long handshake = Thread.currentThread().threadId();
        CountDownLatch held = new CountDownLatch(1);
        AtomicBoolean answered = new AtomicBoolean();
        AtomicBoolean waited = new AtomicBoolean();
        Thread holder = Thread.ofPlatform().start(() -> holding.accept(() -> {
            held.countDown();
            while (!answered.get() && !waited.get()) {
                ThreadInfo asking = ManagementFactory.getThreadMXBean().getThreadInfo(handshake);
                waited.set(asking.getLockOwnerId() == Thread.currentThread().threadId());
                Thread.onSpinWait();
            }
        }));
        held.await();
        Optional<CertificateMaterial> material;
        try {
            material = certificates.certificateOf(DOMAIN);
        } finally {
            answered.set(true);
            holder.join();
        }

        assertFalse(waited.get(), "the handshake waited for the thread that holds the certificates");
        assertEquals(Optional.of(expected), material);
    }
}
