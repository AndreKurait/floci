package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CfnS3Documents.Location;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2TrustStores;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.elbv2.model.TrustStoreRevocation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions the trust stores of load balancer listeners and their revocation lists. The bundle and the lists are read
 * from Amazon S3 for who the stack operation acts as. {@code Ref} of a revocation returns the ARN of its trust store,
 * so the physical ID here has the IDs of its lists in front of it, separated by commas.
 */
@ApplicationScoped
public class ElbV2TrustStoreCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String STORE = "AWS::ElasticLoadBalancingV2::TrustStore";
    private static final String REVOCATION = "AWS::ElasticLoadBalancingV2::TrustStoreRevocation";
    private static final String BUNDLE = "bundle";
    private static final int MAX_NAME_LENGTH = 32;

    private final ElbV2Service elb;
    private final ElbV2TrustStores trustStores;
    private final CfnS3Documents documents;

    @Inject
    public ElbV2TrustStoreCfnProvisioner(ElbV2Service elb, ElbV2TrustStores trustStores, CfnS3Documents documents) {
        this.elb = elb;
        this.trustStores = trustStores;
        this.documents = documents;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(STORE, REVOCATION);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(STORE, Set.of("NumberOfCaCertificates"), REVOCATION, Set.of("RevocationId"));
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(REVOCATION, Set.of("TrustStoreRevocations"));
    }

    @Override
    public String referenceValue(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case STORE -> provisionStore(r, props, ctx);
            case REVOCATION -> provisionRevocation(r, props, ctx);
            default -> throw new IllegalArgumentException("Unexpected resource type " + r.getResourceType());
        }
    }

    private void provisionStore(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(STORE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Location bundle = location(STORE, text(values, "CaCertificatesBundleS3Bucket"),
                text(values, "CaCertificatesBundleS3Key"), text(values, "CaCertificatesBundleS3ObjectVersion"));
        String region = ctx.region();
        if (creates) {
            ctx.requireCreate(r, props);
            String name = values.hasNonNull("Name") ? text(values, "Name")
                    : ctx.generatePhysicalName(r.getLogicalId(), MAX_NAME_LENGTH, false,
                            generated -> generated.replaceAll("-{2,}", "-"));
            create(STORE, name, "DuplicateTrustStoreName", () -> r.setPhysicalId(
                    elb.createTrustStore(region, name, documents.read(bundle, region), tags).trustStoreArn()));
        } else {
            boolean rewrites = !ctx.leavesAllBut(STORE, props, "Tags");
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    trustStores.replaceBundle(region, r.getPhysicalId(), documents.read(bundle, region));
                }
            });
        }
        TrustStore store = trustStores.require(region, r.getPhysicalId());
        r.getAttributes().put("TrustStoreArn", store.trustStoreArn());
        r.getAttributes().put("Status", TrustStore.ACTIVE);
        r.getAttributes().put("NumberOfCaCertificates", String.valueOf(store.numberOfCaCertificates()));
        settle(r, tags, digest);
    }

    /** Both properties are create-only. */
    private void provisionRevocation(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        if (ctx.isUpdate() && !stub && !ctx.changes(REVOCATION, props).requiresReplacement()) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String arn = text(values, "TrustStoreArn");
        if (arn == null || values.path("RevocationContents").isEmpty()) {
            throw new AwsException("ValidationError", REVOCATION + " requires TrustStoreArn and RevocationContents.", 400);
        }
        ctx.requireCreate(r, props);
        List<String> lists = new ArrayList<>();
        for (JsonNode content : values.path("RevocationContents")) {
            String type = text(content, "RevocationType");
            if (type != null && !ElbV2TrustStores.CRL.equals(type)) {
                throw new AwsException("ValidationError", "The RevocationType of a trust store revocation must be CRL.", 400);
            }
            lists.add(documents.read(location(REVOCATION, text(content, "S3Bucket"), text(content, "S3Key"),
                    text(content, "S3ObjectVersion")), ctx.region()));
        }
        List<TrustStoreRevocation> added = trustStores.addRevocations(ctx.region(), arn, lists);
        r.setPhysicalId(added.stream().map(list -> String.valueOf(list.revocationId()))
                .collect(Collectors.joining(",")) + "|" + arn);
        ArrayNode described = MAPPER.createArrayNode();
        added.forEach(list -> described.addObject().put("TrustStoreArn", arn)
                .put("RevocationId", String.valueOf(list.revocationId())).put("RevocationType", list.revocationType())
                .put("NumberOfRevokedEntries", list.numberOfRevokedEntries()));
        r.getAttributes().put("RevocationId", String.valueOf(added.getFirst().revocationId()));
        r.getAttributes().put("TrustStoreRevocations", described.toString());
    }

    private static Location location(String type, String bucket, String key, String version) {
        if (bucket == null || bucket.isBlank() || key == null || key.isBlank()) {
            throw new AwsException("ValidationError", type + " requires the S3 bucket and key of its file.", 400);
        }
        return new Location(bucket, key, version == null || version.isBlank() ? null : version);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (STORE.equals(resourceType)) {
            CfnDeletes.safeDelete(resourceType, physicalId, () -> elb.deleteTrustStore(region, physicalId),
                    "TrustStoreNotFound");
            return;
        }
        String arn = referenceValue(physicalId);
        for (String id : physicalId.substring(0, physicalId.indexOf('|')).split(",")) {
            CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> trustStores.removeRevocations(region, arn, List.of(Long.valueOf(id))),
                    "TrustStoreNotFound", "RevocationIdNotFound");
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return Map.of(BUNDLE, trustStores.require(region, physicalId).caCertificatesBundle());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        String bundle = text(held, BUNDLE);
        if (!bundle.equals(trustStores.require(region, physicalId).caCertificatesBundle())) {
            trustStores.replaceBundle(region, physicalId, bundle);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        elb.requireTaggable(arn);
        return elb.describeTags(List.of(arn)).get(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        elb.addTags(List.of(arn), tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        elb.removeTags(List.of(arn), keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
