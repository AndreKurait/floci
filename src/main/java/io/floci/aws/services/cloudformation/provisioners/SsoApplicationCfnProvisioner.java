package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoApplication;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** IAM Identity Center's applications, who has access to them, and the attributes an instance controls access by. */
@ApplicationScoped
public class SsoApplicationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String APPLICATION = "AWS::SSO::Application";
    private static final String ASSIGNMENT = "AWS::SSO::ApplicationAssignment";
    private static final String ATTRIBUTES = "AWS::SSO::InstanceAccessControlAttributeConfiguration";
    private static final String CONFIGURATION = "InstanceAccessControlAttributeConfiguration";
    private static final String CONFLICT = "ConflictException";

    private final SsoAdminService sso;

    @Inject
    public SsoApplicationCfnProvisioner(SsoAdminService sso) {
        this.sso = sso;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(APPLICATION, ASSIGNMENT, ATTRIBUTES);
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
            case APPLICATION -> application(r, values, tags, creates, ctx);
            case ASSIGNMENT -> assignment(r, values, creates);
            case ATTRIBUTES -> attributes(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void application(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        ObjectNode request = take(values, "InstanceArn", "ApplicationProviderArn", "Name", "Description", "Status",
                "PortalOptions");
        if (creates) {
            request.set("Tags", listed(tags));
            r.setPhysicalId(sso.createApplication(request, ctx.accountId(), ctx.region()).applicationArn());
        } else {
            // UpdateApplication takes the sign-in options alone.
            if (request.path("PortalOptions") instanceof ObjectNode portal) {
                portal.remove("Visibility");
            }
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> sso.updateApplication(request.put("ApplicationArn", r.getPhysicalId())));
        }
        SsoApplication application = described(r.getPhysicalId());
        r.getAttributes().put("ApplicationArn", application.applicationArn());
        r.getAttributes().put("IdentityStoreArn", application.identityStoreArn());
    }

    private SsoApplication described(String arn) {
        return sso.describeApplication(MAPPER.createObjectNode().put("ApplicationArn", arn));
    }

    private void assignment(StackResource r, JsonNode values, boolean creates) {
        if (creates) {
            String id = text(values, "ApplicationArn") + "|" + text(values, "PrincipalType") + "|"
                    + text(values, "PrincipalId");
            create(ASSIGNMENT, id, CONFLICT, () -> sso.createApplicationAssignment(assigned(id)));
            r.setPhysicalId(id);
        }
    }

    private static ObjectNode assigned(String physicalId) {
        String[] parts = physicalId.split("\\|");
        return MAPPER.createObjectNode().put("ApplicationArn", parts[0]).put("PrincipalType", parts[1])
                .put("PrincipalId", parts[2]);
    }

    private void attributes(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        // The structure is what the list was given in before it had a property of its own.
        JsonNode list = values.hasNonNull("AccessControlAttributes") ? values.get("AccessControlAttributes")
                : values.path(CONFIGURATION).path("AccessControlAttributes");
        String instance = text(values, "InstanceArn");
        if (creates) {
            create(ATTRIBUTES, instance, CONFLICT, () -> sso.createInstanceAccessControlAttributeConfiguration(
                    configuration(instance, list.isArray() ? list : MAPPER.createArrayNode())));
            r.setPhysicalId(instance);
        } else if (list.isArray()) {
            change(r, null, Map.of(), ctx, () -> sso.updateInstanceAccessControlAttributeConfiguration(
                    configuration(instance, list)));
        }
    }

    private static ObjectNode configuration(String instance, JsonNode attributes) {
        ObjectNode request = MAPPER.createObjectNode().put("InstanceArn", instance);
        request.putObject(CONFIGURATION).set("AccessControlAttributes", attributes);
        return request;
    }

    private static ArrayNode listed(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (APPLICATION.equals(resourceType)) {
            return described(physicalId);
        }
        ArrayNode attributes = MAPPER.createArrayNode();
        sso.getInstanceAccessControlAttributeConfiguration(physicalId).accessControlAttributes().forEach(attribute ->
                attributes.addObject().put("Key", attribute.key()).putObject("Value").putArray("Source")
                        .add(attribute.source()));
        return configuration(physicalId, attributes);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (APPLICATION.equals(resourceType)) {
            sso.restoreApplication(MAPPER.convertValue(held, SsoApplication.class));
        } else {
            sso.updateInstanceAccessControlAttributeConfiguration(held);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return sso.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("Tags", listed(tags));
        sso.tagResource(request);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        keys.forEach(request.putArray("TagKeys")::add);
        sso.untagResource(request);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case APPLICATION -> sso.deleteApplication(physicalId);
                case ASSIGNMENT -> sso.deleteApplicationAssignment(assigned(physicalId));
                default -> sso.deleteInstanceAccessControlAttributeConfiguration(
                        MAPPER.createObjectNode().put("InstanceArn", physicalId));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
