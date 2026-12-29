package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.AmazonN2;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::CertificateManager::Certificate}.
 *
 * <p>The certificate is ISSUED as soon as it is requested. Real ACM waits for DNS or email
 * validation and CloudFormation waits with it; the emulator has nothing to validate.
 *
 * <p>A {@code DomainValidationOptions} entry with a {@code HostedZoneId} has the validation CNAME that
 * DescribeCertificate returns for its domain written into that hosted zone, as CloudFormation does on
 * AWS. A domain and its wildcard share one record, so it is written once. The zone must exist in the
 * caller's account, and {@code HostedZoneId} is only valid with DNS validation; either failure fails the
 * resource before any certificate is requested. The AWS documentation does not say that CloudFormation
 * removes the record when the certificate is deleted, so a delete leaves it; it goes with the hosted zone
 * when a stack deletes that. {@code ValidationDomain} is not applied.
 *
 * <p>{@code CertificateExport} and {@code CertificateTransparencyLoggingPreference} become the
 * certificate's options. The first is createOnly in the registry schema, so a change replaces the
 * certificate; the second updates in place through {@code UpdateCertificateOptions}, as
 * CloudFormation does.
 *
 * <p>{@code CertificateAuthorityArn}, {@code RootHierarchyType} and {@code CertificateUsage} are requested as they
 * are for {@code RequestCertificate}, and a change to one replaces the certificate. A private CA that cannot sign
 * fails the resource.
 *
 * <p>A replacement creates the new certificate and leaves the displaced one to
 * {@link ReplacementCleanup}: it is deleted once the stack update commits, after the resources that
 * referenced it (a CloudFront distribution, an API Gateway domain) moved to the new one, because ACM
 * refuses to delete a certificate that is still in use. A failed update deletes the new certificate
 * and points the resource back at the old one.
 */
