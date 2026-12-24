package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.HybridStorage;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.WalStorage;
import io.floci.aws.services.acmpca.model.CaPermission;
import io.floci.aws.services.acmpca.model.CertificateAuthority;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testing.ThreadStates;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AcmPcaServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "811234567890";
    private static final String REGION = "us-east-1";
    private static final TypeReference<Map<String, CertificateAuthority>> TYPE = new TypeReference<>() {};
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void restartRetainsKeysIssuedCertificatesTokensAndRestorationState(String mode) {
        AdjustableClock clock = new AdjustableClock();
        String ca;
        String issued;
        CertificateAuthority expected;
        StorageBackend<String, CertificateAuthority> first = backend(mode);
        first.load();
        try {
            AcmPcaService service = service(first, clock);
            ca = create(service, "same-token");
            issued = root(service, first.get(ca).orElseThrow());
            service.importCertificate(importRequest(ca, service.certificate(
                    arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString()), REGION);
            service.update(arn(ca).put("Status", "DISABLED"), REGION);
            service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
            expected = first.get(ca).orElseThrow();
            first.flush();
        } finally {
            shutdown(first);
        }
        StorageBackend<String, CertificateAuthority> reopened = backend(mode);
        reopened.load();
        try {
            AcmPcaService service = service(reopened, clock);
            assertEquals(expected, reopened.get(ca).orElseThrow());
            assertEquals(ca, create(service, "same-token"));
            service.restore(arn(ca), REGION);
            assertEquals("DISABLED", service.describe(arn(ca), REGION).path("CertificateAuthority").path("Status").asString());
            assertEquals(expected.certificates().get(issued).certificatePem(),
                    service.certificate(arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString());
            assertEquals(expected.csrPem(), service.csr(arn(ca), REGION).path("Csr").asString());
            assertEquals(expected.privateKeyPem(), reopened.get(ca).orElseThrow().privateKeyPem());
            service.update(arn(ca).put("Status", "ACTIVE"), REGION);
            String leaf = service.issue(issueRequest(ca, expected.csrPem(), false), REGION).path("CertificateArn").asString();
            assertNotEquals(issued, leaf);
            X509Certificate certificate = PrivateCaCertificates.certificate(service.certificate(
                    arn(ca).put("CertificateArn", leaf), REGION).path("Certificate").asString());
            assertEquals(-1, certificate.getBasicConstraints());
            assertDoesNotThrow(() -> certificate.verify(
                    PrivateCaCertificates.certificate(expected.certificatePem()).getPublicKey()));
            AuthorityKeyIdentifier issuer = AuthorityKeyIdentifier.getInstance(ASN1OctetString.getInstance(
                    certificate.getExtensionValue(Extension.authorityKeyIdentifier.getId())).getOctets());
            assertNotNull(issuer.getKeyIdentifierOctets());
            assertNull(issuer.getAuthorityCertSerialNumber());
        } finally {
            shutdown(reopened);
        }
    }

    @Test
    void permissionsAreGrantedListedAndRevokedPerPrincipalAndSourceAccount() {
        AdjustableClock clock = new AdjustableClock();
        AcmPcaService service = service(new InMemoryStorage<>(), clock);
        String ca = create(service, null);
        ObjectNode grant = arn(ca).put("Principal", "acm.amazonaws.com").put("SourceAccount", ACCOUNT);
        grant.putArray("Actions").add("IssueCertificate").add("GetCertificate").add("ListPermissions");
        service.createPermission(grant, REGION);

        JsonNode listed = service.listPermissions(arn(ca), REGION).path("Permissions");
        assertEquals(1, listed.size());
        assertEquals("acm.amazonaws.com", listed.get(0).path("Principal").asString());
        assertEquals(ACCOUNT, listed.get(0).path("SourceAccount").asString());
        assertEquals(ca, listed.get(0).path("CertificateAuthorityArn").asString());
        assertEquals(clock.instant().getEpochSecond(), listed.get(0).path("CreatedAt").asLong());
        assertEquals("GetCertificate", listed.get(0).path("Actions").get(0).asString());

        error("PermissionAlreadyExistsException", () -> service.createPermission(grant, REGION));
        error("InvalidArgsException", () -> service.createPermission(
                grant.deepCopy().put("Principal", "other.amazonaws.com"), REGION));
        ObjectNode noActions = grant.deepCopy().put("SourceAccount", "111122223333");
        noActions.putArray("Actions");
        error("InvalidArgsException", () -> service.createPermission(noActions, REGION));

        service.deletePermission(arn(ca).put("Principal", "acm.amazonaws.com").put("SourceAccount", ACCOUNT), REGION);
        assertEquals(0, service.listPermissions(arn(ca), REGION).path("Permissions").size());
        error("ResourceNotFoundException", () -> service.deletePermission(
                arn(ca).put("Principal", "acm.amazonaws.com").put("SourceAccount", ACCOUNT), REGION));
    }

    @Test
    void aPermissionTakesOnlyTheActionsTheApiModelListsAndAtMostThreeOfThem() {
        AcmPcaService service = service(new InMemoryStorage<>(), new AdjustableClock());
        String ca = create(service, null);
        for (String unsupported : List.of("DescribeCertificateAuthority", "GetCertificateAuthorityCertificate",
                "CreateCertificateAuthorityAssociation", "DeleteCertificateAuthorityAssociation", "issuecertificate")) {
            ObjectNode request = arn(ca).put("Principal", "acm.amazonaws.com");
            request.putArray("Actions").add(unsupported);
            error("InvalidArgsException", () -> service.createPermission(request, REGION));
        }
        ObjectNode tooMany = arn(ca).put("Principal", "acm.amazonaws.com");
        tooMany.putArray("Actions").add("IssueCertificate").add("GetCertificate").add("ListPermissions")
                .add("IssueCertificate");
        error("InvalidArgsException", () -> service.createPermission(tooMany, REGION));
        ObjectNode badSource = arn(ca).put("Principal", "acm.amazonaws.com").put("SourceAccount", "123");
        badSource.putArray("Actions").add("IssueCertificate");
        error("InvalidArgsException", () -> service.createPermission(badSource, REGION));
        assertEquals(0, service.listPermissions(arn(ca), REGION).path("Permissions").size());

        ObjectNode repeated = arn(ca).put("Principal", "acm.amazonaws.com");
        repeated.putArray("Actions").add("ListPermissions").add("IssueCertificate").add("ListPermissions");
        service.createPermission(repeated, REGION);
        JsonNode actions = service.listPermissions(arn(ca), REGION).path("Permissions").get(0).path("Actions");
        assertEquals(List.of("IssueCertificate", "ListPermissions"),
                List.of(actions.get(0).asString(), actions.get(1).asString()));
        assertFalse(service.listPermissions(arn(ca), REGION).path("Permissions").get(0).has("SourceAccount"));
    }

    @Test
    void permissionsFollowTheirAuthorityThroughRestoreExpiryAndReset() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        InMemoryStorage<String, CaPermission> permissions = new InMemoryStorage<>();
        AcmPcaService service = new AcmPcaService(store, permissions, new RegionResolver(REGION, ACCOUNT), MAPPER, clock);
        String ca = create(service, null);
        String other = create(service, "other");
        for (String authority : List.of(ca, other)) {
            ObjectNode grant = arn(authority).put("Principal", "acm.amazonaws.com");
            grant.putArray("Actions").add("IssueCertificate");
            service.createPermission(grant, REGION);
        }
        assertEquals(2, permissions.keys().size());

        service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
        error("InvalidStateException", () -> service.listPermissions(arn(ca), REGION));
        service.restore(arn(ca), REGION);
        assertEquals(1, service.listPermissions(arn(ca), REGION).path("Permissions").size());

        service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
        clock.advance(7 * 86400);
        error("ResourceNotFoundException", () -> service.listPermissions(arn(ca), REGION));
        assertEquals(1, permissions.keys().size(), "only the expired authority's permission is removed");
        assertEquals(1, service.listPermissions(arn(other), REGION).path("Permissions").size());

        service.beforeReset();
        try {
            ObjectNode grant = arn(other).put("Principal", "acm.amazonaws.com").put("SourceAccount", ACCOUNT);
            grant.putArray("Actions").add("IssueCertificate");
            error("RequestFailedException", () -> service.createPermission(grant, REGION));
            error("RequestFailedException", () -> service.deletePermission(
                    arn(other).put("Principal", "acm.amazonaws.com"), REGION));
            service.clear();
        } finally {
            service.afterReset();
        }
        assertTrue(permissions.keys().isEmpty());
        assertTrue(store.keys().isEmpty());
    }

    @Test
    void permissionsAreScopedToTheCallersAccountAndRegion() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        InMemoryStorage<String, CaPermission> permissions = new InMemoryStorage<>();
        AcmPcaService service = new AcmPcaService(store, permissions, new RegionResolver(REGION, ACCOUNT), MAPPER, clock);
        String ca = create(service, null);
        ObjectNode grant = arn(ca).put("Principal", "acm.amazonaws.com");
        grant.putArray("Actions").add("IssueCertificate");
        service.createPermission(grant, REGION);

        AcmPcaService foreign = new AcmPcaService(store, permissions, new RegionResolver(REGION, "999999999999"),
                MAPPER, clock);
        error("ResourceNotFoundException", () -> foreign.listPermissions(arn(ca), REGION));
        error("ResourceNotFoundException", () -> service.listPermissions(arn(ca), "us-west-2"));
        assertEquals(1, service.listPermissions(arn(ca), REGION).path("Permissions").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void permissionsSurviveARestart(String mode) {
        AdjustableClock clock = new AdjustableClock();
        TypeReference<Map<String, CaPermission>> permissionType = new TypeReference<>() {};
        String ca;
        StorageBackend<String, CertificateAuthority> first = backend(mode);
        StorageBackend<String, CaPermission> firstPermissions = permissionBackend(mode, permissionType);
        first.load();
        firstPermissions.load();
        try {
            AcmPcaService service = new AcmPcaService(first, firstPermissions, new RegionResolver(REGION, ACCOUNT),
                    MAPPER, clock);
            ca = create(service, null);
            ObjectNode grant = arn(ca).put("Principal", "acm.amazonaws.com").put("SourceAccount", ACCOUNT);
            grant.putArray("Actions").add("IssueCertificate").add("GetCertificate");
            service.createPermission(grant, REGION);
            first.flush();
            firstPermissions.flush();
        } finally {
            shutdown(first);
            shutdown(firstPermissions);
        }
        StorageBackend<String, CertificateAuthority> reopened = backend(mode);
        StorageBackend<String, CaPermission> reopenedPermissions = permissionBackend(mode, permissionType);
        reopened.load();
        reopenedPermissions.load();
        try {
            AcmPcaService service = new AcmPcaService(reopened, reopenedPermissions,
                    new RegionResolver(REGION, ACCOUNT), MAPPER, clock);
            JsonNode listed = service.listPermissions(arn(ca), REGION).path("Permissions");
            assertEquals(1, listed.size());
            assertEquals(ACCOUNT, listed.get(0).path("SourceAccount").asString());
            assertEquals(clock.instant().getEpochSecond(), listed.get(0).path("CreatedAt").asLong());
            assertEquals("GetCertificate", listed.get(0).path("Actions").get(0).asString());
            assertEquals("IssueCertificate", listed.get(0).path("Actions").get(1).asString());
        } finally {
            shutdown(reopened);
            shutdown(reopenedPermissions);
        }
    }

    @Test
    void absoluteValidityReplayRetainsCertificateUntilTokenExpires() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        ObjectNode request = issueRequest(ca, store.get(ca).orElseThrow().csrPem(), true);
        request.putObject("Validity").put("Type", "ABSOLUTE").put("Value", clock.instant().getEpochSecond() + 60);
        String issued = service.issue(request, REGION).path("CertificateArn").asString();
        CertificateAuthority before = store.get(ca).orElseThrow();
        clock.advance(61);
        assertEquals(issued, service.issue(request, REGION).path("CertificateArn").asString());
        assertEquals(before, store.get(ca).orElseThrow());
        error("InvalidArgsException", () -> service.issue(request.deepCopy().put("IdempotencyToken", "new-token"), REGION));
        clock.advance(239);
        error("InvalidArgsException", () -> service.issue(request, REGION));
        assertEquals(before, store.get(ca).orElseThrow());
    }

    @Test
    void unknownRegionRetainsDeploymentPartitionAcrossAuthorityLifecycle() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = new AcmPcaService(store, new RegionResolver("cn-north-1", ACCOUNT), MAPPER, clock);
        String region = "future-1";
        String ca = service.create(createRequest(null), region).path("CertificateAuthorityArn").asString();
        assertTrue(ca.startsWith("arn:aws-cn:acm-pca:future-1:"));
        assertEquals(ca, service.describe(arn(ca), region).path("CertificateAuthority").path("Arn").asString());
        ObjectNode request = issueRequest(ca, store.get(ca).orElseThrow().csrPem(), true)
                .put("TemplateArn", "arn:aws-cn:acm-pca:::template/RootCACertificate/V1");
        String certificate = service.issue(request, region).path("CertificateArn").asString();
        assertTrue(certificate.startsWith(ca + "/certificate/"));
        assertFalse(service.certificate(arn(ca).put("CertificateArn", certificate), region)
                .path("Certificate").asString().isEmpty());
        service.create(createRequest(null), region);
        AcmPcaService foreignPartition = new AcmPcaService(store, new RegionResolver(REGION, ACCOUNT), MAPPER, clock);
        String foreign = foreignPartition.create(createRequest(null), region).path("CertificateAuthorityArn").asString();
        assertEquals(1, foreignPartition.list(MAPPER.createObjectNode(), region).path("CertificateAuthorities").size());
        assertEquals(foreign, foreignPartition.describe(arn(foreign), region)
                .path("CertificateAuthority").path("Arn").asString());
        assertEquals(2, service.list(MAPPER.createObjectNode(), region).path("CertificateAuthorities").size());
        String token = service.list(MAPPER.createObjectNode().put("MaxResults", 1), region).path("NextToken").asString();
        assertFalse(token.isEmpty());
        assertEquals(1, service.list(MAPPER.createObjectNode().put("NextToken", token), region)
                .path("CertificateAuthorities").size());
        error("InvalidArnException", () -> service.describe(arn(ca.replace("arn:aws-cn:", "arn:aws:")), region));
        error("ResourceNotFoundException", () -> service.describe(arn(ca), "future-2"));
        service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), region);
        assertEquals("DELETED", service.describe(arn(ca), region).path("CertificateAuthority").path("Status").asString());
    }

    @Test
    void rootIssuanceReplaySurvivesActivationUntilTokenExpiry() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        ObjectNode request = issueRequest(ca, store.get(ca).orElseThrow().csrPem(), true);
        String issued = service.issue(request, REGION).path("CertificateArn").asString();
        service.importCertificate(importRequest(ca, service.certificate(
                arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString()), REGION);
        clock.advance(299);
        assertEquals(issued, service.issue(request, REGION).path("CertificateArn").asString());
        assertEquals(1, store.get(ca).orElseThrow().certificates().size());
        clock.advance(1);
        assertNotEquals(issued, service.issue(request, REGION).path("CertificateArn").asString());
        assertEquals(2, store.get(ca).orElseThrow().certificates().size());
    }

    @Test
    void anActiveRootTakesAReissuedCertificateAndADisabledOrDeletedOneDoesNot() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        ObjectNode request = issueRequest(ca, store.get(ca).orElseThrow().csrPem(), true);
        String issued = service.issue(request, REGION).path("CertificateArn").asString();
        service.importCertificate(importRequest(ca, service.certificate(
                arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString()), REGION);
        ObjectNode fresh = request.deepCopy().put("IdempotencyToken", "fresh");
        String reissued = service.issue(fresh, REGION).path("CertificateArn").asString();
        assertNotEquals(issued, reissued);
        String certificate = service.certificate(arn(ca).put("CertificateArn", reissued), REGION)
                .path("Certificate").asString();
        service.importCertificate(importRequest(ca, certificate), REGION);
        assertEquals("ACTIVE", store.get(ca).orElseThrow().status());
        assertEquals(certificate, service.caCertificate(arn(ca), REGION).path("Certificate").asString());

        fresh.remove("IdempotencyToken");
        service.update(arn(ca).put("Status", "DISABLED"), REGION);
        error("InvalidStateException", () -> service.issue(fresh, REGION));
        error("InvalidStateException", () -> service.importCertificate(importRequest(ca, certificate), REGION));
        service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
        error("InvalidStateException", () -> service.issue(fresh, REGION));
        error("InvalidStateException", () -> service.importCertificate(importRequest(ca, certificate), REGION));
        assertEquals(2, store.get(ca).orElseThrow().certificates().size());
    }

    @Test
    void deletionExpiresOnlyAtItsDeadlineAndTokensExpireAfterFiveMinutes() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = create(service, "creation-token");
        assertEquals(ca, create(service, "creation-token"));
        String issued = root(service, store.get(ca).orElseThrow());
        assertEquals(issued, root(service, store.get(ca).orElseThrow()));
        clock.advance(300);
        assertNotEquals(ca, create(service, "creation-token"));
        assertNotEquals(issued, root(service, store.get(ca).orElseThrow()));
        service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
        clock.advance(7 * 86400 - 1);
        assertEquals("DELETED", service.describe(arn(ca), REGION).path("CertificateAuthority").path("Status").asString());
        clock.advance(1);
        error("ResourceNotFoundException", () -> service.describe(arn(ca), REGION));
        assertFalse(store.keys().contains(ca));
        error("ResourceNotFoundException", () -> service.restore(arn(ca), REGION));
        assertEquals(1, store.keys().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-ca", "not-critical", "no-cert-sign", "constrained", "wrong-subject", "expired", "future"})
    void matchingKeyCertificatesWithInvalidCaConstraintsCannotActivate(String shape) throws Exception {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        CertificateAuthority before = store.get(ca).orElseThrow();
        PKCS10CertificationRequest csr = PrivateCaCertificates.csr(before.csrPem());
        X500Name subject = "wrong-subject".equals(shape) ? new X500Name("CN=another-root") : csr.getSubject();
        Instant start = clock.instant().plusSeconds("future".equals(shape) ? 3600 : -86400);
        Instant end = clock.instant().plusSeconds("expired".equals(shape) ? -60 : 86400);
        X509v3CertificateBuilder builder = new X509v3CertificateBuilder(subject, BigInteger.TEN,
                Date.from(start), Date.from(end), subject, csr.getSubjectPublicKeyInfo());
        builder.addExtension(Extension.basicConstraints, !"not-critical".equals(shape),
                new BasicConstraints(!"not-ca".equals(shape)));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage("no-cert-sign".equals(shape)
                ? KeyUsage.digitalSignature : KeyUsage.keyCertSign));
        if ("constrained".equals(shape)) {
            builder.addExtension(new ASN1ObjectIdentifier("1.2.3.4"), true,
                    new DERUTF8String("unsupported constraint"));
        }
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(
                new JcaContentSignerBuilder("SHA256withRSA").build(Pem.parsePrivateKey(before.privateKeyPem()))));
        certificate.verify(certificate.getPublicKey());
        String expected = switch (shape) {
            case "constrained" -> "InvalidRequestException";
            case "wrong-subject" -> "CertificateMismatchException";
            default -> "MalformedCertificateException";
        };
        error(expected,
                () -> service.importCertificate(importRequest(ca, PrivateCaCertificates.pem(certificate)), REGION));
        assertEquals(before, store.get(ca).orElseThrow());
        assertEquals(Set.of(ca), store.keys());
    }

    @Test
    void authoritiesStoredBeforeSubordinateSupportLoadAsUntaggedRoots() throws Exception {
        AdjustableClock clock = new AdjustableClock();
        StorageBackend<String, CertificateAuthority> first = backend("persistent");
        first.load();
        String ca = create(service(first, clock), null);
        first.flush();
        Path path = directory.resolve("authorities.json");
        JsonNode stored = MAPPER.readTree(path.toFile());
        for (JsonNode record : stored.findParents("csrPem")) {
            ((ObjectNode) record).remove(List.of("type", "certificateChainPem", "keyStorageSecurityStandard", "tags"));
        }
        MAPPER.writeValue(path.toFile(), stored);
        StorageBackend<String, CertificateAuthority> reopened = backend("persistent");
        reopened.load();
        AcmPcaService service = service(reopened, clock);
        ObjectNode description = (ObjectNode) service.describe(arn(ca), REGION).path("CertificateAuthority");
        assertEquals("ROOT", description.path("Type").asString());
        assertFalse(description.has("KeyStorageSecurityStandard"));
        String issued = root(service, reopened.get(ca).orElseThrow());
        service.importCertificate(importRequest(ca, service.certificate(
                arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString()), REGION);
        assertEquals("ACTIVE", service.describe(arn(ca), REGION).path("CertificateAuthority").path("Status").asString());
    }

    @Test
    void persistentCommitFailureDoesNotPublishActivationOrLoseItsPriorKey() throws Exception {
        AdjustableClock clock = new AdjustableClock();
        StorageBackend<String, CertificateAuthority> store = backend("persistent");
        store.load();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        String issued = root(service, store.get(ca).orElseThrow());
        String pem = service.certificate(arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString();
        CertificateAuthority before = store.get(ca).orElseThrow();
        Path path = directory.resolve("authorities.json");
        Path retained = directory.resolve("prior.json");
        byte[] original = Files.readAllBytes(path);
        Files.move(path, retained);
        Files.createDirectory(path);
        try {
            AwsException failure = assertThrows(AwsException.class,
                    () -> service.importCertificate(importRequest(ca, pem), REGION));
            assertEquals(500, failure.getHttpStatus());
            assertEquals(before, store.get(ca).orElseThrow());
            assertArrayEquals(original, Files.readAllBytes(retained));
        } finally {
            Files.delete(path);
            Files.move(retained, path);
        }
        StorageBackend<String, CertificateAuthority> reopened = backend("persistent");
        reopened.load();
        assertEquals(before, reopened.get(ca).orElseThrow());
        service.importCertificate(importRequest(ca, pem), REGION);
        assertEquals("ACTIVE", store.get(ca).orElseThrow().status());
    }

    @Test
    void unprefixedLegacyRecordsAreNotMigratedOrRemovedByScopedOperations() {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> raw = new InMemoryStorage<>();
        AcmPcaService original = service(raw, clock);
        String ca = create(original, null);
        CertificateAuthority legacy = raw.get(ca).orElseThrow();
        AccountAwareStorageBackend<CertificateAuthority> aware = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        AcmPcaService scoped = service(aware, clock);
        error("ResourceNotFoundException", () -> scoped.describe(arn(ca), REGION));
        AcmPcaService foreign = new AcmPcaService(new AccountAwareStorageBackend<>(raw, null, "811234567891"),
                new RegionResolver(REGION, "811234567891"), MAPPER, clock);
        error("ResourceNotFoundException", () -> foreign.delete(arn(ca), REGION));
        assertEquals(Set.of(ca), raw.keys());
        assertEquals(legacy, raw.get(ca).orElseThrow());
        aware.put(ca, legacy);
        scoped.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
        assertEquals(legacy, raw.get(ca).orElseThrow());
        assertEquals("DELETED", raw.get(ACCOUNT + "/" + ca).orElseThrow().status());
        clock.advance(7 * 86400);
        error("ResourceNotFoundException", () -> scoped.describe(arn(ca), REGION));
        assertEquals(Set.of(ca), raw.keys());
        assertEquals(legacy, raw.get(ca).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "17", "\"wrong\"", "{}", "{\"Country\":\"USA\"}",
            "{\"CommonName\":false}", "{\"CommonName\":\"\"}", "{\"CustomAttributes\":[]}", "{\"SerialNumber\":\"☃\"}"})
    void invalidSubjectShapesDoNotCreateKeysOrRecords(String subject) throws Exception {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        ObjectNode request = createRequest(null);
        request.withObject("/CertificateAuthorityConfiguration").set("Subject", MAPPER.readTree(subject));
        error("InvalidArgsException", () -> service.create(request, REGION));
        assertTrue(store.keys().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"CommonName,64", "Organization,64", "OrganizationalUnit,64", "State,128", "Locality,128"})
    void subjectLimitsCountUnicodeScalarsAndPreserveTheirCsrValues(String field, int maximum) {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        ObjectNode request = createRequest(null);
        ASN1ObjectIdentifier oid = switch (field) {
            case "CommonName" -> BCStyle.CN;
            case "Organization" -> BCStyle.O;
            case "OrganizationalUnit" -> BCStyle.OU;
            case "State" -> BCStyle.ST;
            case "Locality" -> BCStyle.L;
            default -> throw new IllegalArgumentException(field);
        };
        for (String scalar : List.of(new String(Character.toChars(0x1F642)), "é")) {
            String value = scalar.repeat(maximum);
            request.withObject("/CertificateAuthorityConfiguration/Subject").put(field, value);
            String ca = service.create(request, REGION).path("CertificateAuthorityArn").asString();
            CertificateAuthority authority = store.get(ca).orElseThrow();
            assertEquals(value, authority.subject().get(field));
            PKCS10CertificationRequest csr = PrivateCaCertificates.csr(authority.csrPem());
            assertEquals(value, assertInstanceOf(ASN1String.class,
                    csr.getSubject().getRDNs(oid)[0].getFirst().getValue()).getString());
            List<CertificateAuthority> before = List.copyOf(store.scan(key -> true));
            request.withObject("/CertificateAuthorityConfiguration/Subject").put(field, value + scalar);
            error("InvalidArgsException", () -> service.create(request, REGION));
            assertEquals(before, store.scan(key -> true));
        }
    }

    @Test
    void subjectStringsRemainLiteralInTheirCsr() {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        for (Map.Entry<String, ASN1ObjectIdentifier> field : Map.of("CommonName", BCStyle.CN, "Organization", BCStyle.O,
                "OrganizationalUnit", BCStyle.OU, "State", BCStyle.ST, "Locality", BCStyle.L).entrySet()) {
            ObjectNode request = createRequest(null);
            for (String value : List.of("#not-hex", "\\leading")) {
                request.withObject("/CertificateAuthorityConfiguration/Subject").put(field.getKey(), value);
                String arn = service.create(request, REGION).path("CertificateAuthorityArn").asString();
                PKCS10CertificationRequest csr = PrivateCaCertificates.csr(store.get(arn).orElseThrow().csrPem());
                assertEquals(value, assertInstanceOf(ASN1String.class,
                        csr.getSubject().getRDNs(field.getValue())[0].getFirst().getValue()).getString());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0xD800, 0xDC00})
    void unpairedSurrogatesDoNotCreateKeysOrRecords(int surrogate) {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        ObjectNode request = createRequest(null);
        request.withObject("/CertificateAuthorityConfiguration/Subject")
                .put("CommonName", "name" + (char) surrogate);
        error("InvalidArgsException", () -> service.create(request, REGION));
        assertTrue(store.keys().isEmpty());
    }

    @Test
    void malformedApiPassthroughDoesNotIssueOrChangeTheAuthority() throws Exception {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        String ca = create(service, null);
        CertificateAuthority before = store.get(ca).orElseThrow();
        for (String value : List.of("[]", "false", "17", "\"wrong\"")) {
            ObjectNode request = issueRequest(ca, before.csrPem(), true);
            request.set("ApiPassthrough", MAPPER.readTree(value));
            error("InvalidArgsException", () -> service.issue(request, REGION));
            assertEquals(before, store.get(ca).orElseThrow());
        }
    }

    @Test
    void rejectedUpdatesPreserveCompleteStateAndDescriptionsNeverExposeSigningKeys() {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        String ca = create(service, null);
        CertificateAuthority before = store.get(ca).orElseThrow();
        error("InvalidStateException", () -> service.update(arn(ca).put("Status", "ACTIVE"), REGION));
        error("InvalidArgsException", () -> service.delete(arn(ca).put("PermanentDeletionTimeInDays", 0), REGION));
        error("InvalidArgsException", () -> service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7.1), REGION));
        ObjectNode revocation = arn(ca);
        revocation.putObject("RevocationConfiguration").putObject("OcspConfiguration").put("Enabled", true);
        error("InvalidArgsException", () -> service.update(revocation, REGION));
        assertEquals(before, store.get(ca).orElseThrow());
        String response = service.describe(arn(ca), REGION).toString();
        assertFalse(response.contains("PRIVATE KEY"));
        assertFalse(response.contains("privateKeyPem"));
        assertFalse(response.contains("csrPem"));
    }

    private StorageBackend<String, CertificateAuthority> backend(String mode) {
        Path path = directory.resolve("authorities.json");
        return switch (mode) {
            case "persistent" -> new PersistentStorage<>(path, TYPE);
            case "hybrid" -> new HybridStorage<>(path, TYPE, 3_600_000);
            case "wal" -> new WalStorage<>(path, directory.resolve("authorities.wal"), TYPE, 3_600_000);
            default -> throw new IllegalArgumentException(mode);
        };
    }

    private StorageBackend<String, CaPermission> permissionBackend(String mode,
                                                                   TypeReference<Map<String, CaPermission>> type) {
        Path path = directory.resolve("permissions.json");
        return switch (mode) {
            case "persistent" -> new PersistentStorage<>(path, type);
            case "hybrid" -> new HybridStorage<>(path, type, 3_600_000);
            case "wal" -> new WalStorage<>(path, directory.resolve("permissions.wal"), type, 3_600_000);
            default -> throw new IllegalArgumentException(mode);
        };
    }

    private static <V> void shutdown(StorageBackend<String, V> backend) {
        if (backend instanceof WalStorage<String, V> wal) {
            wal.shutdown();
        } else if (backend instanceof HybridStorage<String, V> hybrid) {
            hybrid.shutdown();
        }
    }

    @Test
    void storedTagsReadOnlyTheExactOwnedAuthority() {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AdjustableClock clock = new AdjustableClock();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        CertificateAuthority original = store.get(ca).orElseThrow();
        store.put(ca, original.tagged(Map.of("Environment", "prod")));
        assertEquals("acm-pca", service.namespace());
        assertEquals(Map.of("Environment", "prod"), service.storedTags(ca));
        assertTrue(service.find("certificate-authority", List.of(ca), REGION).isEmpty());
        assertEquals(Map.of(), service.storedTags(ca + "/certificate/leaf"));
        assertEquals(Map.of(), service.storedTags(ca.replace(REGION, "us-west-2")));
        assertEquals(Map.of(), service.storedTags(ca.replace("arn:aws:", "arn:aws-us-gov:")));
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
        AcmPcaService foreign = new AcmPcaService(store, new RegionResolver(REGION, "999999999999"), MAPPER, clock);
        assertEquals(Map.of(), foreign.storedTags(ca));
        store.put(ca, original.tagged(Map.of("Environment", "dev")));
        assertEquals(Map.of("Environment", "dev"), service.storedTags(ca));
        assertEquals(original.tagged(Map.of("Environment", "dev")), store.get(ca).orElseThrow());
    }

    @Test
    void expiredAuthorityTagLookupDoesNotMutateStorage() {
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AdjustableClock clock = new AdjustableClock();
        AcmPcaService service = service(store, clock);
        String ca = create(service, null);
        CertificateAuthority expired = store.get(ca).orElseThrow().tagged(Map.of("Environment", "prod"))
                .transition("DELETED", null, clock.instant(), clock.instant());
        store.put(ca, expired);
        assertEquals(Map.of(), service.storedTags(ca));
        assertEquals(expired, store.get(ca).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "issue", "import", "update", "delete", "restore", "tag", "untag"})
    void resetRejectsWritesBeforeAndAfterStorageClear(String operation) {
        StorageBackend<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        String ca = create(service, null);
        CertificateAuthority original = store.get(ca).orElseThrow();
        Runnable write = switch (operation) {
            case "create" -> () -> create(service, "during-reset");
            case "issue" -> () -> root(service, original);
            case "import" -> () -> service.importCertificate(arn(ca), REGION);
            case "update" -> () -> service.update(arn(ca).put("Status", "DISABLED"), REGION);
            case "delete" -> () -> service.delete(arn(ca).put("PermanentDeletionTimeInDays", 7), REGION);
            case "restore" -> () -> service.restore(arn(ca), REGION);
            case "tag" -> () -> service.tag(arn(ca), REGION);
            case "untag" -> () -> service.untag(arn(ca), REGION);
            default -> throw new IllegalArgumentException(operation);
        };
        service.beforeReset();
        try {
            error("RequestFailedException", write);
            assertEquals(original, store.get(ca).orElseThrow());
            assertEquals(ca, service.describe(arn(ca), REGION).path("CertificateAuthority").path("Arn").asString());
            service.clear();
            error("RequestFailedException", write);
            assertTrue(store.scan(key -> true).isEmpty());
        } finally {
            service.afterReset();
        }
        String replacement = create(service, "after-reset");
        assertTrue(store.get(replacement).isPresent());
        assertTrue(store.get(ca).isEmpty());
    }

    @Test
    void beforeResetDrainsTheActiveWriteBeforeClearing() throws Exception {
        ParkingStore<CertificateAuthority> store = new ParkingStore<>();
        AcmPcaService service = service(store, new AdjustableClock());
        ExecutorService workers = Executors.newFixedThreadPool(2);
        AtomicReference<Thread> resetThread = new AtomicReference<>();
        store.parkNextWrite();
        try {
            Future<String> creating = workers.submit(() -> create(service, "in-flight"));
            assertTrue(store.awaitParked(), "create reached the store write");
            Future<?> resetting = workers.submit(() -> {
                resetThread.set(Thread.currentThread());
                service.beforeReset();
            });
            ThreadStates.awaitBlockedOrDone(resetThread, resetting);
            if (resetting.isDone()) {
                resetting.get(5, TimeUnit.SECONDS);
            }
            assertFalse(resetting.isDone(), "reset must drain the active authority write");
            store.release();
            String ca = creating.get(5, TimeUnit.SECONDS);
            resetting.get(5, TimeUnit.SECONDS);
            assertTrue(store.get(ca).isPresent());
            service.clear();
            error("RequestFailedException", () -> create(service, "after-clear"));
            assertTrue(store.scan(key -> true).isEmpty());
        } finally {
            store.release();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            service.afterReset();
        }
    }

    @Test
    void afterResetWithoutAdmissionAndAfterFailedResetAllowsWrites() {
        StorageBackend<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, new AdjustableClock());
        service.afterReset();
        String ca = create(service, "before-reset");
        service.beforeReset();
        service.afterReset();
        assertEquals(ca, create(service, "before-reset"));
        assertTrue(store.get(create(service, "after-reset")).isPresent());
    }

    @ParameterizedTest
    @CsvSource({"false,1,0,false,false,false", "true,1,0,false,false,false",
            "false,2,0,false,false,true", "true,3,0,false,false,true",
            "false,1,-1,false,false,true", "false,1,0,true,false,true",
            "false,1,0,false,true,true", "true,2,0,false,true,true"})
    void issuanceHonorsRemainingAncestorPathLength(boolean rootLimited, int allowance, int requestedPathLength,
                                                  boolean rollover, boolean childRollover, boolean allowed) throws Exception {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        ObjectNode configuration = createRequest(null).put("CertificateAuthorityType", "SUBORDINATE");
        ((ObjectNode) configuration.path("CertificateAuthorityConfiguration").path("Subject"))
                .put("CommonName", rollover ? "Intermediate" : "Signer");
        String ca = service.create(configuration, REGION).path("CertificateAuthorityArn").asString();
        CertificateAuthority pending = store.get(ca).orElseThrow();
        PrivateCaCertificates.KeyMaterial rootKey = PrivateCaCertificates.create(Map.of("CommonName", "Root"));
        PrivateCaCertificates.KeyMaterial intermediateKey =
                PrivateCaCertificates.create(Map.of("CommonName", "Intermediate"));
        Instant start = clock.instant().minusSeconds(60);
        Instant end = clock.instant().plus(30, ChronoUnit.DAYS);
        PKCS10CertificationRequest rootCsr = PrivateCaCertificates.csr(rootKey.csrPem());
        X509v3CertificateBuilder rootBuilder = new X509v3CertificateBuilder(rootCsr.getSubject(), BigInteger.ONE,
                Date.from(start), Date.from(end), rootCsr.getSubject(), rootCsr.getSubjectPublicKeyInfo());
        rootBuilder.addExtension(Extension.basicConstraints, true,
                rootLimited ? new BasicConstraints(allowance) : new BasicConstraints(true));
        rootBuilder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign));
        X509Certificate rootCertificate = new JcaX509CertificateConverter().getCertificate(rootBuilder.build(
                new JcaContentSignerBuilder("SHA256withRSA").build(Pem.parsePrivateKey(rootKey.privateKeyPem()))));
        X509Certificate intermediate = PrivateCaCertificates.issue(PrivateCaCertificates.csr(intermediateKey.csrPem()),
                rootKey.privateKeyPem(), rootCertificate, rootLimited ? 3 : allowance, start, end);
        X509Certificate signer = PrivateCaCertificates.issue(PrivateCaCertificates.csr(pending.csrPem()),
                intermediateKey.privateKeyPem(), intermediate, requestedPathLength < 0 ? 0 : 1, start, end);
        String chain = PrivateCaCertificates.pem(intermediate) + PrivateCaCertificates.pem(rootCertificate);
        service.importCertificate(importRequest(ca, PrivateCaCertificates.pem(signer))
                .put("CertificateChain", Base64.getEncoder().encodeToString(chain.getBytes(StandardCharsets.US_ASCII))),
                REGION);
        CertificateAuthority before = store.get(ca).orElseThrow();
        PrivateCaCertificates.KeyMaterial child = PrivateCaCertificates.create(
                Map.of("CommonName", childRollover ? "Signer" : "Child"));
        ObjectNode request = issueRequest(ca, child.csrPem(), false);
        if (requestedPathLength >= 0) {
            request.put("TemplateArn", "arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen"
                    + requestedPathLength + "/V1");
        }
        if (allowed) {
            String issued = service.issue(request, REGION).path("CertificateArn").asString();
            X509Certificate certificate = PrivateCaCertificates.certificate(service.certificate(
                    arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString());
            assertEquals(requestedPathLength, certificate.getBasicConstraints());
            assertDoesNotThrow(() -> certificate.verify(signer.getPublicKey()));
        } else {
            error("InvalidArgsException", () -> service.issue(request, REGION));
            assertEquals(before, store.get(ca).orElseThrow(), "Rejected issuance must preserve certificates and tokens");
        }
    }

    @ParameterizedTest
    @CsvSource({"30,10,30,20,false,false", "10,30,30,20,false,false",
            "30,30,10,20,false,false", "30,10,30,10,false,true",
            "10,30,30,10,false,true", "30,30,10,10,false,true",
            "30,10,30,20,true,false", "30,10,30,5,true,true"})
    void issuanceHonorsEveryIssuerExpiration(int rootDays, int intermediateDays, int signerDays,
                                            int requestedDays, boolean subordinate, boolean allowed) throws Exception {
        AdjustableClock clock = new AdjustableClock();
        InMemoryStorage<String, CertificateAuthority> store = new InMemoryStorage<>();
        AcmPcaService service = service(store, clock);
        String ca = service.create(createRequest(null).put("CertificateAuthorityType", "SUBORDINATE"), REGION)
                .path("CertificateAuthorityArn").asString();
        CertificateAuthority pending = store.get(ca).orElseThrow();
        PrivateCaCertificates.KeyMaterial rootKey = PrivateCaCertificates.create(Map.of("CommonName", "Root"));
        PrivateCaCertificates.KeyMaterial intermediateKey =
                PrivateCaCertificates.create(Map.of("CommonName", "Intermediate"));
        Instant start = clock.instant().minusSeconds(60);
        X509Certificate rootCertificate = PrivateCaCertificates.issue(PrivateCaCertificates.csr(rootKey.csrPem()),
                rootKey.privateKeyPem(), null, null, start, clock.instant().plus(rootDays, ChronoUnit.DAYS));
        X509Certificate intermediate = PrivateCaCertificates.issue(PrivateCaCertificates.csr(intermediateKey.csrPem()),
                rootKey.privateKeyPem(), rootCertificate, 2, start,
                clock.instant().plus(intermediateDays, ChronoUnit.DAYS));
        X509Certificate signer = PrivateCaCertificates.issue(PrivateCaCertificates.csr(pending.csrPem()),
                intermediateKey.privateKeyPem(), intermediate, 1, start,
                clock.instant().plus(signerDays, ChronoUnit.DAYS));
        String chain = PrivateCaCertificates.pem(intermediate) + PrivateCaCertificates.pem(rootCertificate);
        service.importCertificate(importRequest(ca, PrivateCaCertificates.pem(signer))
                .put("CertificateChain", Base64.getEncoder().encodeToString(chain.getBytes(StandardCharsets.US_ASCII))),
                REGION);
        CertificateAuthority before = store.get(ca).orElseThrow();
        PrivateCaCertificates.KeyMaterial child = PrivateCaCertificates.create(Map.of("CommonName", "Child"));
        ObjectNode request = issueRequest(ca, child.csrPem(), false);
        request.putObject("Validity").put("Type", "DAYS").put("Value", requestedDays);
        if (subordinate) {
            request.put("TemplateArn", "arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen0/V1");
        }
        if (allowed) {
            String issued = service.issue(request, REGION).path("CertificateArn").asString();
            X509Certificate certificate = PrivateCaCertificates.certificate(service.certificate(
                    arn(ca).put("CertificateArn", issued), REGION).path("Certificate").asString());
            assertEquals(clock.instant().plus(requestedDays, ChronoUnit.DAYS), certificate.getNotAfter().toInstant());
            assertDoesNotThrow(() -> certificate.verify(signer.getPublicKey()));
        } else {
            error("InvalidArgsException", () -> service.issue(request, REGION));
            assertEquals(before, store.get(ca).orElseThrow(), "Rejected issuance must preserve certificates and tokens");
        }
    }

    private static AcmPcaService service(StorageBackend<String, CertificateAuthority> backend, Clock clock) {
        return new AcmPcaService(backend, new RegionResolver(REGION, ACCOUNT), MAPPER, clock);
    }

    private static String create(AcmPcaService service, String token) {
        return service.create(createRequest(token), REGION).path("CertificateAuthorityArn").asString();
    }

    private static ObjectNode createRequest(String token) {
        ObjectNode request = MAPPER.createObjectNode().put("CertificateAuthorityType", "ROOT");
        request.putObject("CertificateAuthorityConfiguration").put("KeyAlgorithm", "RSA_2048")
                .put("SigningAlgorithm", "SHA256WITHRSA").putObject("Subject").put("CommonName", "unit-ca");
        if (token != null) {
            request.put("IdempotencyToken", token);
        }
        return request;
    }

    private static String root(AcmPcaService service, CertificateAuthority authority) {
        return service.issue(issueRequest(authority.arn(), authority.csrPem(), true), REGION).path("CertificateArn").asString();
    }

    private static ObjectNode issueRequest(String ca, String csr, boolean root) {
        ObjectNode request = arn(ca).put("Csr", Base64.getEncoder().encodeToString(csr.getBytes(StandardCharsets.US_ASCII)))
                .put("SigningAlgorithm", "SHA256WITHRSA").put("IdempotencyToken", root ? "root-token" : "leaf-token");
        if (root) {
            request.put("TemplateArn", "arn:aws:acm-pca:::template/RootCACertificate/V1");
        }
        request.putObject("Validity").put("Type", "DAYS").put("Value", root ? 365 : 1);
        return request;
    }

    private static ObjectNode importRequest(String ca, String certificate) {
        return arn(ca).put("Certificate",
                Base64.getEncoder().encodeToString(certificate.getBytes(StandardCharsets.US_ASCII)));
    }

    private static ObjectNode arn(String ca) {
        return MAPPER.createObjectNode().put("CertificateAuthorityArn", ca);
    }

    private static void error(String code, Runnable operation) {
        assertEquals(code, assertThrows(AwsException.class, operation::run).getErrorCode());
    }

    private static final class AdjustableClock extends Clock {
        private Instant now = Instant.parse("2026-11-13T12:00:00Z");

        private void advance(long seconds) {
            now = now.plus(seconds, ChronoUnit.SECONDS);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
