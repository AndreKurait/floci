package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmPrivateCertificateAuthorities;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acmpca.model.CaPermission;
import io.floci.aws.services.acmpca.model.CertificateAuthority;
import io.floci.aws.services.acmpca.model.CertificateAuthority.IssueToken;
import io.floci.aws.services.acmpca.model.CertificateAuthority.IssuedCertificate;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.services.acmpca.PrivateCaRequests.blob;
import static io.floci.aws.services.acmpca.PrivateCaRequests.fields;
import static io.floci.aws.services.acmpca.PrivateCaRequests.invalid;
import static io.floci.aws.services.acmpca.PrivateCaRequests.optionalText;
import static io.floci.aws.services.acmpca.PrivateCaRequests.text;

@ApplicationScoped
public class AcmPcaService implements Resettable, AcmPrivateCertificateAuthorities, StoredResourceArns {

    /** In these an authority's certificate is installed, or reissued to extend its life. */
    private static final Set<String> TAKES_CERTIFICATE = Set.of("PENDING_CERTIFICATE", "ACTIVE");

    private final StorageBackend<String, CertificateAuthority> store;
    private final StorageBackend<String, CaPermission> permissions;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final Clock clock;
    private boolean resetting;

    @Inject
    public AcmPcaService(StorageFactory factory, RegionResolver regionResolver, ObjectMapper mapper) {
        this(factory.create("acm-pca", "acm-pca-authorities.json",
                new TypeReference<Map<String, CertificateAuthority>>() {}),
                factory.create("acm-pca", "acm-pca-permissions.json",
                        new TypeReference<Map<String, CaPermission>>() {}),
                regionResolver, mapper, Clock.systemUTC());
    }

    AcmPcaService(StorageBackend<String, CertificateAuthority> store, RegionResolver regionResolver,
                  ObjectMapper mapper, Clock clock) {
        this(store, new InMemoryStorage<>(), regionResolver, mapper, clock);
    }

    AcmPcaService(StorageBackend<String, CertificateAuthority> store, StorageBackend<String, CaPermission> permissions,
                  RegionResolver regionResolver, ObjectMapper mapper, Clock clock) {
        this.store = store;
        this.permissions = permissions;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.clock = clock;
    }

    public synchronized ObjectNode create(JsonNode request, String region) {
        requireAcceptingWrites();
        Map<String, String> subject = PrivateCaRequests.configuration(request);
        Map<String, String> tags = request.hasNonNull("Tags")
                ? tagMap(PrivateCaRequests.tags(request, true)) : new LinkedHashMap<>();
        String id = overrideId(tags.remove(ReservedTags.OVERRIDE_ID_KEY));
        String token = PrivateCaRequests.token(request);
        Instant now = now();
        if (token != null) {
            for (CertificateAuthority authority : authorities(region)) {
                if (token.equals(authority.creationToken()) && authority.createdAt().plusSeconds(300).isAfter(now)) {
                    return mapper.createObjectNode().put("CertificateAuthorityArn", authority.arn());
                }
            }
        }
        String arn = regionResolver.buildArn("acm-pca", region, AcmPcaResourceType.CERTIFICATE_AUTHORITY.prefix() + id);
        if (authorities(region).stream().anyMatch(existing -> existing.arn().equals(arn))) {
            throw invalid("A certificate authority with id " + id + " already exists");
        }
        PrivateCaCertificates.KeyMaterial material = PrivateCaCertificates.create(subject);
        String storage = optionalText(request, "KeyStorageSecurityStandard");
        CertificateAuthority authority = new CertificateAuthority(arn, regionResolver.getAccountId(), region,
                subject, material.privateKeyPem(), material.csrPem(), null, "PENDING_CERTIFICATE",
                now, now, null, token, Map.of(), Map.of(), text(request, "CertificateAuthorityType"), null,
                storage == null ? "FIPS_140_2_LEVEL_3_OR_HIGHER" : storage, tags);
        save(authority);
        return mapper.createObjectNode().put("CertificateAuthorityArn", arn);
    }

