package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.acmpca.AcmPcaResourceType;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ACMPCA::CertificateAuthority}.
 *
 * <p>The properties become a {@code CreateCertificateAuthority} request, so the authority gets its key pair
 * and a CSR for its subject and waits in {@code PENDING_CERTIFICATE} for its certificate, which a template
 * installs with {@code AWS::ACMPCA::Certificate} and {@code AWS::ACMPCA::CertificateAuthorityActivation}
 * ({@link AcmPcaCertificateCfnProvisioner}). {@code Ref} and {@code Arn} are its ARN, and
 * {@code CertificateSigningRequest} is its CSR. {@code Tags} update in place, and so does
 * {@code RevocationConfiguration}, which is validated before any tag changes, and applied through {@code UpdateCertificateAuthority} once the
 * authority is ACTIVE or DISABLED; another value of a create-only property replaces the authority. Deletion disables an ACTIVE
 * authority first: on AWS the resource reference says to disable it before removing the resource
 * ("Otherwise, the action will fail."), which a template does with
 * {@code AWS::ACMPCA::CertificateAuthorityActivation}.
 */
@ApplicationScoped
public class AcmPcaCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(AcmPcaCfnProvisioner.class);
    private static final String TYPE = "AWS::ACMPCA::CertificateAuthority";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AcmPcaService acmPcaService;
    private final EmulatorConfig config;

    public AcmPcaCfnProvisioner(AcmPcaService acmPcaService, EmulatorConfig config) {
        this.acmPcaService = acmPcaService;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean serviceDisabled() {
        return config != null && !config.services().acmPca().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.acm-pca.enabled";
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        ObjectNode create = MAPPER.createObjectNode().put("CertificateAuthorityType", required(ctx, props, "Type"));
        ObjectNode configuration = create.putObject("CertificateAuthorityConfiguration")
                .put("KeyAlgorithm", required(ctx, props, "KeyAlgorithm"))
                .put("SigningAlgorithm", required(ctx, props, "SigningAlgorithm"));
        if (!props.has("Subject")) {
            throw new AwsException("ValidationError", TYPE + " requires Subject", 400);
        }
        configuration.set("Subject", ctx.engine().resolveNodeOmittingNoValue(props.get("Subject")));
        if (props.has("CsrExtensions")) {
            configuration.set("CsrExtensions", ctx.engine().resolveNodeOmittingNoValue(props.get("CsrExtensions")));
        }
        putOptional(create, "KeyStorageSecurityStandard", ctx.resolveOptional(props, "KeyStorageSecurityStandard"));
        putOptional(create, "UsageMode", ctx.resolveOptional(props, "UsageMode"));
        if (props.has("ServiceAffiliation")) {
            create.set("ServiceAffiliation", ctx.engine().resolveNodeOmittingNoValue(props.get("ServiceAffiliation")));
        }
        JsonNode revocation = props.has("RevocationConfiguration")
                ? ctx.engine().resolveNodeOmittingNoValue(props.get("RevocationConfiguration")) : null;
        if (revocation != null) {
            create.set("RevocationConfiguration", revocation);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (!tags.isEmpty()) {
            create.set("Tags", tagList(tags));
        }

        JsonNode existing = ctx.isUpdate() ? findExisting(ctx.priorPhysicalId(), ctx.region()) : null;
        String arn;
        if (existing != null && !"DELETED".equals(existing.path("Status").asString())
                && !ctx.changes(TYPE, props).requiresReplacement()
                && sameCreateOnlyProperties(existing, create)) {
            arn = existing.path("Arn").asString();
            Map<String, String> kept = withoutOwnId(tags, arn);
            acmPcaService.validateRevocationConfiguration(create);
            snapshotTags(r, arn, ctx.region());
            if (!ctx.leavesTags(r)) {
                reconcileTags(arn, kept, ctx.region());
            }
            if (revocation != null && !ctx.leaves(TYPE, props, "RevocationConfiguration")
                    && Set.of("ACTIVE", "DISABLED").contains(existing.path("Status").asString())) {
                ObjectNode update = request(arn);
                update.set("RevocationConfiguration", revocation);
                acmPcaService.update(update, ctx.region());
            }
        } else {
            ctx.requireCreate(r, props, existing != null && !"DELETED".equals(existing.path("Status").asString()));
            arn = acmPcaService.create(create, ctx.region()).path("CertificateAuthorityArn").asString();
            r.getAttributes().remove(CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR);
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
        ReplacementCleanup.record(r, ctx, attributesBefore);
        r.getAttributes().put("CertificateSigningRequest", acmPcaService.csr(request(arn), ctx.region()).path("Csr").asString());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("certificate authority", physicalId, () -> {
            String status = acmPcaService.describe(request(physicalId), region)
                    .path("CertificateAuthority").path("Status").asString();
            if ("DELETED".equals(status)) {
                return;
            }
            if ("ACTIVE".equals(status)) {
                acmPcaService.update(request(physicalId).put("Status", "DISABLED"), region);
            }
            acmPcaService.delete(request(physicalId), region);
        }, "ResourceNotFoundException");
    }

    private JsonNode findExisting(String arn, String region) {
        if (arn == null) {
            return null;
        }
        try {
            return acmPcaService.describe(request(arn), region).path("CertificateAuthority");
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode()) && !"InvalidArnException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Certificate authority {0} from the previous execution is gone, creating a new one", arn);
            return null;
        }
    }

    /** Type, KeyAlgorithm, SigningAlgorithm, Subject, KeyStorageSecurityStandard and UsageMode, with their defaults. */
    private static boolean sameCreateOnlyProperties(JsonNode existing, ObjectNode desired) {
        JsonNode stored = existing.path("CertificateAuthorityConfiguration");
        JsonNode wanted = desired.path("CertificateAuthorityConfiguration");
        return desired.path("CertificateAuthorityType").asString().equals(existing.path("Type").asString())
                && wanted.path("KeyAlgorithm").asString().equals(stored.path("KeyAlgorithm").asString())
                && wanted.path("SigningAlgorithm").asString().equals(stored.path("SigningAlgorithm").asString())
                && wanted.path("Subject").equals(stored.path("Subject"))
                && desired.path("KeyStorageSecurityStandard").asString("FIPS_140_2_LEVEL_3_OR_HIGHER")
                        .equals(existing.path("KeyStorageSecurityStandard").asString("FIPS_140_2_LEVEL_3_OR_HIGHER"))
                && desired.path("UsageMode").asString("GENERAL_PURPOSE").equals(existing.path("UsageMode").asString());
    }

    /** The tags to set on an authority that stays, without the reserved one that gave it the id it has. */
    private static Map<String, String> withoutOwnId(Map<String, String> tags, String arn) {
        Map<String, String> kept = new LinkedHashMap<>(tags);
        String id = kept.remove(ReservedTags.OVERRIDE_ID_KEY);
        if (id != null && !AwsArnUtils.parse(arn).resource()
                .equals(AcmPcaResourceType.CERTIFICATE_AUTHORITY.prefix() + id)) {
            throw new AwsException("ValidationError", "The id override of a certificate authority cannot be changed.",
                    400);
        }
        return kept;
    }

    private void snapshotTags(StackResource resource, String arn, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("arn", arn).put("region", region);
        Map<String, String> current = currentTags(arn, region);
        CfnRollback.putTagSnapshot(snapshot, current.keySet(), current);
        resource.getAttributes().put(CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR, snapshot.toString());
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR)
                || ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        reconcileTags(snapshot.path("arn").asString(), CfnRollback.snapshotTags(snapshot),
                snapshot.path("region").asString());
        clearUpdate(resource);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(CfnRollback.ACM_PCA_TAGS_SNAPSHOT_ATTR);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    private Map<String, String> currentTags(String arn, String region) {
        Map<String, String> current = new LinkedHashMap<>();
        for (JsonNode tag : acmPcaService.listTags(request(arn), region).path("Tags")) {
            current.put(tag.path("Key").asString(), tag.path("Value").asString());
        }
        return current;
    }

    private void reconcileTags(String arn, Map<String, String> desired, String region) {
        Map<String, String> current = currentTags(arn, region);
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            ArrayNode keys = MAPPER.createArrayNode();
            stale.forEach(key -> keys.addObject().put("Key", key));
            ObjectNode untag = request(arn);
            untag.set("Tags", keys);
            acmPcaService.untag(untag, region);
        }
        if (!desired.isEmpty() && !desired.equals(current)) {
            ObjectNode tag = request(arn);
            tag.set("Tags", tagList(desired));
            acmPcaService.tag(tag, region);
        }
    }

    private static String required(ProvisionContext ctx, JsonNode props, String name) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires " + name, 400);
        }
        return value;
    }

    /** Blank counts as absent: the engine resolves {@code AWS::NoValue} to an empty string. */
    private static void putOptional(ObjectNode request, String field, String value) {
        if (value != null && !value.isBlank()) {
            request.put(field, value);
        }
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    private static ObjectNode request(String arn) {
        return MAPPER.createObjectNode().put("CertificateAuthorityArn", arn);
    }
}
