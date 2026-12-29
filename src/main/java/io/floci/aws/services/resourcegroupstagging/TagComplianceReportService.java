package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CsvFields;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.resourcegroupstagging.TagPolicyService.CheckedResource;
import io.floci.aws.services.resourcegroupstagging.model.ComplianceReport;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Writes the organization's tag compliance to a bucket, as a CSV file with a line for each tagged resource. */
@ApplicationScoped
public class TagComplianceReportService {

    private static final Logger LOG = Logger.getLogger(TagComplianceReportService.class);
    /** The header of the report AWS shows in https://media.amazonwebservices.com/blog/2019/tag_report_1.png. */
    private static final List<String> COLUMNS = List.of("AccountId", "Region", "ResourceType", "ComplianceStatus",
            "NoncompliantKeys", "KeysWithNoncompliantValues", "ResourceARN");
    private static final String REPORT = "report";
    /** "NO REPORT - No report was generated in the last 90 days" (API Reference). */
    private static final Duration REPORT_LIFETIME = Duration.ofDays(90);

    private final AccountAwareStorageBackend<ComplianceReport> reports;
    private final OrganizationsService organizations;
    private final TagPolicyService tagPolicies;
    private final S3Service s3Service;
    private final IamEnforcementFilter enforcement;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public TagComplianceReportService(StorageFactory storageFactory, OrganizationsService organizations,
                                      TagPolicyService tagPolicies, S3Service s3Service,
                                      IamEnforcementFilter enforcement, RegionResolver regionResolver, Clock clock) {
        this.reports = storageFactory.create("tagging", "tagging-compliance-reports.json",
                new TypeReference<Map<String, ComplianceReport>>() {});
        this.organizations = organizations;
        this.tagPolicies = tagPolicies;
        this.s3Service = s3Service;
        this.enforcement = enforcement;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** Writes the report before it returns, so its status is never {@code RUNNING}. */
    public void start(JsonNode request, String region) {
        TaggingRequestShapes.check("StartReportCreation", request);
        String caller = regionResolver.getAccountId();
        tagPolicies.requireTagPolicies(caller, region);
        tagPolicies.requireAttachedPolicy(caller);
        String bucket = JsonNodes.asText(request.path("S3Bucket"));
        if (!s3Service.ownsBucket(bucket) || !s3Service.findBucketRegion(bucket).equals(Optional.of(region))) {
            throw new AwsException("InvalidParameterException", "The Amazon S3 bucket " + bucket
                    + " must be a bucket of the account in " + region + ".", 400);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        String organization = organizations.describeOrganization(caller).getId();
        String key = "AwsTagPolicies/" + organization + "/" + now + "/report.csv";
        requireDelivery(bucket, key, organization);
        String error = null;
        try {
            deliver(caller, region, bucket, key, csv(tagPolicies.checkedResources(caller)));
        } catch (AwsException e) {
            LOG.warnv("Could not write the tag compliance report {0} to {1}: {2}", key, bucket, e.getMessage());
            error = e.getMessage();
        }
        reports.putForAccount(caller, REPORT, new ComplianceReport(organization, "s3://" + bucket + "/" + key,
                now.getEpochSecond(), error));
    }

    /**
     * Refuses a caller who may not deliver the report: "Tag Policies uses the credentials of the calling identity to
     * deliver the compliance report to the specified bucket" (Tagging AWS Resources and Tag Editor user guide, "Amazon
     * S3 bucket policy for report storage"). The write is asked for as the "copy-based delivery" the guide's policy
     * allows on a condition; it gives the folder AWS copies from, but not the bucket. The guide's {@code s3:GetObject}
     * is for that copy, which Floci does not keep.
     */
    private void requireDelivery(String bucket, String key, String organization) {
        if (!enforcement.enforces()) {
            return;
        }
        String partition = s3Service.bucketPartition(bucket);
        requireOfCaller("s3:GetBucketAcl", S3ResourceArns.bucket(partition, bucket), Map.of(), bucket);
        requireOfCaller("s3:PutObject", S3ResourceArns.object(partition, bucket, key), Map.of("s3:x-amz-copy-source",
                List.of("tag-policies/tag-policy-compliance-reports/" + organization + "/report.csv")), bucket);
    }

    /** Writes the file as the caller, by whom S3 asks for the key of an encrypted bucket. */
    private void deliver(String account, String region, String bucket, String key, byte[] file) {
        Supplier<S3Object> write = () -> s3Service.putObject(bucket, key, file, "text/csv", Map.of());
        enforcement.forwardableCaller().ifPresentOrElse(caller ->
                RequestScopes.callForwarded(account, region, caller, TagPolicyService.PRINCIPAL, write), write::get);
    }

    private void requireOfCaller(String action, String resource, Map<String, List<String>> keys, String bucket) {
        try {
            enforcement.authorizeDelegatedResource(action, resource,
                    IamEnforcementFilter.withForwardedCall(keys, TagPolicyService.PRINCIPAL));
        } catch (AwsException refused) {
            if (!"AccessDenied".equals(refused.getErrorCode())) {
                throw refused;
            }
            throw new AwsException("InvalidParameterException", "You can't access the Amazon S3 bucket " + bucket
                    + " for report storage. " + refused.getMessage(), 400);
        }
    }

    /** The last report of the caller's organization, empty when there is none of the last 90 days. */
    public Optional<ComplianceReport> last(String region) {
        String caller = regionResolver.getAccountId();
        tagPolicies.requireTagPolicies(caller, region);
        String organization = organizations.describeOrganization(caller).getId();
        long oldest = clock.instant().minus(REPORT_LIFETIME).getEpochSecond();
        return reports.getForAccount(caller, REPORT).filter(report -> report.startedAt() >= oldest
                && report.organizationId().equals(organization));
    }

    private static byte[] csv(List<CheckedResource> resources) {
        return Stream.concat(Stream.of(COLUMNS), resources.stream().map(TagComplianceReportService::fields))
                .map(fields -> fields.stream().map(CsvFields::escape).collect(Collectors.joining(",", "", "\n")))
                .collect(Collectors.joining()).getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> fields(CheckedResource resource) {
        return List.of(resource.accountId(), resource.region(), resource.type(),
                String.valueOf(resource.compliance().compliant()).toUpperCase(Locale.ROOT),
                String.join(",", resource.compliance().noncompliantKeys()),
                String.join(",", resource.compliance().keysWithNoncompliantValues()), resource.arn());
    }
}
