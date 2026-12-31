package io.floci.aws.services.acm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.acm.model.AmazonN2;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.CertificateType;
import io.floci.aws.services.acm.model.CertificateUsage;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.HttpRedirect;
import io.floci.aws.services.acm.model.IdempotencyTokenEntry;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ListResult;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.acm.model.RevocationReason;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * ACM (AWS Certificate Manager) service implementation for the local emulator.
 *
 * <p>Provides X.509 certificate management operations compatible with the AWS ACM API,
 * including certificate request, import, export, and lifecycle management.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/Welcome.html">AWS ACM API Reference</a>
 */
@ApplicationScoped
public class AcmService implements ResourceProvider, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(AcmService.class);
    private static final int MAX_TAGS = 50;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;
    private static final int MAX_SANS = 100;
    private static final int MAX_DOMAIN_LENGTH = 253;
    /** DomainNameString in the ACM model: an optional leading wildcard label, then at least two labels. */
    private static final Pattern DOMAIN_NAME = Pattern.compile(
        "(\\*\\.)?(((?!-)[A-Za-z0-9-]{0,62}[A-Za-z0-9])\\.)+((?!-)[A-Za-z0-9-]{1,62}[A-Za-z0-9])");
    /** The Arn shape of the ACM model, which every operation taking a CertificateArn is held to. */
    private static final Pattern CERTIFICATE_ARN = Pattern.compile(
        "arn:[\\w+=/,.@-]+:acm:[\\w+=/,.@-]*:[0-9]+:[\\w+=,.@-]+(/[\\w+=,.@-]+)*"); // partition-literal[arn-regex]: ACM model Arn pattern
    /** Key algorithms real ACM accepts for RequestCertificate; the wider enum stays valid for ImportCertificate. */
    private static final Set<KeyAlgorithm> REQUESTABLE_KEY_ALGORITHMS =
        EnumSet.of(KeyAlgorithm.RSA_2048, KeyAlgorithm.EC_prime256v1, KeyAlgorithm.EC_secp384r1);
    /** Validity of a PRIVATE certificate ACM issues from a private CA: 13 months, as ACM issues them. */
    static final long PRIVATE_CERTIFICATE_VALIDITY_DAYS = 395;
    /** {@code FailureReason} of a PRIVATE certificate whose CA is not ACTIVE. */
    static final String PCA_INVALID_STATE = "PCA_INVALID_STATE";
    @Inject
    Instance<AcmCertificateReferenceProvider> referenceProviders;
    @Inject
    Instance<AcmPrivateCertificateAuthorities> privateAuthorities;
    /** The EventBridge events ACM sends (Available, Approaching Expiration, Expired); absent in unit tests. */
    @Inject
    Instance<AcmEventPublisher> events;

    /** The prefix of the tags that name a user of their certificate; empty without the setting. */
    Optional<String> inUseByTagPrefix = Optional.empty();

    private final StorageBackend<String, Certificate> store;
    private final CertificateGenerator certificateGenerator;
    private final FlociCertificateAuthority certificateAuthority;
    private final RegionResolver regionResolver;
    private final int validationWaitSeconds;
    private final Clock clock;
    private final AtomicInteger accountDaysBeforeExpiry = new AtomicInteger(45);
    /** Whether PutAccountConfiguration has set DaysBeforeExpiry; until then public certificates use 30. */
    private final AtomicBoolean accountExpiryConfigured = new AtomicBoolean(false);
    private final AtomicBoolean securityWarningLogged = new AtomicBoolean(false);
    /** Issues the pending certificates that a TLS handshake asks for, which must not do it itself; one worker each. */
    private final Executor settler = ApplicationLoaderThreads.virtual(AcmService.class, "acm-settle");
    private final Set<String> settling = ConcurrentHashMap.newKeySet();

    /**
     * Idempotency token cache using lazy expiration (1-hour TTL).
     *
     * <p>Design decision: Using ConcurrentHashMap with timestamp-based entries
     * instead of Caffeine or scheduled cleanup. This matches moto's approach
     * (see moto/acm/models.py:478-505) where expired entries are removed on
     * lookup. No background thread needed - acceptable for emulator workloads.</p>
     *
     * @see <a href="https://github.com/getmoto/moto/blob/main/moto/acm/models.py">moto ACM</a>
     */
    private final ConcurrentHashMap<String, IdempotencyTokenEntry> idempotencyTokenIndex = new ConcurrentHashMap<>();

    @Inject
    public AcmService(StorageFactory factory, CertificateGenerator certificateGenerator,
                      FlociCertificateAuthority certificateAuthority, EmulatorConfig config,
                      RegionResolver regionResolver) {
        this(factory.create("acm", "acm-certificates.json",
                new TypeReference<Map<String, Certificate>>() {}),
            certificateGenerator,
            certificateAuthority,
            regionResolver,
            config.services().acm().validationWaitSeconds());
        inUseByTagPrefix = config.services().acm().inUseByTagPrefix();
    }

    AcmService(StorageBackend<String, Certificate> store, CertificateGenerator certificateGenerator,
               FlociCertificateAuthority certificateAuthority, RegionResolver regionResolver,
               int validationWaitSeconds) {
        this(store, certificateGenerator, certificateAuthority, regionResolver, validationWaitSeconds,
                Clock.systemUTC());
    }

    AcmService(StorageBackend<String, Certificate> store, CertificateGenerator certificateGenerator,
               FlociCertificateAuthority certificateAuthority, RegionResolver regionResolver,
               int validationWaitSeconds, Clock clock) {
        this.store = store;
        this.certificateGenerator = certificateGenerator;
        this.certificateAuthority = certificateAuthority;
        this.regionResolver = regionResolver;
        this.validationWaitSeconds = validationWaitSeconds;
        this.clock = clock;
    }

    /**
     * Log security warning once on first certificate creation/import.
     * Uses AtomicBoolean to ensure thread-safe single logging.
     */
    private void logSecurityWarningOnce() {
        if (securityWarningLogged.compareAndSet(false, true)) {
            LOG.warn("SECURITY WARNING: ACM emulator stores private keys in plaintext. " +
                     "This is acceptable for local development but NOT for production use.");
        }
    }

    // ============ RequestCertificate ============

    public Certificate requestCertificate(String domainName, List<String> sans, ValidationMethod validationMethod,
                                          String idempotencyToken, KeyAlgorithm keyAlgorithm,
                                          String certAuthorityArn, CertificateOptions options,
                                          Map<String, String> tags, String region) {
        return requestCertificate(domainName, sans, validationMethod, idempotencyToken, keyAlgorithm,
            certAuthorityArn, options, tags, Map.of(), region);
    }

    /**
     * @param validationDomains the {@code ValidationDomain} of each requested {@code DomainValidationOptions}
     *                          entry, keyed by its {@code DomainName}. Domains absent from the map validate
     *                          against themselves, which is what AWS reports when the caller supplies nothing.
     */
    public Certificate requestCertificate(String domainName, List<String> sans, ValidationMethod validationMethod,
                                          String idempotencyToken, KeyAlgorithm keyAlgorithm,
                                          String certAuthorityArn, CertificateOptions options,
                                          Map<String, String> tags, Map<String, String> validationDomains,
                                          String region) {
        return requestCertificate(domainName, sans, validationMethod, idempotencyToken, keyAlgorithm,
            certAuthorityArn, options, tags, validationDomains, null, region);
    }

    /** As above, for an Amazon N2 certificate when {@code amazonN2} is not null. */
    public Certificate requestCertificate(String domainName, List<String> sans, ValidationMethod validationMethod,
                                          String idempotencyToken, KeyAlgorithm keyAlgorithm,
                                          String certAuthorityArn, CertificateOptions options,
                                          Map<String, String> tags, Map<String, String> validationDomains,
                                          AmazonN2 amazonN2, String region) {
        requireRequestableN2(amazonN2, certAuthorityArn, validationMethod);
        return requestCertificate(domainName, sans, validationMethod, idempotencyToken, keyAlgorithm,
            certAuthorityArn, options, tags, validationDomains, amazonN2, region, null);
    }

    private static void requireRequestableN2(AmazonN2 amazonN2, String certAuthorityArn,
                                             ValidationMethod validationMethod) {
        if (amazonN2 == null) {
            return;
        }
        if (certAuthorityArn != null && !certAuthorityArn.isEmpty()) {
            throw new AwsException("ValidationException",
                "RootHierarchyType and CertificateAuthorityArn can't be specified together.", 400);
        }
        if (validationMethod != ValidationMethod.DNS) {
            throw new AwsException("ValidationException",
                "A certificate with a RootHierarchyType must specify the ValidationMethod DNS.", 400);
        }
    }

    /**
     * The certificate CloudFront requests for a distribution tenant's domains: Amazon-issued, validated over HTTP
     * and managed by CloudFront ({@code ManagedBy: CLOUDFRONT}), with the private key not exportable. It is issued
     * as any Amazon-issued certificate is, at once or after the configured validation wait.
     *
     * @param transparencyLogging {@code ENABLED} or {@code DISABLED}
     */
    public Certificate requestCloudFrontManagedCertificate(String domainName, List<String> sans,
                                                           String transparencyLogging, String region) {
        return requestCertificate(domainName, sans, ValidationMethod.HTTP, null, null, null,
            new CertificateOptions(transparencyLogging, "DISABLED"), Map.of(), Map.of(), null, region, "CLOUDFRONT");
    }

    private Certificate requestCertificate(String domainName, List<String> sans, ValidationMethod validationMethod,
                                           String idempotencyToken, KeyAlgorithm keyAlgorithm,
                                           String certAuthorityArn, CertificateOptions options,
                                           Map<String, String> tags, Map<String, String> validationDomains,
                                           AmazonN2 amazonN2, String region, String managedBy) {
        logSecurityWarningOnce();
        validateDomainName(domainName);
        validateSans(sans);
        Map<String, String> requestedValidationDomains = indexValidationDomains(validationDomains, domainName, sans);
        if (tags != null) {
            validateTags(tags);
        }

        KeyAlgorithm alg = keyAlgorithm != null ? keyAlgorithm : KeyAlgorithm.RSA_2048;
        validateRequestableKeyAlgorithm(alg, region);

        // Check idempotency with parameter validation
        if (idempotencyToken != null && !idempotencyToken.isEmpty()) {
            int requestHash = computeRequestHash(domainName, sans, alg, amazonN2);
            Optional<Certificate> existing = findByIdempotencyToken(idempotencyToken, region, requestHash);
            if (existing.isPresent()) {
                return existing.get();
            }
        }

        String certId = UUID.randomUUID().toString();
        String arn = buildCertificateArn(region, certId);

        // Determine certificate type and initial status
        CertificateType type;
        CertificateStatus status;
        Optional<AcmPrivateCertificateAuthorities.PrivateCertificateAuthority> authority = Optional.empty();
        if (certAuthorityArn != null && !certAuthorityArn.isEmpty()) {
            type = CertificateType.PRIVATE;
            authority = privateAuthority(certAuthorityArn, region);
            // A private CA that exists but is not ACTIVE cannot sign: ACM fails the certificate.
            status = authority.isPresent() && !authority.get().active()
                ? CertificateStatus.FAILED : CertificateStatus.ISSUED;
        } else {
            type = CertificateType.AMAZON_ISSUED;
            // AWS leaves a public certificate PENDING_VALIDATION until its domains are validated. Only
            // an explicit wait of 0 issues at once; a negative wait never issues without a validation.
            status = validationWaitSeconds == 0 ? CertificateStatus.ISSUED : CertificateStatus.PENDING_VALIDATION;
        }

        ValidationMethod method = validationMethod != null ? validationMethod : ValidationMethod.DNS;

        // A server leaf signed by the private CA the request names when AWS Private CA holds it, else by
        // the local CA, so Certificate plus CertificateChain from GetCertificate validate the way an ACM
        // certificate and its chain do on AWS. A FAILED certificate has no material, and a pending one has
        // signed nothing yet: it is issued when it leaves PENDING_VALIDATION.
        CertificateGenerator.GeneratedCertificate generated = null;
        String chainPem = certificateAuthority.caPem();
        if (authority.isPresent() && authority.get().active()) {
            generated = certificateGenerator.generateIssuedCertificate(domainName, sans, alg, null,
                authority.get().issuer(), CertificateGenerator.LeafUsage.SERVER, privateNotAfter(authority.get()));
            chainPem = authority.get().chainPem();
        } else if (status == CertificateStatus.ISSUED) {
            generated = issueLocally(domainName, sans, alg, amazonN2);
        }

        Instant now = clock.instant();

        Certificate cert = new Certificate();
        cert.setArn(arn);
        cert.setDomainName(domainName);

        // Use LinkedHashSet for O(1) deduplication while preserving insertion order
        LinkedHashSet<String> allSans = new LinkedHashSet<>();
        allSans.add(domainName);
        if (sans != null) {
            allSans.addAll(sans);
        }
        cert.setSubjectAlternativeNames(new ArrayList<>(allSans));

        cert.setStatus(status);
        cert.setType(type);
        cert.setValidationMethod(method);
        cert.setManagedBy(managedBy);
        cert.setAmazonN2(amazonN2);
        cert.setCreatedAt(now);
        cert.setIssuedAt(status == CertificateStatus.ISSUED ? now : null);
        if (generated != null) {
            applyIssuedMaterial(cert, alg, generated, chainPem);
        } else {
            cert.setKeyAlgorithm(alg);
            if (status == CertificateStatus.FAILED) {
                cert.setFailureReason(PCA_INVALID_STATE);
            }
        }
        cert.setCertOptions(options != null ? options : CertificateOptions.defaultOptions());
        cert.setCertAuthorityArn(certAuthorityArn);
        cert.setManagedPrivateAuthority(authority.isPresent());
        cert.setIdempotencyToken(idempotencyToken);
        cert.setTags(tags != null ? new HashMap<>(tags) : new HashMap<>());

        List<DomainValidation> validations = new ArrayList<>();
        for (String san : allSans) {
            validations.add(generateDomainValidation(san, requestedValidationDomains.get(san.toLowerCase(Locale.ROOT)),
                method, status, region));
        }
        cert.setDomainValidationOptions(validations);

        String storageKey = regionKey(region, certId);
        store.put(storageKey, cert);

        // Index idempotency token for fast lookups with TTL
        if (idempotencyToken != null && !idempotencyToken.isEmpty()) {
            int requestHash = computeRequestHash(domainName, sans, alg, amazonN2);
            idempotencyTokenIndex.put(region + "::" + idempotencyToken,
                IdempotencyTokenEntry.create(arn, requestHash, now));
        }

        LOG.infov("Created certificate: {0} in region {1}", arn, region);
        if (status == CertificateStatus.ISSUED) {
            announce(cert, AcmEventPublisher.Action.ISSUANCE);
        }
        return cert;
    }

    // ============ DescribeCertificate ============

    public synchronized Certificate describeCertificate(String certificateArn, String region) {
        return expireWhenDue(getCertificateByArn(certificateArn, region), region);
    }

    /** Only an issued certificate expires: a revoked one stays revoked past its end date. */
    private synchronized Certificate expireWhenDue(Certificate cert, String region) {
        String storageKey = regionKey(region, cert.extractCertificateId());
        // A certificate a listing scanned may have been deleted since, and must not be written back.
        if (cert.isExpired(clock.instant()) && cert.getStatus() == CertificateStatus.ISSUED
                && store.get(storageKey).isPresent()) {
            cert.setStatus(CertificateStatus.EXPIRED);
            store.put(storageKey, cert);
        }
        return cert;
    }

    /** A scanned certificate as a describe reports it, in one step so no replacement comes between. */
    private synchronized Certificate described(Certificate scanned, String region) {
        return expireWhenDue(settleValidation(scanned, region), region);
    }

    /** The certificates of {@code region}, each in the status a describe reports. */
    List<Certificate> regionCertificates(String region) {
        return store.scan(k -> true).stream()
            .filter(c -> AwsArnUtils.isArnFor(c.getArn(), "acm")
                && region.equals(AwsArnUtils.parse(c.getArn()).region()))
            .map(c -> described(c, region))
            .toList();
    }

    // ============ GetCertificate ============

    public Certificate getCertificate(String certificateArn, String region) {
        return getCertificateByArn(certificateArn, region);
    }

    /**
     * The certificate as it is stored now if it is issued, for a TLS handshake. That runs on an event loop, whose other
     * connections would stop with it, so this never enters the monitor: a load balancer holds it while its listeners
     * start ({@link #supplyWithCertificatesHeld}). A pending certificate whose validation wait has passed is issued by
     * a worker, for the handshakes that follow.
     */
    public Optional<Certificate> issuedCertificateWithoutWaiting(String certificateArn, String region) {
        String storageKey = regionKey(region, Certificate.idFromArn(certificateArn));
        Optional<Certificate> stored = store.get(storageKey).filter(found -> certificateArn.equals(found.getArn()));
        if (stored.filter(this::validationWaitHasPassed).isPresent() && settling.add(certificateArn)) {
            String account = regionResolver.getAccountId();
            settler.execute(() -> {
                try {
                    RequestScopes.runAs(account, region, () -> getCertificateByArn(certificateArn, region));
                } catch (RuntimeException failure) {
                    LOG.warnv("Could not issue certificate {0}: {1}", certificateArn, failure.getMessage());
                } finally {
                    settling.remove(certificateArn);
                }
            });
        }
        return stored.filter(found -> found.getStatus() == CertificateStatus.ISSUED);
    }

    // ============ ListCertificates ============

    /**
     * Lists certificates with cursor-based pagination.
     *
     * @param statuses Filter by certificate status (null or empty for all)
     * @param keyTypes Filter by key algorithm (null or empty for all)
     * @param region AWS region
     * @param maxItems Maximum items per page (default 100)
     * @param nextToken Cursor for next page (null for first page)
     * @return ListResult containing certificates and optional nextToken
     */
    public ListResult listCertificates(List<CertificateStatus> statuses, List<KeyAlgorithm> keyTypes,
                                       String region, int maxItems, String nextToken) {
        int limit = maxItems > 0 ? Math.min(maxItems, 1000) : 100;
        return searchCertificates(c -> (statuses == null || statuses.isEmpty() || statuses.contains(c.getStatus()))
            && (keyTypes == null || keyTypes.isEmpty() || keyTypes.contains(c.getKeyAlgorithm())),
            region, limit, nextToken, false, false);
    }

    /**
     * One cursor-paginated page of matching certificates, in ARN order or, when {@code byCreatedAt},
     * in creation order (ARN breaking ties), reversed when {@code descending}.
     */
    public ListResult searchCertificates(Predicate<Certificate> filter, String region, int limit,
                                         String nextToken, boolean descending, boolean byCreatedAt) {
        Cursor cursor = decodeToken(nextToken);
        Comparator<Certificate> order = byCreatedAt
            ? Comparator.comparing(Certificate::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Certificate::getArn)
            : Comparator.comparing(Certificate::getArn);
        if (descending) {
            order = order.reversed();
        }

        List<Certificate> allCerts = regionCertificates(region).stream()
            .filter(filter)
            .sorted(order)
            .collect(Collectors.toList());

        // The page starts at the first certificate that sorts after the cursor, so a certificate
        // deleted between pages does not break the resume.
        int startIndex = allCerts.size();
        if (cursor == null) {
            startIndex = 0;
        } else {
            Certificate last = new Certificate();
            last.setArn(cursor.arn());
            last.setCreatedAt(cursor.createdAt());
            for (int i = 0; i < allCerts.size(); i++) {
                if (order.compare(allCerts.get(i), last) > 0) {
                    startIndex = i;
                    break;
                }
            }
        }

        List<Certificate> page = allCerts.stream()
            .skip(startIndex)
            .limit(limit)
            .collect(Collectors.toList());

        String newNextToken = null;
        if (startIndex + limit < allCerts.size() && !page.isEmpty()) {
            newNextToken = encodeToken(page.get(page.size() - 1));
        }

        return new ListResult(page, newNextToken);
    }

    private record Cursor(String arn, Instant createdAt) {}

    /** Encodes a pagination cursor as Base64 JSON. */
    private String encodeToken(Certificate last) {
        String json = "{\"lastArn\":\"" + last.getArn() + "\"";
        if (last.getCreatedAt() != null) {
            json += ",\"lastCreatedAt\":\"" + last.getCreatedAt() + "\"";
        }
        return Base64.getEncoder().encodeToString((json + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** Decodes a pagination cursor from Base64 JSON. */
    private Cursor decodeToken(String token) {
        if (token == null || token.isEmpty()) return null;
        try {
            String json = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
            int start = json.indexOf("\"lastArn\":\"") + 11;
            String arn = json.substring(start, json.indexOf("\"", start));
            int at = json.indexOf("\"lastCreatedAt\":");
            Instant createdAt = null;
            if (at >= 0) {
                int from = at + 17;
                createdAt = Instant.parse(json.substring(from, json.indexOf("\"", from)));
            }
            return new Cursor(arn, createdAt);
        } catch (Exception e) {
            throw new AwsException("InvalidNextTokenException", "Invalid pagination token", 400);
        }
    }

    // ============ DeleteCertificate ============

    public synchronized void deleteCertificate(String certificateArn, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);

        List<String> consumers = certificateInUseBy(certificateArn, region);
        if (!consumers.isEmpty()) {
            throw new AwsException("ResourceInUseException",
                "Certificate " + certificateArn + " is in use by: " + String.join(", ", consumers), 400);
        }

        String storageKey = regionKey(region, cert.extractCertificateId());
        store.delete(storageKey);
        LOG.infov("Deleted certificate: {0}", certificateArn);
    }

    // ============ InUseBy ============

    /**
     * Records {@code consumerArn} as a user of the certificate, so DeleteCertificate refuses with
     * ResourceInUseException until it is released. Registering the same consumer twice is a no-op.
     */
    public synchronized void addInUseBy(String certificateArn, String consumerArn, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        if (!cert.getInUseBy().contains(consumerArn)) {
            cert.getInUseBy().add(consumerArn);
            store.put(regionKey(region, cert.extractCertificateId()), cert);
        }
    }

    /** Releases {@code consumerArn}. A certificate that no longer exists has nothing to release. */
    public synchronized void removeInUseBy(String certificateArn, String consumerArn, String region) {
        Certificate cert;
        try {
            cert = getCertificateByArn(certificateArn, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Certificate {0} is gone, nothing to release for {1}", certificateArn, consumerArn);
            return;
        }
        if (cert.getInUseBy().remove(consumerArn)) {
            store.put(regionKey(region, cert.extractCertificateId()), cert);
        }
    }

    /** The same bounded guard protects certificate deletion, reimport and reference publication. */
    public synchronized <T> T supplyWithCertificatesHeld(Supplier<T> action) {
        return action.get();
    }

    /** Detached union of persisted consumers and live references; computed uses are never stored. */
    public synchronized List<String> certificateInUseBy(String certificateArn, String region) {
        return certificateInUseBy(getCertificateByArn(certificateArn, region));
    }

    /** A captured list row remains serializable if it is deleted before response encoding. */
    public synchronized List<String> certificateInUseBy(Certificate certificate) {
        return certificateInUseBy(List.of(certificate)).get(certificate.getArn());
    }

    /** One detached live-reference snapshot for a captured response page, including deleted rows. */
    public synchronized Map<String, List<String>> certificateInUseBy(List<Certificate> certificates) {
        Map<String, Set<String>> consumersByArn = new LinkedHashMap<>();
        for (Certificate certificate : certificates) {
            Set<String> consumers = consumersByArn.computeIfAbsent(certificate.getArn(), key -> new LinkedHashSet<>());
            if (certificate.getInUseBy() != null) {
                consumers.addAll(certificate.getInUseBy());
            }
        }
        if (!consumersByArn.isEmpty() && referenceProviders != null) {
            for (AcmCertificateReferenceProvider provider : referenceProviders) {
                for (AcmCertificateReferenceProvider.CertificateReference reference : provider.acmCertificateReferences()) {
                    Set<String> consumers = consumersByArn.get(reference.certificateArn());
                    if (consumers != null) {
                        consumers.add(reference.resourceArn());
                    }
                }
            }
        }
        for (Certificate certificate : certificates) {
            consumersByArn.get(certificate.getArn()).addAll(new TreeMap<>(tags(certificate, true)).values());
        }
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        consumersByArn.forEach((arn, consumers) -> snapshot.put(arn, List.copyOf(consumers)));
        return Map.copyOf(snapshot);
    }

    /** The certificate's tags that name a user of it ({@code in-use-by-tag-prefix}), or all others, which are its own. */
    private Map<String, String> tags(Certificate certificate, boolean users) {
        Map<String, String> found = new HashMap<>();
        if (certificate.getTags() != null) {
            certificate.getTags().forEach((key, value) -> {
                if (inUseByTagPrefix.filter(key::startsWith).isPresent() == users) {
                    found.put(key, value);
                }
            });
        }
        return found;
    }

    // ============ ImportCertificate ============

    public Certificate importCertificate(String certificatePem, String privateKeyPem, String chainPem,
                                          String existingArn, Map<String, String> tags, String region) {
        logSecurityWarningOnce();
        // Parse and validate certificate
        X509Certificate x509Cert;
        try {
            x509Cert = Pem.parseCertificate(certificatePem);
            certificateGenerator.validateCertificate(x509Cert);
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Invalid certificate: " + e.getMessage(), 400);
        }

        // Parse and validate private key
        try {
            if (!Pem.isPair(Pem.parsePrivateKey(privateKeyPem), x509Cert.getPublicKey())) {
                throw new IllegalArgumentException("The private key does not match the certificate");
            }
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Invalid private key: " + e.getMessage(), 400);
        }

        if (tags != null) {
            validateTags(tags);
        }

        Certificate cert;
        synchronized (this) {
            Certificate existing = existingArn != null && !existingArn.isEmpty()
                    ? getCertificateByArn(existingArn, region) : null;
            String certId = existing == null ? UUID.randomUUID().toString() : existing.extractCertificateId();
            String arn = existing == null ? buildCertificateArn(region, certId) : existingArn;

            Instant now = clock.instant();
            KeyAlgorithm keyAlg = certificateGenerator.detectKeyAlgorithm(x509Cert.getPublicKey());

            cert = new Certificate();
            cert.setArn(arn);
            cert.setDomainName(extractCommonName(x509Cert));
            cert.setStatus(CertificateStatus.ISSUED);
            cert.setType(CertificateType.IMPORTED);
            cert.setCreatedAt(existingArn == null ? now : null);
            cert.setImportedAt(now);
            cert.setIssuedAt(now);
            cert.setNotBefore(x509Cert.getNotBefore().toInstant());
            cert.setNotAfter(x509Cert.getNotAfter().toInstant());
            cert.setSerial(CertificateGenerator.colonHex(x509Cert.getSerialNumber()));
            cert.setSubject(x509Cert.getSubjectX500Principal().getName());
            cert.setIssuer(x509Cert.getIssuerX500Principal().getName());
            cert.setKeyAlgorithm(keyAlg);
            cert.setSignatureAlgorithm(x509Cert.getSigAlgName().toUpperCase(Locale.ROOT));
            cert.setCertificateBody(certificatePem);
            cert.setPrivateKey(privateKeyPem);
            cert.setCertificateChain(chainPem);
            if (existing != null && existing.getTags() != null) {
                // A reimport cannot set tags: the certificate keeps the ones it has.
                cert.setTags(new HashMap<>(existing.getTags()));
            } else {
                cert.setTags(tags != null ? new HashMap<>(tags) : new HashMap<>());
            }

            String storageKey = regionKey(region, certId);
            if (existing != null && existing.getInUseBy() != null) {
                cert.setInUseBy(new ArrayList<>(existing.getInUseBy()));
            }
            store.put(storageKey, cert);
        }
        if (existingArn != null && !existingArn.isEmpty()) {
            notifyCertificateReimported(cert.getArn(), region);
        }
        announce(cert, existingArn != null && !existingArn.isEmpty()
                ? AcmEventPublisher.Action.REIMPORT : AcmEventPublisher.Action.IMPORT);
        LOG.infov("Imported certificate: {0}", cert.getArn());
        return cert;
    }

    // ============ ExportCertificate ============

    public Certificate exportCertificate(String certificateArn, String passphraseBase64, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);

        // An ACM certificate that is not issued has no key pair to export yet.
        if (cert.getStatus() != CertificateStatus.ISSUED) {
            throw new AwsException("ResourceNotFoundException",
                "Could not find an issued certificate " + certificateArn, 400);
        }
        if (!cert.canExport()) {
            throw new AwsException("ValidationException",
                "Certificate is not PRIVATE type and Export is not ENABLED", 400);
        }
        if (cert.getCertificateBody() == null) {
            throw notIssued(cert);
        }

        String passphrase;
        try {
            passphrase = new String(Base64.getDecoder().decode(passphraseBase64));
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Invalid passphrase encoding", 400);
        }

        if (passphrase.length() < 4) {
            throw new AwsException("ValidationException", "Passphrase must be at least 4 characters", 400);
        }

        // Encrypt the private key
        String encryptedKey = certificateGenerator.encryptPrivateKey(cert.getPrivateKey(), passphrase);

        // Return certificate with encrypted private key
        Certificate exportCert = new Certificate();
        exportCert.setCertificateBody(cert.getCertificateBody());
        exportCert.setCertificateChain(cert.getCertificateChain());
        exportCert.setPrivateKey(encryptedKey);
        markExported(cert, region);
        return exportCert;
    }

    /** Marks the certificate {@code exported} was read from, unless a renewal or reimport replaced it meanwhile. */
    private synchronized void markExported(Certificate exported, String region) {
        String storageKey = regionKey(region, exported.extractCertificateId());
        store.get(storageKey)
            .filter(current -> !current.isExported()
                && exported.getCertificateBody().equals(current.getCertificateBody()))
            .ifPresent(current -> {
                current.setExported(true);
                store.put(storageKey, current);
            });
    }

    // ============ Tagging Operations ============

    public synchronized void addTagsToCertificate(String certificateArn, Map<String, String> tags, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        validateTags(tags);

        Map<String, String> currentTags = cert.getTags() != null ? new HashMap<>(cert.getTags()) : new HashMap<>();
        currentTags.putAll(tags);

        if (SystemTags.counted(currentTags) > MAX_TAGS) {
            throw new AwsException("TooManyTagsException",
                "Certificate cannot have more than " + MAX_TAGS + " tags", 400);
        }

        Map<String, String> previous = cert.getTags();
        cert.setTags(currentTags);
        TagCommits.put(store, regionKey(region, cert.extractCertificateId()), cert, previous, cert::setTags);
    }

    public Map<String, String> listTagsForCertificate(String certificateArn, String region) {
        return tags(getCertificateByArn(certificateArn, region), false);
    }

    public synchronized void removeTagsFromCertificate(String certificateArn, List<Map<String, String>> tagSpecs, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        Map<String, String> currentTags = cert.getTags() != null ? new HashMap<>(cert.getTags()) : new HashMap<>();

        for (Map<String, String> spec : tagSpecs) {
            String key = spec.get("Key");
            String value = spec.get("Value");
            if (key != null) {
                if (value == null) {
                    // Remove by key only
                    currentTags.remove(key);
                } else {
                    // Remove only if value matches
                    if (value.equals(currentTags.get(key))) {
                        currentTags.remove(key);
                    }
                }
            }
        }

        Map<String, String> previous = cert.getTags();
        cert.setTags(currentTags);
        TagCommits.put(store, regionKey(region, cert.extractCertificateId()), cert, previous, cert::setTags);
    }

    @Override
    public String namespace() {
        return "acm";
    }

    /** A request names a certificate by its ARN, whose id ACM minted, so there is nothing to find by name. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the certificate whose ARN is {@code arn}, read in place under its key in the Region the ARN names,
     * in the request's account, where the handlers read: an ARN of another account names none. Tagging stores a new
     * map under the service's lock, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        return new LinkedHashMap<>(heldCertificate(arn).map(Certificate::getTags).orElse(Map.of()));
    }

    /**
     * What {@code DescribeCertificate} answers as the {@code CertificateKeyPairOrigin} of the certificate whose ARN is
     * {@code arn}; empty for another member, and where the request's account has no such certificate.
     */
    @Override
    public Optional<String> recorded(String arn, String member) {
        return "CertificateKeyPairOrigin".equals(member) ? heldCertificate(arn).map(Certificate::keyPairOrigin)
                : Optional.empty();
    }

    /** The certificate {@code arn} names, as it is stored in the request's account. */
    private Optional<Certificate> heldCertificate(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "acm")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.resource().startsWith(AcmResourceType.CERTIFICATE.prefix())) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(store, parsed.accountId(),
                        regionKey(parsed.region(), Certificate.idFromArn(arn)))
                .filter(cert -> arn.equals(cert.getArn()));
    }

    // ============ Account Configuration ============

    public int getAccountDaysBeforeExpiry() {
        return accountDaysBeforeExpiry.get();
    }

    public void putAccountConfiguration(int daysBeforeExpiry, String idempotencyToken) {
        if (daysBeforeExpiry < 1 || daysBeforeExpiry > 90) {
            throw new AwsException("ValidationException",
                "DaysBeforeExpiry must be between 1 and 90", 400);
        }
        this.accountDaysBeforeExpiry.set(daysBeforeExpiry);
        this.accountExpiryConfigured.set(true);
    }

    /**
     * Days before expiry that ACM starts its daily "Approaching Expiration" events for a certificate of
     * {@code type}: 45 for private and imported certificates and 30 for public ones, unless
     * PutAccountConfiguration has set DaysBeforeExpiry.
     */
    int expiryNoticeDays(CertificateType type) {
        if (accountExpiryConfigured.get()) {
            return accountDaysBeforeExpiry.get();
        }
        return type == CertificateType.AMAZON_ISSUED ? 30 : 45;
    }

    /** One stored certificate with the account and Region that hold it. */
    public record StoredCertificate(String accountId, String region, Certificate certificate) {}

    /** Every stored certificate of every account, for the expiry sweep (it has no request to scope it). */
    public List<StoredCertificate> listAllCertificates() {
        List<StoredCertificate> all = new ArrayList<>();
        if (store instanceof AccountAwareStorageBackend<Certificate> aware) {
            for (AccountAwareStorageBackend.AccountEntry<Certificate> entry
                    : aware.scanAllAccountEntries(k -> k.contains("::"))) {
                all.add(new StoredCertificate(entry.accountId(),
                        entry.key().substring(0, entry.key().indexOf("::")), entry.value()));
            }
            return all;
        }
        for (String key : store.keys()) {
            int separator = key.indexOf("::");
            if (separator > 0) {
                store.get(key).ifPresent(cert -> all.add(new StoredCertificate(
                        AwsArnUtils.parse(cert.getArn()).accountId(), key.substring(0, separator), cert)));
            }
        }
        return all;
    }

    private void announce(Certificate cert, AcmEventPublisher.Action action) {
        if (events != null && events.isResolvable()) {
            // InUse as DescribeCertificate's InUseBy reports it: recorded consumers and live references.
            events.get().available(cert, action, clock.instant(), !certificateInUseBy(cert).isEmpty());
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Certificate cert : store.scan(k -> true)) {
            String arn = cert.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "acm:certificate", "acm",
                    parsed.region(), parsed.accountId(),
                    cert.getCreatedAt() != null ? cert.getCreatedAt() : clock.instant(),
                    tags(cert, false)));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("acm:certificate", "acm", true));
    }

    public synchronized Certificate revokeCertificate(String certificateArn, RevocationReason reason, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        if (cert.getType() == CertificateType.IMPORTED) {
            throw new AwsException("ValidationException",
                "Certificate " + certificateArn + " is not a public certificate.", 400);
        }
        boolean exportEnabled = cert.getCertOptions() != null && "ENABLED".equals(cert.getCertOptions().export());
        if (!exportEnabled) {
            throw new AwsException("ValidationException",
                "Export not allowed for certificate " + certificateArn, 400);
        }
        if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION) {
            // Only a certificate that has been exported can be revoked, and a pending one has no key to export.
            throw new AwsException("ValidationException", "Certificate " + certificateArn
                + " has not been exported; only a certificate that has been exported can be revoked", 400);
        }
        if (!certificateInUseBy(cert).isEmpty()) {
            throw new AwsException("ResourceInUseException",
                    "Certificate " + certificateArn + " is in use by another service.", 400);
        }
        cert.setStatus(CertificateStatus.REVOKED);
        cert.setRevokedAt(clock.instant());
        store.put(regionKey(region, cert.extractCertificateId()), cert);
        return cert;
    }

    public Certificate renewCertificate(String certificateArn, String region) {
        Certificate renewed;
        synchronized (this) {
            Certificate cert = getCertificateByArn(certificateArn, region);
            if (cert.getStatus() != CertificateStatus.ISSUED) {
                throw new AwsException("ResourceNotFoundException",
                    "Could not find an issued certificate " + certificateArn, 400);
            }
            if (cert.getType() != CertificateType.PRIVATE) {
                throw new AwsException("InvalidArnException", "Certificate is not a private issued certificate", 400);
            }
            // A renewed private certificate is new material under the same ARN: a fresh key pair of the
            // same algorithm, stored as a new record so a concurrent export never pairs old and new material.
            KeyAlgorithm alg = cert.getKeyAlgorithm() != null ? cert.getKeyAlgorithm() : KeyAlgorithm.RSA_2048;
            List<String> sans = new ArrayList<>();
            if (cert.getSubjectAlternativeNames() != null) {
                for (String san : cert.getSubjectAlternativeNames()) {
                    if (!san.equals(cert.getDomainName())) {
                        sans.add(san);
                    }
                }
            }
            Optional<AcmPrivateCertificateAuthorities.PrivateCertificateAuthority> authority =
                privateAuthority(cert.getCertAuthorityArn(), region);
            if (authority.isPresent() && !authority.get().active()) {
                // The CA that issued it can no longer sign: the certificate stays as it is, and no error is returned.
                LOG.infov("Certificate {0} not renewed: its private CA is not ACTIVE", certificateArn);
                return cert;
            }
            if (authority.isEmpty()
                    && (cert.isManagedPrivateAuthority()
                        || !certificateAuthority.isIssuedByUs(Pem.parseCertificate(cert.getCertificateBody())))) {
                cert.setRenewalStatus("FAILED");
                cert.setRenewalUpdatedAt(clock.instant());
                store.put(regionKey(region, cert.extractCertificateId()), cert);
                LOG.infov("Certificate {0} not renewed: its original private CA is unavailable", certificateArn);
                return cert;
            }
            CertificateGenerator.GeneratedCertificate generated = authority.isPresent()
                ? certificateGenerator.generateIssuedCertificate(cert.getDomainName(), sans, alg, null,
                    authority.get().issuer(), CertificateGenerator.LeafUsage.SERVER, privateNotAfter(authority.get()))
                : certificateAuthority.issueServerCertificate(cert.getDomainName(), sans, alg.toCore(), null);
            String chainPem = authority.isPresent() ? authority.get().chainPem() : certificateAuthority.caPem();

            renewed = new Certificate();
            renewed.setArn(cert.getArn());
            renewed.setDomainName(cert.getDomainName());
            renewed.setSubjectAlternativeNames(cert.getSubjectAlternativeNames());
            renewed.setStatus(cert.getStatus());
            renewed.setType(cert.getType());
            renewed.setValidationMethod(cert.getValidationMethod());
            renewed.setCreatedAt(cert.getCreatedAt());
            renewed.setImportedAt(cert.getImportedAt());
            renewed.setIssuedAt(clock.instant());
            applyIssuedMaterial(renewed, alg, generated, chainPem);
            renewed.setCertOptions(cert.getCertOptions());
            renewed.setCertAuthorityArn(cert.getCertAuthorityArn());
            renewed.setManagedPrivateAuthority(cert.isManagedPrivateAuthority() || authority.isPresent());
            renewed.setIdempotencyToken(cert.getIdempotencyToken());
            renewed.setTags(cert.getTags() != null ? new HashMap<>(cert.getTags()) : new HashMap<>());
            renewed.setInUseBy(cert.getInUseBy() != null ? new ArrayList<>(cert.getInUseBy()) : new ArrayList<>());
            renewed.setDomainValidationOptions(cert.getDomainValidationOptions() != null
                ? new ArrayList<>(cert.getDomainValidationOptions()) : new ArrayList<>());
            renewed.setExported(cert.isExported());
            renewed.setRenewalStatus("SUCCESS");
            renewed.setRenewalUpdatedAt(clock.instant());
            store.put(regionKey(region, cert.extractCertificateId()), renewed);
        }
        notifyCertificateReimported(renewed.getArn(), region);
        announce(renewed, AcmEventPublisher.Action.RENEWAL);
        LOG.infov("Renewed certificate: {0}", renewed.getArn());
        return renewed;
    }

    /** The validity, identity and key material of an issued leaf, and the chain of the CA that signed it. */
    private void applyIssuedMaterial(Certificate cert, KeyAlgorithm alg,
                                     CertificateGenerator.GeneratedCertificate generated, String chainPem) {
        cert.setNotBefore(generated.notBefore());
        cert.setNotAfter(generated.notAfter());
        cert.setSerial(generated.serial());
        cert.setSubject(generated.subject());
        cert.setIssuer(generated.issuer());
        cert.setKeyAlgorithm(alg);
        cert.setSignatureAlgorithm(generated.signatureAlgorithm());
        cert.setCertificateBody(generated.certificatePem());
        cert.setPrivateKey(generated.privateKeyPem());
        cert.setCertificateChain(chainPem);
    }

    /**
     * A certificate with no body to return: one that ACM failed to issue. Floci answers
     * {@code RequestInProgressException}, the modeled error {@code GetCertificate} and {@code ExportCertificate}
     * document for a certificate that has no body yet; the public docs do not name the error for a failed one.
     */
    static AwsException notIssued(Certificate cert) {
        return new AwsException("RequestInProgressException",
            "Certificate " + cert.getArn() + " is " + cert.getStatus().name() + " and has no certificate body.", 400);
    }

    /** 395 days from now, as ACM issues private certificates, but never past the signing CA's own certificate. */
    private Instant privateNotAfter(AcmPrivateCertificateAuthorities.PrivateCertificateAuthority authority) {
        Instant end = clock.instant().plus(PRIVATE_CERTIFICATE_VALIDITY_DAYS, ChronoUnit.DAYS);
        Instant caEnd = authority.issuer().certificate().getNotAfter().toInstant();
        return end.isAfter(caEnd) ? caEnd : end;
    }

    /**
     * The private CA {@code certificateAuthorityArn} names, when AWS Private CA holds one of that ARN in the
     * caller's account and the Region. Empty otherwise, which keeps the local CA as the signer.
     */
    private Optional<AcmPrivateCertificateAuthorities.PrivateCertificateAuthority> privateAuthority(
            String certificateAuthorityArn, String region) {
        if (certificateAuthorityArn == null || certificateAuthorityArn.isEmpty()
                || privateAuthorities == null || !privateAuthorities.isResolvable()) {
            return Optional.empty();
        }
        return privateAuthorities.get().find(certificateAuthorityArn, region);
    }

    /** A consumer may acquire IAM before ACM; never invoke it while holding this guard. */
    private void notifyCertificateReimported(String certificateArn, String region) {
        if (referenceProviders == null) {
            return;
        }
        for (AcmCertificateReferenceProvider provider : referenceProviders) {
            try {
                provider.certificateReimported(certificateArn, region);
            } catch (RuntimeException failure) {
                LOG.warnv("ACM consumer refresh failed for {0} ({1}: {2}); an identical update can retry",
                        certificateArn, failure.getClass().getSimpleName(), failure.getMessage());
            }
        }
    }

    public void updateCertificateOptions(String certificateArn, CertificateOptions options, String region) {
        updateCertificateOptions(certificateArn, options, false, region);
    }

    /**
     * @param validationMethodRequested whether the request carried {@code Options.ValidationMethod}, which
     *                                  this emulator does not apply but AWS refuses before issuance
     */
    public synchronized void updateCertificateOptions(String certificateArn, CertificateOptions options,
                                                      boolean validationMethodRequested, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        CertificateOptions current = cert.getCertOptions() != null
            ? cert.getCertOptions() : CertificateOptions.defaultOptions();
        if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION) {
            // Export is fixed when the certificate is requested, so a different value is refused first.
            if (options.export() != null && !options.export().equals(current.export())) {
                throw new AwsException("ValidationException", "Export option for certificates cannot be updated", 400);
            }
            if (validationMethodRequested) {
                throw new AwsException("ValidationException", "Certificate is not issued", 400);
            }
            throw new AwsException("InvalidStateException", "The selected certificate is not Issued and/or Valid.", 400);
        }
        // "You cannot update the value of Export after the certificate is created" (CertificateOptions in the
        // model), which also keeps a CloudFront-managed certificate's private key where CloudFront holds it.
        if (options.export() != null && !options.export().equals(current.export())) {
            throw new AwsException("ValidationException", "Export option for certificates cannot be updated", 400);
        }
        cert.setCertOptions(new CertificateOptions(
            options.certificateTransparencyLoggingPreference() != null
                ? options.certificateTransparencyLoggingPreference()
                : current.certificateTransparencyLoggingPreference(),
            options.export() != null ? options.export() : current.export()));
        store.put(regionKey(region, cert.extractCertificateId()), cert);
    }

    // ============ Helper Methods ============

    private synchronized Certificate getCertificateByArn(String arn, String region) {
        if (arn == null || arn.length() < 20 || arn.length() > 2048 || !CERTIFICATE_ARN.matcher(arn).matches()) {
            throw patternViolation("certificateArn", CERTIFICATE_ARN);
        }
        String certId = Certificate.idFromArn(arn);
        String storageKey = regionKey(region, certId);

        Certificate cert = store.get(storageKey).orElseThrow(() ->
            new AwsException("ResourceNotFoundException", "Could not find certificate " + arn + ".", 400));
        return settleValidation(cert, region);
    }

    /**
     * Brings a stored certificate in line on read. A PENDING_VALIDATION certificate whose configured
     * validation wait has passed is issued, since nothing else moves it along; and a certificate
     * that has been issued (status ISSUED, or IssuedAt set on one revoked or expired since) reports
     * SUCCESS for every domain, which also repairs records stored by earlier releases as ISSUED
     * with pending entries. A certificate revoked before it was ever issued keeps its pending
     * entries. Changes are stored, which is what a client polling ACM observes.
     */
    private synchronized Certificate settleValidation(Certificate cert, String region) {
        // A list scan may have captured a row before reimport or deletion acquired this guard.
        Certificate current = store.get(regionKey(region, cert.extractCertificateId())).orElse(null);
        if (current == null) {
            return cert;
        }
        cert = current;
        boolean changed = false;
        if (validationWaitHasPassed(cert)) {
            issuePending(cert);
            LOG.debugv("Certificate {0} issued after the validation wait", cert.getArn());
            announce(cert, AcmEventPublisher.Action.ISSUANCE);
            changed = true;
        } else if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION && cert.getSerial() != null) {
            // Repairs a record an earlier release signed immediately regardless of status.
            cert.setSerial(null);
            cert.setNotBefore(null);
            cert.setNotAfter(null);
            changed = true;
        }
        boolean issued = cert.getStatus() == CertificateStatus.ISSUED || cert.getIssuedAt() != null;
        if (issued && !cert.getDomainValidationOptions().stream()
                .allMatch(validation -> "SUCCESS".equals(validation.validationStatus()))) {
            cert.setDomainValidationOptions(cert.getDomainValidationOptions().stream()
                .map(validation -> new DomainValidation(validation.domainName(), validation.validationDomain(),
                    "SUCCESS", validation.validationMethod(), validation.resourceRecord(),
                    validation.validationEmails(), validation.httpRedirect()))
                .toList());
            changed = true;
        }
        if (changed) {
            store.put(regionKey(region, cert.extractCertificateId()), cert);
        }
        return cert;
    }

    private boolean validationWaitHasPassed(Certificate cert) {
        return cert.getStatus() == CertificateStatus.PENDING_VALIDATION && validationWaitSeconds >= 0
                && cert.getCreatedAt() != null
                && !clock.instant().isBefore(cert.getCreatedAt().plusSeconds(validationWaitSeconds));
    }

    /** Signs the leaf a pending certificate has not had yet and marks it ISSUED. */
    private void issuePending(Certificate cert) {
        List<String> sans = new ArrayList<>(cert.getSubjectAlternativeNames());
        sans.remove(cert.getDomainName());
        applyIssuedMaterial(cert, cert.getKeyAlgorithm(),
            issueLocally(cert.getDomainName(), sans, cert.getKeyAlgorithm(), cert.getAmazonN2()),
            certificateAuthority.caPem());
        cert.setStatus(CertificateStatus.ISSUED);
        cert.setIssuedAt(clock.instant());
    }

    /** A leaf the local CA signs: an Amazon N2 one for its usage and as long as its root allows, else a server's. */
    private CertificateGenerator.GeneratedCertificate issueLocally(String domainName, List<String> sans,
                                                                   KeyAlgorithm alg, AmazonN2 amazonN2) {
        if (amazonN2 == null) {
            return certificateAuthority.issueServerCertificate(domainName, sans, alg.toCore(), null);
        }
        return certificateAuthority.issueCertificate(domainName, sans, alg.toCore(),
            amazonN2.certificateUsage() == CertificateUsage.CLIENT_AUTH_ONLY
                ? CertificateGenerator.LeafUsage.CLIENT : CertificateGenerator.LeafUsage.SERVER,
            clock.instant().plus(amazonN2.rootHierarchyType().validityDays(), ChronoUnit.DAYS));
    }

    /**
     * Completes validation of a pending certificate on behalf of a caller that stands in for the
     * wait AWS makes (a CloudFormation stack holds its certificate resource until it is issued).
     * A certificate that is not pending is left as it is.
     */
    public synchronized void completeValidation(String certificateArn, String region) {
        Certificate cert = getCertificateByArn(certificateArn, region);
        if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION) {
            issuePending(cert);
            store.put(regionKey(region, cert.extractCertificateId()), cert);
        }
    }

    /**
     * Finds a certificate by idempotency token with lazy expiration.
     *
     * <p>Implementation follows moto's pattern (moto/acm/models.py:478-505):
     * expired entries are removed on lookup rather than using a background
     * cleanup thread.</p>
     *
     * @param token The idempotency token
     * @param region AWS region
     * @param requestHash Hash of current request parameters for validation
     * @return Optional containing the certificate if token is valid and not expired
     * @throws AwsException if token exists but parameters don't match (IdempotencyTokenException)
     */
    private Optional<Certificate> findByIdempotencyToken(String token, String region, int requestHash) {
        String indexKey = region + "::" + token;
        IdempotencyTokenEntry entry = idempotencyTokenIndex.get(indexKey);

        if (entry == null) {
            return Optional.empty();
        }

        // Lazy expiration: remove expired entries on lookup
        if (entry.isExpired(clock.instant())) {
            idempotencyTokenIndex.remove(indexKey);
            return Optional.empty();
        }

        // Validate request parameters match
        if (entry.requestHash() != requestHash) {
            throw new AwsException("IdempotencyException",
                "An idempotency token was used with a request that does not match a previous request " +
                "that used that token.", 400);
        }

        String certId = Certificate.idFromArn(entry.arn());
        return store.get(regionKey(region, certId));
    }

    /**
     * Computes a hash of request parameters for idempotency validation.
     * Parameters include: domainName, SANs (order-independent), keyAlgorithm, the N2 root and usage.
     */
    private int computeRequestHash(String domainName, List<String> sans, KeyAlgorithm keyAlgorithm,
                                   AmazonN2 amazonN2) {
        return Objects.hash(
            domainName,
            sans != null ? new HashSet<>(sans) : null,
            keyAlgorithm,
            amazonN2
        );
    }

    private void validateDomainName(String domainName) {
        if (domainName == null || domainName.isEmpty()) {
            throw new AwsException("ValidationException", "Domain name cannot be empty", 400);
        }
        if (domainName.length() > MAX_DOMAIN_LENGTH) {
            throw new AwsException("ValidationException",
                "Domain name cannot exceed " + MAX_DOMAIN_LENGTH + " characters", 400);
        }
        requireDomainNamePattern(domainName, "domainName");
    }

    private static void requireDomainNamePattern(String name, String path) {
        if (!DOMAIN_NAME.matcher(name).matches()) {
            throw patternViolation(path, DOMAIN_NAME);
        }
    }

    private static AwsException patternViolation(String path, Pattern pattern) {
        return new AwsException("ValidationException", "1 validation error detected: Value of the input at '"
            + path + "' failed to satisfy constraint: Member must satisfy regular expression pattern: "
            + pattern.pattern(), 400);
    }

    private void validateRequestableKeyAlgorithm(KeyAlgorithm alg, String region) {
        if (REQUESTABLE_KEY_ALGORITHMS.contains(alg)) {
            return;
        }
        // Real ACM quirk: the RSA_4096 message carries the account id where the region goes.
        String location = alg == KeyAlgorithm.RSA_4096 ? regionResolver.getAccountId() : region;
        throw new AwsException("ValidationException",
            "Encryption Algorithm " + alg.name() + " is not supported in " + location + " region", 400);
    }

    private void validateSans(List<String> sans) {
        if (sans != null && sans.size() > MAX_SANS) {
            throw new AwsException("ValidationException",
                "Cannot have more than " + MAX_SANS + " subject alternative names", 400);
        }
        if (sans != null) {
            sans.forEach(san -> requireDomainNamePattern(san, "subjectAlternativeNames"));
        }
    }

    private void validateTags(Map<String, String> tags) {
        if (tags == null) return;

        // Check total number of tags
        if (SystemTags.counted(tags) > MAX_TAGS) {
            throw new AwsException("ValidationException",
                "Cannot have more than " + MAX_TAGS + " tags", 400);
        }

        for (Map.Entry<String, String> entry : tags.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();

            if (key == null || key.isEmpty() || key.length() > MAX_TAG_KEY_LENGTH) {
                throw new AwsException("ValidationException",
                    "Tag key must be 1-" + MAX_TAG_KEY_LENGTH + " characters", 400);
            }
            if (key.toLowerCase().startsWith("aws:") && !SystemTags.given(key)) {
                throw new AwsException("ValidationException",
                    "Tag key cannot start with 'aws:'", 400);
            }
            if (value != null && value.length() > MAX_TAG_VALUE_LENGTH) {
                throw new AwsException("ValidationException",
                    "Tag value cannot exceed " + MAX_TAG_VALUE_LENGTH + " characters", 400);
            }
        }
    }

    /**
     * Indexes the {@code ValidationDomain} of each requested {@code DomainValidationOptions} entry by a
     * lowercased {@code DomainName}, rejecting the entries AWS rejects: a {@code DomainName} that is not
     * part of the request, and a {@code ValidationDomain} that is neither the domain itself nor one of
     * its superdomains.
     */
    private Map<String, String> indexValidationDomains(Map<String, String> validationDomains,
                                                       String domainName, List<String> sans) {
        if (validationDomains == null || validationDomains.isEmpty()) {
            return Map.of();
        }
        Set<String> requested = new HashSet<>();
        requested.add(domainName.toLowerCase(Locale.ROOT));
        if (sans != null) {
            sans.forEach(san -> requested.add(san.toLowerCase(Locale.ROOT)));
        }
        Map<String, String> indexed = new HashMap<>();
        validationDomains.forEach((domain, validationDomain) -> {
            String key = domain.toLowerCase(Locale.ROOT);
            if (!requested.contains(key) || !isValidationDomainOf(domain, validationDomain)) {
                throw new AwsException("InvalidDomainValidationOptionsException",
                    "One or more values in the DomainValidationOption structure is incorrect.", 400);
            }
            indexed.put(key, validationDomain);
        });
        return indexed;
    }

    /**
     * A {@code ValidationDomain} is only usable for a domain when it is that domain or one of its
     * superdomains: it is the suffix of the mailboxes ACM will accept an approval from.
     */
    static boolean isValidationDomainOf(String domain, String validationDomain) {
        String lowerDomain = domain.toLowerCase(Locale.ROOT);
        String lowerValidationDomain = validationDomain.toLowerCase(Locale.ROOT);
        return DomainNames.isWithin(lowerDomain, lowerValidationDomain);
    }

    /**
     * Generates a domain validation entry whose status follows the certificate: an ISSUED
     * certificate has validated every domain, a PENDING_VALIDATION one has not yet.
     *
     * <p>The artefacts follow the validation method, as on AWS: DNS validation carries the CNAME
     * record to publish under {@code _<token>.<domain>}, EMAIL validation carries instead the
     * addresses the approval mail went to, the five conventional mailboxes of the validation
     * domain. Real ACM also mails the WHOIS contacts, which the emulator cannot know.</p>
     *
     * @param requestedValidationDomain the {@code ValidationDomain} the caller asked for, or {@code null}
     *                                  to validate the domain against itself (a wildcard against its base
     *                                  domain for EMAIL, since there is no mailbox at {@code *.})
     */
    private DomainValidation generateDomainValidation(String domain, String requestedValidationDomain,
                                                      ValidationMethod method, CertificateStatus status,
                                                      String region) {
        String validationStatus = switch (status) {
            case ISSUED -> "SUCCESS";
            case FAILED -> "FAILED";
            default -> "PENDING_VALIDATION";
        };

        if (method == ValidationMethod.EMAIL) {
            String validationDomain = requestedValidationDomain != null ? requestedValidationDomain : baseDomain(domain);
            return new DomainValidation(domain, validationDomain, validationStatus, method.name(), null,
                validationEmails(validationDomain), null);
        }
        if (method == ValidationMethod.HTTP) {
            return new DomainValidation(domain, domain, validationStatus, method.name(), null, null,
                httpRedirect(domain, region));
        }

        return new DomainValidation(
            domain,
            requestedValidationDomain != null ? requestedValidationDomain : domain,
            validationStatus,
            method.name(),
            dnsValidationRecord(domain),
            null,
            null
        );
    }

    /** The CNAME that proves the caller's account controls {@code domain}, the same for every certificate of it. */
    public ResourceRecord dnsValidationRecord(String domain) {
        String validationToken = generateValidationToken(domain);
        return new ResourceRecord(
            "_" + validationToken.substring(0, 32) + "." + baseDomain(domain) + ".",
            "CNAME",
            "_" + validationToken.substring(32) + "." + Digests.sha256Hex(validationToken).substring(0, 10)
                + ".acm-validations.aws."
        );
    }

    /**
     * The HTTP validation redirect the ACM User Guide shows: a file under {@code /.well-known/pki-validation/} on
     * the domain, redirected to the same file under an ACM-controlled host and a 12-hex identifier ACM generates.
     */
    private HttpRedirect httpRedirect(String domain, String region) {
        String token = generateValidationToken(domain);
        String file = "/.well-known/pki-validation/" + token.substring(0, 32) + ".txt";
        return new HttpRedirect("http://" + domain.toLowerCase(Locale.ROOT) + file,
            "https://validation." + region + ".acm-validations.aws/" + token.substring(32, 44) + file);
    }

    /** The mailboxes ACM always sends the approval mail to, in the order the console lists them. */
    static List<String> validationEmails(String validationDomain) {
        String domain = validationDomain.toLowerCase(Locale.ROOT);
        return List.of("admin@" + domain, "administrator@" + domain, "hostmaster@" + domain,
            "postmaster@" + domain, "webmaster@" + domain);
    }

    private String generateValidationToken(String domain) {
        String tokenInput = regionResolver.getAccountId() + ":" + baseDomain(domain);
        return Digests.sha256Hex(tokenInput);
    }

    private static String baseDomain(String domain) {
        String stripped = domain.startsWith("*.") ? domain.substring(2) : domain;
        return stripped.toLowerCase(Locale.ROOT);
    }

    private String buildCertificateArn(String region, String certId) {
        String accountId = regionResolver.getAccountId();
        return AwsArnUtils.Arn.of("acm", region, accountId, AcmResourceType.CERTIFICATE.prefix() + certId).toString();
    }

    private String regionKey(String region, String certId) {
        return region + "::" + certId;
    }

    private String extractCommonName(X509Certificate cert) {
        String dn = cert.getSubjectX500Principal().getName();
        return Arrays.stream(dn.split(","))
            .map(String::trim)
            .filter(s -> s.startsWith("CN="))
            .findFirst()
            .map(s -> s.substring(3))
            .orElse(dn);
    }
}