@ApplicationScoped
public class AcmCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(AcmCfnProvisioner.class);
    private static final Set<String> OPTION_VALUES = Set.of("ENABLED", "DISABLED");

    private static final long VALIDATION_RECORD_TTL_SECONDS = 300L;

    private final AcmService acmService;
    private final Route53Service route53Service;

    public AcmCfnProvisioner(AcmService acmService, Route53Service route53Service) {
        this.acmService = acmService;
        this.route53Service = route53Service;
    }

    /** A {@code DomainValidationOptions} entry that names the hosted zone to hold its validation record. */
    private record ZonedDomain(String domainName, String hostedZoneId) { }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CertificateManager::Certificate");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            // The rollback undoes this update; only ContinueUpdateRollback retries the delete the
            // last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        String domainName = ctx.resolveOptional(props, "DomainName");
        if (domainName == null || domainName.isBlank()) {
            throw new AwsException("ValidationError", "AWS::CertificateManager::Certificate requires DomainName", 400);
        }
        List<String> sans = ctx.resolveStringList(props, "SubjectAlternativeNames");
        String method = ctx.resolveOptional(props, "ValidationMethod");
        ValidationMethod validationMethod = method == null
                ? ValidationMethod.DNS
                : ValidationMethod.requestable(method);
        String algorithmName = presentOrNull(ctx.resolveOptional(props, "KeyAlgorithm"));
        KeyAlgorithm keyAlgorithm = KeyAlgorithm.fromAwsName(algorithmName);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String export = optionValue(ctx, props, "CertificateExport", "DISABLED");
        String transparencyLogging = optionValue(ctx, props, "CertificateTransparencyLoggingPreference", "ENABLED");
        CertificateOptions options = new CertificateOptions(transparencyLogging, export);
        String authority = presentOrNull(ctx.resolveOptional(props, "CertificateAuthorityArn"));
        AmazonN2 amazonN2 = AmazonN2.requested(presentOrNull(ctx.resolveOptional(props, "RootHierarchyType")),
                presentOrNull(ctx.resolveOptional(props, "CertificateUsage")));
        List<ZonedDomain> zoned = zonedDomains(ctx, props, domainName, sans, validationMethod);

        // DomainName, SubjectAlternativeNames, KeyAlgorithm, CertificateExport, CertificateAuthorityArn,
        // RootHierarchyType and CertificateUsage are createOnly in the schema: a change to any of them
        // replaces the certificate, and the previous one is left to ReplacementCleanup. Anything else
        // updates in place.
        Certificate existing = ctx.isUpdate() ? findExisting(ctx.priorPhysicalId(), ctx.region()) : null;
        String arn;
        if (existing != null && sameCreateOnlyProperties(existing, domainName, sans, keyAlgorithm, export)
                && Objects.equals(authority, presentOrNull(existing.getCertAuthorityArn()))
                && Objects.equals(amazonN2, existing.getAmazonN2())) {
            arn = existing.getArn();
            // A reused certificate still inside its validation wait is completed first, as a new
            // one is, so the stack does not move on with it pending.
            acmService.completeValidation(arn, ctx.region());
            if (!ctx.leaves(r.getResourceType(), props, "DomainValidationOptions")) {
                publishValidationRecords(r, arn, zoned, ctx);
            }
            MovedTags.move(r, props, ctx, arn, this::tagCalls);
            // What the update leaves is not written again: it may have been changed outside the stack since.
            if (!ctx.leaves(r.getResourceType(), props, "CertificateTransparencyLoggingPreference")) {
                reconcileTransparencyLogging(existing, transparencyLogging, ctx.region());
            }
        } else {
            requireAlgorithmByItsName(algorithmName);
            ctx.requireCreate(r, props, existing != null);
            Certificate requested = acmService.requestCertificate(domainName, sans, validationMethod, null,
                    keyAlgorithm, authority, options, tags, Map.of(), amazonN2, ctx.region());
            arn = requested.getArn();
            // CloudFormation holds this resource until the certificate is issued and a stack's
            // dependents (a listener, a distribution) are only created after that, which this
            // engine, creating resources in one step, stands in for by completing validation.
            try {
                if (requested.getStatus() == CertificateStatus.FAILED) {
                    throw new AwsException("ValidationError", "The certificate for " + domainName
                            + " was not issued: " + requested.getFailureReason(), 400);
                }
                acmService.completeValidation(arn, ctx.region());
                publishValidationRecords(r, arn, zoned, ctx);
            } catch (RuntimeException e) {
                // No physical id is recorded yet, so a rollback could not find this certificate.
                CfnDeletes.safeDelete("certificate", arn,
                        () -> acmService.deleteCertificate(arn, ctx.region()), "ResourceNotFoundException");
                throw e;
            }
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("CertificateArn", arn);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("certificate", physicalId,
                () -> acmService.deleteCertificate(physicalId, region), "ResourceNotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    /**
     * The {@code DomainValidationOptions} entries that carry a {@code HostedZoneId}, checked before any
     * certificate is requested: DNS validation only, a domain the certificate is for, and a hosted zone
     * of the caller's account that exists (Route 53 answers {@code NoSuchHostedZone} for one that is
     * missing or another account's).
     */
    private List<ZonedDomain> zonedDomains(ProvisionContext ctx, JsonNode props, String domainName,
                                           List<String> sans, ValidationMethod validationMethod) {
        List<ZonedDomain> zoned = new ArrayList<>();
        JsonNode options = props.has("DomainValidationOptions")
                ? ctx.engine().resolveNodeOmittingNoValue(props.get("DomainValidationOptions")) : null;
        if (options == null || !options.isArray()) {
            return zoned;
        }
        Set<String> certificateNames = new HashSet<>();
        certificateNames.add(domainName.toLowerCase(Locale.ROOT));
        sans.forEach(san -> certificateNames.add(san.toLowerCase(Locale.ROOT)));
        for (JsonNode option : options) {
            String zoneId = JsonNodes.asText(option.path("HostedZoneId"), null);
            if (zoneId == null || zoneId.isBlank()) {
                continue;
            }
            String optionDomain = JsonNodes.asText(option.path("DomainName"), null);
            if (optionDomain == null || optionDomain.isBlank()) {
                throw new AwsException("ValidationError",
                        "AWS::CertificateManager::Certificate DomainValidationOptions with a HostedZoneId requires DomainName", 400);
            }
            if (!certificateNames.contains(optionDomain.toLowerCase(Locale.ROOT))) {
                throw new AwsException("ValidationError", "AWS::CertificateManager::Certificate DomainValidationOptions names "
                        + optionDomain + ", which is neither DomainName nor one of SubjectAlternativeNames", 400);
            }
            zoned.add(new ZonedDomain(optionDomain, zoneId));
        }
        if (!zoned.isEmpty() && validationMethod != ValidationMethod.DNS) {
            throw new AwsException("ValidationError",
                    "AWS::CertificateManager::Certificate HostedZoneId can be used only when ValidationMethod is DNS", 400);
        }
        Set<String> zoneIds = new LinkedHashSet<>();
        zoned.forEach(domain -> zoneIds.add(domain.hostedZoneId()));
        zoneIds.forEach(route53Service::getHostedZone);
        return zoned;
    }

    /**
     * Writes the validation CNAME DescribeCertificate returns for each zoned domain into its hosted zone.
     * A domain and its wildcard have the same record, so one is written per zone and name; an UPSERT keeps
     * a reused certificate's repeat harmless. The type's create handler lists {@code route53:ChangeResourceRecordSets}
     * for it, so the stack needs that for each record.
     */
    private void publishValidationRecords(StackResource r, String arn, List<ZonedDomain> zoned,
                                          ProvisionContext ctx) {
        if (zoned.isEmpty()) {
            return;
        }
        List<DomainValidation> validations = acmService.describeCertificate(arn, ctx.region())
                .getDomainValidationOptions();
        Map<String, List<Map<String, Object>>> changesByZone = new LinkedHashMap<>();
        Set<String> written = new HashSet<>();
        for (ZonedDomain domain : zoned) {
            for (DomainValidation validation : validations == null ? List.<DomainValidation>of() : validations) {
                if (validation.resourceRecord() == null || !domain.domainName().equalsIgnoreCase(validation.domainName())
                        || !written.add(domain.hostedZoneId() + "|" + validation.resourceRecord().name())) {
                    continue;
                }
                ResourceRecordSet record = new ResourceRecordSet();
                record.setName(validation.resourceRecord().name());
                record.setType(validation.resourceRecord().type());
                record.setTtl(VALIDATION_RECORD_TTL_SECONDS);
                record.setRecords(List.of(new ResourceRecord(validation.resourceRecord().value())));
                changesByZone.computeIfAbsent(domain.hostedZoneId(), zone -> new ArrayList<>())
                        .add(Map.<String, Object>of("action", "UPSERT", "rrs", record));
            }
        }
        changesByZone.forEach((zoneId, changes) -> Route53CfnProvisioner.recordRequests(zoneId, changes)
                .forEach(request -> ctx.requireCall(r, Route53CfnProvisioner.CHANGE_RECORDS, request)));
        changesByZone.forEach((zoneId, changes) ->
                route53Service.changeResourceRecordSets(zoneId, changes, "CloudFormation ACM validation"));
    }

    private Certificate findExisting(String arn, String region) {
        try {
            return acmService.describeCertificate(arn, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Certificate {0} from the previous execution is gone, requesting a new one", arn);
            return null;
        }
    }

    private static boolean sameCreateOnlyProperties(Certificate existing, String domainName,
                                                    List<String> sans, KeyAlgorithm keyAlgorithm,
                                                    String export) {
        Set<String> desiredNames = new LinkedHashSet<>();
        desiredNames.add(domainName);
        desiredNames.addAll(sans);
        Set<String> storedNames = existing.getSubjectAlternativeNames() == null
                ? Set.of(existing.getDomainName())
                : new LinkedHashSet<>(existing.getSubjectAlternativeNames());
        return domainName.equals(existing.getDomainName())
                && desiredNames.equals(storedNames)
                && keyAlgorithm == existing.getKeyAlgorithm()
                && export.equals(storedOptions(existing).export());
    }

    /**
     * An ENABLED or DISABLED option, defaulted the way CloudFormation documents when absent. Blank
     * counts as absent: the engine resolves {@code AWS::NoValue} to an empty string.
     */
    private static String optionValue(ProvisionContext ctx, JsonNode props, String name, String defaultValue) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        if (!OPTION_VALUES.contains(value)) {
            throw new AwsException("ValidationError", "AWS::CertificateManager::Certificate " + name
                    + " must be ENABLED or DISABLED, not " + value, 400);
        }
        return value;
    }

    /**
     * A certificate is requested with the algorithm's exact name alone, which the condition key of the request holds.
     * One made earlier from another spelling stays as it is.
     */
    private static void requireAlgorithmByItsName(String name) {
        try {
            KeyAlgorithm.requested(name);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationError",
                    "AWS::CertificateManager::Certificate has no KeyAlgorithm " + name, 400);
        }
    }

    /** Blank counts as absent here too. */
    private static String presentOrNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** An imported certificate carries no options; the service reads that as the defaults, so this does too. */
    private static CertificateOptions storedOptions(Certificate existing) {
        return existing.getCertOptions() != null ? existing.getCertOptions() : CertificateOptions.defaultOptions();
    }

    /**
     * Runs after the tag reconcile, which carries the validation: this call can only fail when the
     * certificate is gone, so a rejected tag never leaves the option changed on a rolled-back update.
     * Export is never sent here: ACM refuses to change it, so a changed value replaces the certificate.
     */
    private void reconcileTransparencyLogging(Certificate existing, String desired, String region) {
        if (!desired.equals(storedOptions(existing).certificateTransparencyLoggingPreference())) {
            acmService.updateCertificateOptions(existing.getArn(), new CertificateOptions(desired, null), region);
        }
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> acmService.listTagsForCertificate(arn, region),
                keys -> acmService.removeTagsFromCertificate(arn,
                        keys.stream().map(key -> Map.of("Key", key)).toList(), region),
                tags -> acmService.addTagsToCertificate(arn, tags, region));
    }
}
