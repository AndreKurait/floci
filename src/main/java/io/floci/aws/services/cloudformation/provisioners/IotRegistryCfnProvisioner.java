package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import io.floci.aws.services.iot.IotResourceType;
import io.floci.aws.services.iot.IotService;
import io.floci.aws.services.iot.model.IotCertificate;
import io.floci.aws.services.iot.model.IotThingGroup;
import io.floci.aws.services.iot.model.IotThingType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AWS IoT thing groups and types, device certificates, and what a certificate is attached to. The policies, things and
 * topic rules are {@link IotCfnProvisioner}'s.
 *
 * <p>A physical ID is the name of a group or type, the ID of a certificate, or both names of an attachment.
 */
@ApplicationScoped
public class IotRegistryCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String THING_GROUP = "AWS::IoT::ThingGroup";
    private static final String THING_TYPE = "AWS::IoT::ThingType";
    private static final String CERTIFICATE = "AWS::IoT::Certificate";
    private static final String POLICY_ATTACHMENT = "AWS::IoT::PolicyPrincipalAttachment";
    private static final String THING_ATTACHMENT = "AWS::IoT::ThingPrincipalAttachment";
    private static final String DEPRECATE = "iot:DeprecateThingType";
    private static final String UPDATE_CERTIFICATE = "iot:UpdateCertificate";
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final String ACTIVE = "ACTIVE";
    private static final String INACTIVE = "INACTIVE";
    private static final String SNI_ONLY = "SNI_ONLY";
    private static final char SEPARATOR = '|';
    private static final int NAME_MAX = 128;
    /** The keys of a thing group's attributes are the template's own. */
    private static final ApiShapeConverter.Rules API_NAMES =
            new ApiShapeConverter.Rules(Map.of(), Set.of("Attributes"), Set.of(), true);

    private final IotService iot;
    private final CfnResourceAccess access;

    @Inject
    public IotRegistryCfnProvisioner(IotService iot, CfnResourceAccess access) {
        this.iot = iot;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(THING_GROUP, THING_TYPE, CERTIFICATE, POLICY_ATTACHMENT, THING_ATTACHMENT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case THING_GROUP -> thingGroup(r, props, values, tags, creates, ctx);
            case THING_TYPE -> thingType(r, values, tags, creates, ctx);
            case CERTIFICATE -> certificate(r, values, creates, ctx);
            case POLICY_ATTACHMENT -> policyAttachment(r, values, creates, ctx);
            case THING_ATTACHMENT -> thingAttachment(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** Each request is asked for itself: the check of the handler takes the right to a group of the other kind too. */
    private void thingGroup(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                            boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String query = text(values, "QueryString");
        ObjectNode request = MAPPER.createObjectNode();
        request.set("thingGroupProperties",
                ApiShapeConverter.convert(structure(values, "ThingGroupProperties"), API_NAMES));
        if (query != null) {
            request.put("queryString", query);
        }
        if (creates) {
            String name = name(r, text(values, "ThingGroupName"), ctx);
            // The call answers with a group of this name that has the same properties, as if it had made it.
            if (exists(() -> iot.describeThingGroup(name, region))) {
                throw CfnExceptions.alreadyExists(THING_GROUP, name);
            }
            withTags(request, tags);
            ctx.requireCall(r, query == null ? "iot:CreateThingGroup" : "iot:CreateDynamicThingGroup",
                    request.deepCopy().put("thingGroupName", name));
            if (query == null) {
                iot.createThingGroup(name, request.path("thingGroupProperties"), tags, region);
            } else {
                iot.createDynamicThingGroup(name, request, region);
            }
            r.setPhysicalId(name);
        } else {
            String name = r.getPhysicalId();
            Kind properties = ctx.changes(THING_GROUP, props).kindOf("ThingGroupProperties");
            if (properties != null && properties != Kind.UNCHANGED) {
                ctx.requireUpdateCall(r, query == null ? "iot:UpdateThingGroup" : "iot:UpdateDynamicThingGroup",
                        named("thingGroupName", name));
            }
            // Refused for a group of the other kind: AWS turns none into the other.
            change(r, iot.describeThingGroup(name, region).getThingGroupArn(), tags, ctx, () -> {
                if (query == null) {
                    iot.updateThingGroup(name, request.path("thingGroupProperties"), null, region);
                } else {
                    iot.updateDynamicThingGroup(name, request, null, region);
                }
            });
        }
        IotThingGroup group = iot.describeThingGroup(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", group.getThingGroupArn());
        r.getAttributes().put("Id", group.getThingGroupId());
    }

    /** Of a type that is there, only the deprecation and the tags change, as on AWS. */
    private void thingType(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                           ProvisionContext ctx) {
        String region = ctx.region();
        Boolean deprecated = flag(values, "DeprecateThingType");
        if (creates) {
            String name = name(r, text(values, "ThingTypeName"), ctx);
            if (exists(() -> iot.describeThingType(name, region))) {
                throw CfnExceptions.alreadyExists(THING_TYPE, name);
            }
            iot.createThingType(name, ApiShapeConverter.convert(structure(values, "ThingTypeProperties"), API_NAMES),
                    tags, region);
            r.setPhysicalId(name);
            if (Boolean.TRUE.equals(deprecated)) {
                ctx.requireCall(r, DEPRECATE, named("thingTypeName", name));
                deprecate(name, true, region);
            }
        } else {
            IotThingType held = iot.describeThingType(r.getPhysicalId(), region);
            if (deprecated != null && deprecated != held.isDeprecated()) {
                ctx.requireCall(r, DEPRECATE, named("thingTypeName", r.getPhysicalId()));
            }
            change(r, held.getThingTypeArn(), tags, ctx, () -> deprecate(r.getPhysicalId(), deprecated, region));
        }
        IotThingType type = iot.describeThingType(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", type.getThingTypeArn());
        r.getAttributes().put("Id", type.getThingTypeId());
    }

    private void deprecate(String name, Boolean deprecated, String region) {
        if (deprecated != null && deprecated != iot.describeThingType(name, region).isDeprecated()) {
            iot.deprecateThingType(name, !deprecated, region);
        }
    }

    private void certificate(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String status = text(values, "Status");
        if (creates) {
            IotCertificate made = newCertificate(r, values, status, ctx);
            r.setPhysicalId(made.getCertificateId());
            if (!made.getStatus().equals(status)) {
                iot.updateCertificate(r.getPhysicalId(), status, region);
            }
        } else {
            change(r, null, Map.of(), ctx, () -> iot.updateCertificate(r.getPhysicalId(), status, region));
        }
        r.getAttributes().put("Arn", iot.describeCertificate(r.getPhysicalId(), region).getCertificateArn());
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    private IotCertificate newCertificate(StackResource r, JsonNode values, String status, ProvisionContext ctx) {
        String region = ctx.region();
        String signingRequest = text(values, "CertificateSigningRequest");
        String pem = text(values, "CertificatePem");
        String issuer = text(values, "CACertificatePem");
        boolean sniOnly = SNI_ONLY.equals(text(values, "CertificateMode"));
        if (signingRequest != null && pem == null && issuer == null && !sniOnly) {
            ctx.requireCall(r, "iot:CreateCertificateFromCsr", MAPPER.createObjectNode());
            return iot.createCertificateFromCsr(signingRequest, ACTIVE.equals(status), region);
        }
        if (signingRequest == null && pem != null && sniOnly == (issuer == null)) {
            ctx.requireCall(r, sniOnly ? "iot:RegisterCertificateWithoutCA" : "iot:RegisterCertificate",
                    MAPPER.createObjectNode());
            return sniOnly ? iot.registerCertificateWithoutCa(pem, status, region)
                    : iot.registerCertificate(pem, issuer, status, region);
        }
        throw new AwsException("InvalidRequest", "A certificate needs a CertificateSigningRequest, or a CertificatePem"
                + " with its CACertificatePem, or a CertificatePem with the CertificateMode SNI_ONLY.", 400);
    }

    private void policyAttachment(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (!creates) {
            return;
        }
        String policy = text(values, "PolicyName");
        String principal = principal(values);
        String id = policy + SEPARATOR + principal;
        if (iot.listTargetsForPolicy(policy, ctx.region()).contains(principal)) {
            throw CfnExceptions.alreadyExists(POLICY_ATTACHMENT, id);
        }
        ctx.requireCall(r, "iot:AttachPrincipalPolicy", named("policyName", policy).put("principal", principal));
        iot.attachPolicy(policy, principal, ctx.region());
        r.setPhysicalId(id);
    }

    /** A certificate or an Amazon Cognito ID, as CloudFormation documents for both attachments, and no thing group. */
    private static String principal(JsonNode values) {
        String principal = text(values, "Principal");
        if (AwsArnUtils.isArn(principal)
                && !AwsArnUtils.isArnFor(principal, "iot", IotResourceType.CERTIFICATE.stem())) {
            throw new AwsException("InvalidRequest",
                    "Principal must be the ARN of a certificate or an Amazon Cognito ID.", 400);
        }
        return principal;
    }

    private void thingAttachment(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (!creates) {
            return;
        }
        String thing = text(values, "ThingName");
        String principal = principal(values);
        String id = thing + SEPARATOR + principal;
        if (iot.listThingPrincipals(thing, ctx.region()).contains(principal)) {
            throw CfnExceptions.alreadyExists(THING_ATTACHMENT, id);
        }
        ctx.requireCall(r, "iot:AttachThingPrincipal", named("thingName", thing).put("principal", principal));
        iot.attachThingPrincipal(thing, principal, ctx.region());
        r.setPhysicalId(id);
    }

    private static String name(StackResource r, String named, ProvisionContext ctx) {
        return named != null ? named : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
    }

    static ObjectNode withTags(ObjectNode request, Map<String, String> tags) {
        tags.forEach((key, value) -> request.withArray("tags").addObject().put("Key", key).put("Value", value));
        return request;
    }

    private static ObjectNode named(String member, String name) {
        return MAPPER.createObjectNode().put(member, name);
    }

    private static boolean exists(Runnable describe) {
        try {
            describe.run();
            return true;
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case THING_GROUP -> iot.describeThingGroup(physicalId, region);
            case THING_TYPE -> iot.describeThingType(physicalId, region);
            default -> MAPPER.createObjectNode().put("status", iot.describeCertificate(physicalId, region).getStatus());
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case THING_GROUP -> iot.restoreThingGroup(MAPPER.convertValue(held, IotThingGroup.class), region);
            case THING_TYPE -> deprecate(physicalId,
                    MAPPER.convertValue(held, IotThingType.class).isDeprecated(), region);
            default -> iot.updateCertificate(physicalId, text(held, "status"), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return iot.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        iot.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        iot.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String first = physicalId.substring(0, Math.max(physicalId.indexOf(SEPARATOR), 0));
        String principal = physicalId.substring(physicalId.indexOf(SEPARATOR) + 1);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case THING_GROUP -> {
                    if (iot.describeThingGroup(physicalId, region).dynamic()) {
                        access.require("iot:DeleteDynamicThingGroup", named("thingGroupName", physicalId), region);
                        iot.deleteDynamicThingGroup(physicalId, null, region);
                    } else {
                        access.require("iot:DeleteThingGroup", named("thingGroupName", physicalId), region);
                        iot.deleteThingGroup(physicalId, region);
                    }
                }
                case THING_TYPE -> iot.deleteThingType(physicalId, region);
                case CERTIFICATE -> {
                    if (ACTIVE.equals(iot.describeCertificate(physicalId, region).getStatus())) {
                        access.require(UPDATE_CERTIFICATE, named("certificateId", physicalId), region);
                        iot.updateCertificate(physicalId, INACTIVE, region);
                    }
                    iot.deleteCertificate(physicalId, region);
                }
                case POLICY_ATTACHMENT -> {
                    access.require("iot:DetachPrincipalPolicy",
                            named("policyName", first).put("principal", principal), region);
                    iot.detachPolicy(first, principal, region);
                }
                default -> {
                    access.require("iot:DetachThingPrincipal",
                            named("thingName", first).put("principal", principal), region);
                    iot.detachThingPrincipal(first, principal, region);
                }
            }
        }, NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