    public synchronized ObjectNode describe(JsonNode request, String region) {
        return mapper.createObjectNode().set("CertificateAuthority", description(authority(request, region)));
    }

    public synchronized ObjectNode csr(JsonNode request, String region) {
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        return mapper.createObjectNode().put("Csr", authority.csrPem());
    }

    public synchronized ObjectNode issue(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Csr", "SigningAlgorithm",
                "TemplateArn", "Validity", "ValidityNotBefore", "IdempotencyToken", "ApiPassthrough"));
        if (request.hasNonNull("ApiPassthrough") && !request.path("ApiPassthrough").isObject()) {
            throw invalid("ApiPassthrough must be an object");
        }
        // The supported base templates ignore API passthrough certificate fields.
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        if (!"SHA256WITHRSA".equals(text(request, "SigningAlgorithm"))) {
            throw invalid("The CA supports only SHA256WITHRSA");
        }
        String template = optionalText(request, "TemplateArn");
        String rootTemplate = templateArn(region, "RootCACertificate/V1");
        String leafTemplate = templateArn(region, "EndEntityCertificate/V1");
        boolean root = rootTemplate.equals(template);
        Integer pathLength = null;
        for (int length = 0; length <= 3; length++) {
            if (templateArn(region, "SubordinateCACertificate_PathLen" + length + "/V1").equals(template)) {
                pathLength = length;
            }
        }
        if (template != null && !root && pathLength == null && !leafTemplate.equals(template)) {
            throw invalid("Only RootCACertificate/V1, SubordinateCACertificate_PathLen0/V1 to PathLen3/V1 "
                    + "and EndEntityCertificate/V1 templates are supported");
        }
        Instant now = now();
        String token = PrivateCaRequests.token(request);
        IssueToken previous = token == null ? null : authority.issueTokens().get(token);
        if (previous != null && previous.createdAt().plusSeconds(300).isAfter(now)) {
            return mapper.createObjectNode().put("CertificateArn", previous.certificateArn());
        }
        String status = status(authority);
        if (root ? !TAKES_CERTIFICATE.contains(status) : !"ACTIVE".equals(status)) {
            throw state("The certificate authority is not in a state that permits this certificate template");
        }
        PKCS10CertificationRequest csr = PrivateCaCertificates.csr(blob(request, "Csr", 32_768));
        X509Certificate parent = null;
        if (root) {
            PrivateCaCertificates.requireOwnCsr(csr, authority.csrPem());
        } else {
            parent = PrivateCaCertificates.certificate(authority.certificatePem());
            if (pathLength != null) {
                int subordinateCount = csr.getSubject().equals(
                        X500Name.getInstance(parent.getSubjectX500Principal().getEncoded())) ? 0 : 1;
                for (X509Certificate issuer : PrivateCaCertificates.certificates(chainOf(authority))) {
                    if ((long) pathLength + subordinateCount > issuer.getBasicConstraints()) {
                        throw invalid("The template path length exceeds the remaining issuer chain allowance");
                    }
                    if (!issuer.getSubjectX500Principal().equals(issuer.getIssuerX500Principal())) {
                        subordinateCount++;
                    }
                }
            }
        }
        Instant notBefore = PrivateCaRequests.validity(request, now, true);
        Instant notAfter = PrivateCaRequests.validity(request, now, false);
        if (!notBefore.isBefore(notAfter)) {
            throw new AwsException("InvalidArgsException", "The requested validity exceeds the CA validity", 400);
        }
        if (parent != null) {
            for (X509Certificate issuer : PrivateCaCertificates.certificates(chainOf(authority))) {
                if (notAfter.isAfter(issuer.getNotAfter().toInstant())) {
                    throw invalid("The requested validity exceeds the issuer chain validity");
                }
            }
        }
        X509Certificate certificate = PrivateCaCertificates.issue(
                csr, authority.privateKeyPem(), parent, pathLength, notBefore, notAfter);
        AwsArnUtils.Arn caArn = AwsArnUtils.parse(authority.arn());
        String arn = regionResolver.buildArn("acm-pca", region,
                caArn.resource() + "/" + AcmPcaResourceType.CERTIFICATE.resource(certificate.getSerialNumber().toString(16)));
        IssuedCertificate issued = new IssuedCertificate(
                PrivateCaCertificates.pem(certificate), root ? null : chainOf(authority));
        save(authority.issued(arn, issued, token, now));
        return mapper.createObjectNode().put("CertificateArn", arn);
    }

    public synchronized ObjectNode certificate(JsonNode request, String region) {
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        String arn = text(request, "CertificateArn");
        validateArn(arn, true);
        IssuedCertificate certificate = authority.certificates().get(arn);
        if (certificate == null) {
            throw missing();
        }
        return certificateResponse(certificate.certificatePem(), certificate.chainPem());
    }

    public synchronized ObjectNode importCertificate(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Certificate", "CertificateChain"));
        CertificateAuthority authority = authority(request, region);
        if (!TAKES_CERTIFICATE.contains(status(authority))) {
            throw state("The certificate authority is not in a state that permits importing a certificate");
        }
        if ("ROOT".equals(authority.type())) {
            if (request.hasNonNull("CertificateChain")) {
                throw invalid("A root certificate authority does not accept a certificate chain");
            }
            X509Certificate certificate = PrivateCaCertificates.importedRoot(
                    blob(request, "Certificate", 32_768), authority.csrPem(), now());
            save(authority.transition("ACTIVE", PrivateCaCertificates.pem(certificate), now(), null));
            return mapper.createObjectNode();
        }
        if (!request.hasNonNull("CertificateChain")) {
            throw invalid("A subordinate certificate authority needs the CertificateChain of its issuer");
        }
        List<X509Certificate> chain = PrivateCaCertificates.certificates(blob(request, "CertificateChain", 2_097_152));
        X509Certificate certificate = PrivateCaCertificates.importedSubordinate(
                blob(request, "Certificate", 32_768), chain, authority.csrPem(), now());
        save(authority.imported(PrivateCaCertificates.pem(certificate),
                chain.stream().map(PrivateCaCertificates::pem).collect(Collectors.joining()), now()));
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode caCertificate(JsonNode request, String region) {
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        if (authority.certificatePem() == null) {
            throw state("The certificate authority does not have an imported certificate");
        }
        return certificateResponse(authority.certificatePem(), authority.certificateChainPem());
    }

    public void validateRevocationConfiguration(JsonNode request) {
        PrivateCaRequests.revocation(request);
    }

    public synchronized ObjectNode update(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Status", "RevocationConfiguration"));
        validateRevocationConfiguration(request);
        String requested = optionalText(request, "Status");
        if (requested != null && !Set.of("ACTIVE", "DISABLED").contains(requested)) {
            throw invalid("Status must be ACTIVE or DISABLED");
        }
        CertificateAuthority authority = authority(request, region);
        if (!Set.of("ACTIVE", "DISABLED").contains(status(authority))) {
            throw state("Only active or disabled certificate authorities can be updated");
        }
        if (requested != null && !requested.equals(authority.status())) {
            save(authority.transition(requested, authority.certificatePem(), now(), null));
        }
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode delete(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "PermanentDeletionTimeInDays"));
        long days = request.hasNonNull("PermanentDeletionTimeInDays")
                ? PrivateCaRequests.integer(request, "PermanentDeletionTimeInDays", 7, 30) : 30;
        CertificateAuthority authority = authority(request, region);
        if (!Set.of("PENDING_CERTIFICATE", "DISABLED", "EXPIRED").contains(status(authority))) {
            throw state("Disable an active certificate authority before deleting it");
        }
        Instant now = now();
        save(authority.transition("DELETED", authority.certificatePem(), now, now.plus(days, ChronoUnit.DAYS)));
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode restore(JsonNode request, String region) {
        requireAcceptingWrites();
        CertificateAuthority authority = authority(request, region);
        if (!"DELETED".equals(authority.status())) {
            throw state("Only a deleted certificate authority within its restoration period can be restored");
        }
        String status = authority.certificatePem() == null ? "PENDING_CERTIFICATE" : "DISABLED";
        save(authority.transition(status, authority.certificatePem(), now(), null));
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode list(JsonNode request, String region) {
        fields(request, "request", Set.of("MaxResults", "NextToken", "ResourceOwner"));
        String owner = optionalText(request, "ResourceOwner");
        if (owner != null && !"SELF".equals(owner)) {
            throw invalid("Only SELF certificate authority ownership is supported");
        }
        long limit = request.hasNonNull("MaxResults")
                ? PrivateCaRequests.integer(request, "MaxResults", 1, 1000) : 1000;
        String after = cursor(optionalText(request, "NextToken"), region);
        List<CertificateAuthority> authorities = authorities(region).stream()
                .filter(authority -> after == null || authority.arn().compareTo(after) > 0)
                .sorted(Comparator.comparing(CertificateAuthority::arn)).toList();
        ObjectNode result = mapper.createObjectNode();
        ArrayNode values = result.putArray("CertificateAuthorities");
        int count = (int) Math.min(Math.min(limit, 100), authorities.size());
        for (int index = 0; index < count; index++) {
            values.add(description(authorities.get(index)));
        }
        if (count < authorities.size()) {
            String cursor = regionResolver.getAccountId() + "\n" + region + "\n" + authorities.get(count - 1).arn();
            result.put("NextToken", Base64.getEncoder().encodeToString(cursor.getBytes(StandardCharsets.UTF_8)));
        }
        return result;
    }

    public synchronized ObjectNode tag(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Tags"));
        Map<String, String> tags = tagMap(PrivateCaRequests.tags(request));
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        Map<String, String> merged = new LinkedHashMap<>(authority.tags());
        merged.putAll(tags);
        if (SystemTags.counted(merged) > PrivateCaRequests.MAX_TAGS) {
            throw new AwsException("TooManyTagsException",
                    "A certificate authority can have at most " + PrivateCaRequests.MAX_TAGS + " tags", 400);
        }
        save(authority.tagged(merged));
        return mapper.createObjectNode();
    }

    /** Removes each named tag; a tag given with a value is removed only while it has that value. */
    public synchronized ObjectNode untag(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Tags"));
        List<PrivateCaRequests.Tag> tags = PrivateCaRequests.tags(request);
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        Map<String, String> remaining = new LinkedHashMap<>(authority.tags());
        for (PrivateCaRequests.Tag tag : tags) {
            if (tag.value() == null || tag.value().equals(remaining.get(tag.key()))) {
                remaining.remove(tag.key());
            }
        }
        save(authority.tagged(remaining));
        return mapper.createObjectNode();
    }

    /** The authority's tags in key order, paged with a token scoped to the authority. */
    public synchronized ObjectNode listTags(JsonNode request, String region) {
        fields(request, "request", Set.of("CertificateAuthorityArn", "MaxResults", "NextToken"));
        long limit = request.hasNonNull("MaxResults")
                ? PrivateCaRequests.integer(request, "MaxResults", 1, 1000) : 1000;
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        String token = optionalText(request, "NextToken");
        String after = null;
        if (token != null) {
            try {
                String[] parts = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8).split("\n", -1);
                if (parts.length != 2 || !parts[0].equals(authority.arn())) {
                    throw new IllegalArgumentException("Token belongs to another authority");
                }
                after = parts[1];
            } catch (IllegalArgumentException failure) {
                throw new AwsException("InvalidNextTokenException", "The pagination token is invalid", 400);
            }
        }
        String start = after;
        List<String> keys = authority.tags().keySet().stream()
                .filter(key -> start == null || key.compareTo(start) > 0).sorted().toList();
        ObjectNode result = mapper.createObjectNode();
        ArrayNode values = result.putArray("Tags");
        int count = (int) Math.min(limit, keys.size());
        for (String key : keys.subList(0, count)) {
            values.addObject().put("Key", key).put("Value", authority.tags().get(key));
        }
        if (count < keys.size()) {
            String cursor = authority.arn() + "\n" + keys.get(count - 1);
            result.put("NextToken", Base64.getEncoder().encodeToString(cursor.getBytes(StandardCharsets.UTF_8)));
        }
        return result;
    }

    @Override
    public synchronized void beforeReset() {
        resetting = true;
    }

    @Override
    public synchronized void afterReset() {
        resetting = false;
    }

    private void requireAcceptingWrites() {
        if (resetting) {
            throw new AwsException("RequestFailedException",
                    "Certificate authority writes are not accepted while the emulator is resetting", 400);
        }
    }

    @Override
    public synchronized void clear() {
        store.clear();
        permissions.clear();
    }

    /**
     * The id of a new authority: a random UUID, or the value of Floci's reserved {@code floci:override-id}
     * create tag, which must be a lowercase UUID like the ids AWS assigns.
     */
    private static String overrideId(String override) {
        if (override == null) {
            return UUID.randomUUID().toString();
        }
        if (!override.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw PrivateCaRequests.tagError(ReservedTags.OVERRIDE_ID_KEY + " must be a lowercase UUID");
        }
        return override;
    }

    /** The request's tags by key; a tag without a value has an empty one. */
    private static Map<String, String> tagMap(List<PrivateCaRequests.Tag> tags) {
        Map<String, String> map = new LinkedHashMap<>();
        tags.forEach(tag -> map.put(tag.key(), tag.value() == null ? "" : tag.value()));
        return map;
    }

    /** What a certificate the authority issues presents above itself: its certificate, then its own chain. */
    private static String chainOf(CertificateAuthority authority) {
        return authority.certificateChainPem() == null ? authority.certificatePem()
                : authority.certificatePem() + authority.certificateChainPem();
    }

    /**
     * ACM's view of the authority {@code certificateAuthorityArn} names in the caller's account and the
     * Region: only an ACTIVE one signs, with its key, and presents its certificate and chain. Empty when
     * Private CA holds no authority of that ARN there.
     */
    @Override
    public synchronized Optional<PrivateCertificateAuthority> find(String certificateAuthorityArn, String region) {
        CertificateAuthority authority;
        try {
            authority = authority(certificateAuthorityArn, region);
        } catch (AwsException failure) {
            if (Set.of("InvalidArnException", "ResourceNotFoundException").contains(failure.getErrorCode())) {
                return Optional.empty();
            }
            throw failure;
        }
        if (!"ACTIVE".equals(status(authority))) {
            return Optional.of(new PrivateCertificateAuthority(false, null, null));
        }
        CertificateGenerator.Issuer issuer = new CertificateGenerator.Issuer(
                PrivateCaCertificates.certificate(authority.certificatePem()), Pem.parsePrivateKey(authority.privateKeyPem()));
        return Optional.of(new PrivateCertificateAuthority(true, issuer, chainOf(authority)));
    }

    @Override
    public String namespace() {
        return "acm-pca";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public synchronized Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, namespace())) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.resource().startsWith(AcmPcaResourceType.CERTIFICATE_AUTHORITY.prefix())
                || !parsed.partition().equals(regionResolver.partitionForRegion(parsed.region()))) {
            return Map.of();
        }
        return store.scan(arn::equals).stream()
                .filter(value -> arn.equals(value.arn()) && owned(value, parsed.region()))
                .filter(value -> value.restorableUntil() == null || value.restorableUntil().isAfter(now()))
                .findFirst().map(CertificateAuthority::tags).orElse(Map.of());
    }

    private CertificateAuthority authority(JsonNode request, String region) {
        return authority(text(request, "CertificateAuthorityArn"), region);
    }

    private CertificateAuthority authority(String arn, String region) {
        AwsArnUtils.Arn parsed = validateArn(arn, false);
        if (!region.equals(parsed.region()) || !regionResolver.getAccountId().equals(parsed.accountId())
                || !regionResolver.partitionForRegion(region).equals(parsed.partition())) {
            throw missing();
        }
        // scan never migrates unprefixed legacy data into another account.
        return store.scan(arn::equals).stream().filter(value -> owned(value, region))
                .filter(this::retained).findFirst().orElseThrow(AcmPcaService::missing);
    }

    private List<CertificateAuthority> authorities(String region) {
        return store.scan(key -> true).stream().filter(value -> owned(value, region)).filter(this::retained).toList();
    }

    private boolean owned(CertificateAuthority authority, String region) {
        return authority.ownerAccount().equals(regionResolver.getAccountId()) && authority.region().equals(region)
                && AwsArnUtils.parse(authority.arn()).partition().equals(regionResolver.partitionForRegion(region));
    }

    private boolean retained(CertificateAuthority authority) {
        if (authority.restorableUntil() != null && !authority.restorableUntil().isAfter(now())) {
            try {
                // The permissions go first: if the authority's own removal fails, the next read retries both.
                removePermissions(authority.arn());
                store.deleteAllAtomically(Set.of(authority.arn()));
            } catch (UncheckedIOException failure) {
                throw new AwsException("InternalFailure", "Unable to remove expired private CA state", 500);
            }
            return false;
        }
        return true;
    }

    private void save(CertificateAuthority authority) {
        try {
            store.putAllAtomically(Map.of(authority.arn(), authority));
        } catch (UncheckedIOException failure) {
            throw new AwsException("InternalFailure", "Unable to store private CA state", 500);
        }
    }

    private String status(CertificateAuthority authority) {
        if (Set.of("ACTIVE", "DISABLED").contains(authority.status()) && authority.certificatePem() != null
                && !PrivateCaCertificates.certificate(authority.certificatePem()).getNotAfter().toInstant().isAfter(now())) {
            return "EXPIRED";
        }
        return authority.status();
    }

    private ObjectNode description(CertificateAuthority authority) {
        ObjectNode result = mapper.createObjectNode().put("Arn", authority.arn()).put("OwnerAccount", authority.ownerAccount())
                .put("Type", authority.type()).put("Status", status(authority)).put("UsageMode", "GENERAL_PURPOSE")
                .put("CreatedAt", authority.createdAt().getEpochSecond())
                .put("LastStateChangeAt", authority.lastStateChangeAt().getEpochSecond());
        if (authority.keyStorageSecurityStandard() != null) {
            result.put("KeyStorageSecurityStandard", authority.keyStorageSecurityStandard());
        }
        ObjectNode config = result.putObject("CertificateAuthorityConfiguration")
                .put("KeyAlgorithm", "RSA_2048").put("SigningAlgorithm", "SHA256WITHRSA");
        config.set("Subject", mapper.valueToTree(authority.subject()));
        ObjectNode revocation = result.putObject("RevocationConfiguration");
        revocation.putObject("CrlConfiguration").put("Enabled", false);
        revocation.putObject("OcspConfiguration").put("Enabled", false);
        if (authority.certificatePem() != null) {
            X509Certificate certificate = PrivateCaCertificates.certificate(authority.certificatePem());
            result.put("NotBefore", certificate.getNotBefore().toInstant().getEpochSecond());
            result.put("NotAfter", certificate.getNotAfter().toInstant().getEpochSecond());
            result.put("Serial", certificate.getSerialNumber().toString(16));
        }
        if (authority.restorableUntil() != null) {
            result.put("RestorableUntil", authority.restorableUntil().getEpochSecond());
        }
        return result;
    }

    private ObjectNode certificateResponse(String certificate, String chain) {
        ObjectNode response = mapper.createObjectNode().put("Certificate", certificate);
        if (chain != null) {
            response.put("CertificateChain", chain);
        }
        return response;
    }

    private String cursor(String token, String region) {
        if (token == null) {
            return null;
        }
        try {
            if (token.length() > 4096) {
                throw new IllegalArgumentException("Oversized token");
            }
            String[] parts = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8).split("\n", -1);
            if (parts.length != 3 || !parts[0].equals(regionResolver.getAccountId()) || !parts[1].equals(region)) {
                throw new IllegalArgumentException("Token belongs to another scope");
            }
            AwsArnUtils.Arn arn = validateArn(parts[2], false);
            if (!arn.accountId().equals(parts[0]) || !arn.region().equals(region)
                    || !arn.partition().equals(regionResolver.partitionForRegion(region))) {
                throw new IllegalArgumentException("Token contains an invalid authority");
            }
            return parts[2];
        } catch (IllegalArgumentException | AwsException failure) {
            throw new AwsException("InvalidNextTokenException", "The pagination token is invalid", 400);
        }
    }

    private AwsArnUtils.Arn validateArn(String value, boolean certificate) {
        try {
            if (value.length() > 200 || !AwsArnUtils.isArnFor(value, "acm-pca")) {
                throw new IllegalArgumentException("Not a Private CA ARN");
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
            String suffix = certificate ? "/" + AcmPcaResourceType.CERTIFICATE.prefix() + "[0-9a-fA-F]+" : "";
            if (!arn.accountId().matches("[0-9]{12}") || arn.region().isEmpty()
                    || !arn.partition().equals(regionResolver.partitionForRegion(arn.region()))
                    || !arn.resource().matches(AcmPcaResourceType.CERTIFICATE_AUTHORITY.prefix()
                            + "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}"
                    + "-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}" + suffix)) {
                throw new IllegalArgumentException("Invalid Private CA ARN");
            }
            return arn;
        } catch (IllegalArgumentException failure) {
            throw new AwsException("InvalidArnException", "The Private CA ARN is invalid", 400);
        }
    }

    private String templateArn(String region, String template) {
        return AwsArnUtils.Arn.global(regionResolver.partitionForRegion(region), "acm-pca", "",
                AcmPcaResourceType.TEMPLATE.resource(template)).toString();
    }

    /** The actions CreatePermission grants: the Private CA API model's {@code ActionType}. */
    private static final Set<String> PERMISSION_ACTIONS = Set.of("IssueCertificate", "GetCertificate", "ListPermissions");
    private static final int MAX_PERMISSION_ACTIONS = 3;
    private static final String ACM_PRINCIPAL = "acm.amazonaws.com"; // partition-literal: the only principal CreatePermission accepts, in every partition

    /** Grants the ACM service principal actions on an authority; one permission per principal and source account. */
    public synchronized ObjectNode createPermission(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Principal", "SourceAccount", "Actions"));
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        String principal = permissionPrincipal(request);
        String source = optionalText(request, "SourceAccount");
        if (source != null && !source.matches("[0-9]{12}")) {
            throw invalid("SourceAccount must be a 12 digit account id");
        }
        JsonNode actions = request.path("Actions");
        if (!actions.isArray() || actions.isEmpty() || actions.size() > MAX_PERMISSION_ACTIONS) {
            throw invalid("Actions must contain between 1 and " + MAX_PERMISSION_ACTIONS + " actions");
        }
        TreeSet<String> granted = new TreeSet<>();
        for (JsonNode action : actions) {
            if (!action.isString() || !PERMISSION_ACTIONS.contains(action.textValue())) {
                throw invalid("Actions contains an unsupported action");
            }
            granted.add(action.textValue());
        }
        String key = permissionId(authority.arn(), principal, source);
        if (permissions.get(key).isPresent()) {
            throw new AwsException("PermissionAlreadyExistsException",
                    "The designated permission has already been given to the user.", 400);
        }
        try {
            permissions.putAllAtomically(Map.of(key,
                    new CaPermission(authority.arn(), principal, source, List.copyOf(granted), now())));
        } catch (UncheckedIOException failure) {
            throw new AwsException("InternalFailure", "Unable to store private CA permission state", 500);
        }
        return mapper.createObjectNode();
    }

    /** The authority's permissions, by principal and then source account; a CA holds too few to page. */
    public synchronized ObjectNode listPermissions(JsonNode request, String region) {
        fields(request, "request", Set.of("CertificateAuthorityArn", "MaxResults", "NextToken"));
        if (request.hasNonNull("MaxResults")) {
            PrivateCaRequests.integer(request, "MaxResults", 1, 1000);
        }
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode values = result.putArray("Permissions");
        permissionsOf(authority.arn()).stream()
                .sorted(Comparator.comparing(CaPermission::principal)
                        .thenComparing(permission -> permission.sourceAccount() == null ? "" : permission.sourceAccount()))
                .forEach(permission -> {
                    ObjectNode node = values.addObject()
                            .put("CertificateAuthorityArn", permission.certificateAuthorityArn())
                            .put("CreatedAt", permission.createdAt().getEpochSecond());
                    ArrayNode actions = node.putArray("Actions");
                    permission.actions().forEach(actions::add);
                    node.put("Principal", permission.principal());
                    if (permission.sourceAccount() != null) {
                        node.put("SourceAccount", permission.sourceAccount());
                    }
                });
        return result;
    }

    public synchronized ObjectNode deletePermission(JsonNode request, String region) {
        requireAcceptingWrites();
        fields(request, "request", Set.of("CertificateAuthorityArn", "Principal", "SourceAccount"));
        CertificateAuthority authority = authority(request, region);
        requireUsable(authority);
        String key = permissionId(authority.arn(), permissionPrincipal(request), optionalText(request, "SourceAccount"));
        if (permissions.get(key).isEmpty()) {
            throw new AwsException("ResourceNotFoundException", "The permission was not found", 400);
        }
        try {
            permissions.deleteAllAtomically(Set.of(key));
        } catch (UncheckedIOException failure) {
            throw new AwsException("InternalFailure", "Unable to remove private CA permission state", 500);
        }
        return mapper.createObjectNode();
    }

    private static String permissionPrincipal(JsonNode request) {
        String principal = text(request, "Principal");
        if (!ACM_PRINCIPAL.equals(principal)) {
            throw invalid("The only valid principal is " + ACM_PRINCIPAL);
        }
        return principal;
    }

    /** The identity of a permission: its authority, principal and source account (empty when none). */
    public static String permissionId(String authorityArn, String principal, String sourceAccount) {
        return authorityArn + "|" + principal + "|" + (sourceAccount == null ? "" : sourceAccount);
    }

    /** The authority, principal and source account (null when none) a {@link #permissionId} names, or null. */
    public static String[] parsePermissionId(String id) {
        String[] parts = id.split("\\|", -1);
        if (parts.length != 3) {
            return null;
        }
        return new String[] {parts[0], parts[1], parts[2].isEmpty() ? null : parts[2]};
    }

    private List<CaPermission> permissionsOf(String authorityArn) {
        return permissions.scan(key -> key.startsWith(authorityArn + "|"));
    }

    private void removePermissions(String authorityArn) {
        Set<String> keys = permissionsOf(authorityArn).stream()
                .map(permission -> permissionId(authorityArn, permission.principal(), permission.sourceAccount()))
                .collect(Collectors.toSet());
        if (!keys.isEmpty()) {
            permissions.deleteAllAtomically(keys);
        }
    }

    private static void requireUsable(CertificateAuthority authority) {
        if ("DELETED".equals(authority.status())) {
            throw state("The certificate authority is deleted");
        }
    }

    private static AwsException missing() {
        return new AwsException("ResourceNotFoundException", "The certificate authority or certificate was not found", 400);
    }

    private static AwsException state(String message) {
        return new AwsException("InvalidStateException", message, 400);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }
}
