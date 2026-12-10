package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::SSO::Instance}: an account instance of IAM Identity Center,
 * created through SSO Admin's {@code CreateInstance} and removed through {@code DeleteInstance}. Without it
 * the type fell through to the generic stub, so a stack reported CREATE_COMPLETE while the account had no
 * instance.
 *
 * <p>The physical id, and so {@code Ref}, is the instance ARN, the schema's primary identifier.
 * {@code Fn::GetAtt} exposes the schema's read-only {@code InstanceArn}, {@code IdentityStoreId},
 * {@code OwnerAccountId} and {@code Status}. Every writable property ({@code Name}, {@code Tags}) updates in
 * place, as the schema lists no create-only property: a changed name through {@code UpdateInstance}, and the
 * tags driven to the template's set through {@code TagResource} and {@code UntagResource}. A name the template
 * drops keeps the instance's current name, as {@code UpdateInstance} cannot clear one.
 */
@ApplicationScoped
public class SsoInstanceCfnProvisioner implements CfnResourceProvisioner {

    static final String TYPE = "AWS::SSO::Instance";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SsoAdminService ssoAdminService;

    @Inject
    public SsoInstanceCfnProvisioner(SsoAdminService ssoAdminService) {
        this.ssoAdminService = ssoAdminService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptionalWritten(props, "Name");
        boolean hasTags = props != null && props.has("Tags");
        JsonNode tagsNode = hasTags ? ctx.engine().resolveNode(props.get("Tags")) : null;
        boolean tagsResolvable = !hasTags || (tagsNode != null && tagsNode.isArray());
        Map<String, String> tags = new LinkedHashMap<>();
        if (hasTags && tagsResolvable) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, ctx.engine().resolve(tag.path("Value")));
                }
            }
        }

        SsoInstance instance;
        if (ctx.isUpdate()) {
            String arn = ctx.priorPhysicalId();
            instance = ssoAdminService.describeInstance(arnRequest(arn));
            String current = ssoAdminService.instanceUpdateState(instance).name();
            if (name != null && !Objects.equals(name, current)) {
                ObjectNode update = arnRequest(arn);
                update.put("Name", name);
                ssoAdminService.updateInstance(update, ctx.accountId());
            }
            if (tagsResolvable) {
                List<String> stale = ProvisionContext.staleTagKeys(ssoAdminService.storedTags(arn), tags);
                if (!stale.isEmpty()) {
                    ObjectNode untag = MAPPER.createObjectNode();
                    untag.put("InstanceArn", arn);
                    untag.put("ResourceArn", arn);
                    ArrayNode keys = untag.putArray("TagKeys");
                    stale.forEach(keys::add);
                    ssoAdminService.untagResource(untag);
                }
                if (!tags.isEmpty()) {
                    ObjectNode tag = MAPPER.createObjectNode();
                    tag.put("InstanceArn", arn);
                    tag.put("ResourceArn", arn);
                    tag.set("Tags", tagList(tags));
                    ssoAdminService.tagResource(tag);
                }
            }
        } else {
            ObjectNode create = MAPPER.createObjectNode();
            if (name != null) {
                create.put("Name", name);
            }
            if (!tags.isEmpty()) {
                create.set("Tags", tagList(tags));
            }
            instance = ssoAdminService.createInstance(create, ctx.accountId(), ctx.region());
        }
        r.setPhysicalId(instance.instanceArn());
        r.getAttributes().put("InstanceArn", instance.instanceArn());
        r.getAttributes().put("IdentityStoreId", instance.identityStoreId());
        r.getAttributes().put("OwnerAccountId", instance.ownerAccountId());
        r.getAttributes().put("Status", instance.status());
    }

    @Override
    public void delete(StackResource resource, String region) {
        String arn = resource.getPhysicalId();
        String owner = resource.getAttributes() == null ? null : resource.getAttributes().get("OwnerAccountId");
        CfnDeletes.safeDelete("IAM Identity Center instance", arn, () -> {
            // DeleteInstance answers AccessDenied for an instance it cannot find, the same as for one another
            // account owns, so the read tells "already gone" apart from a real refusal.
            SsoInstance instance = ssoAdminService.describeInstance(arnRequest(arn));
            ssoAdminService.deleteInstance(arnRequest(arn), owner != null ? owner : instance.ownerAccountId());
        }, "ResourceNotFoundException");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        StackResource resource = new StackResource();
        resource.setResourceType(resourceType);
        resource.setPhysicalId(physicalId);
        resource.setAttributes(new LinkedHashMap<>());
        delete(resource, region);
    }

    private static ObjectNode arnRequest(String arn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("InstanceArn", arn);
        return request;
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }
}
