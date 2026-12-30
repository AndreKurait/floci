package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.CreateFargateProfileRequest;
import io.floci.aws.services.eks.model.FargateProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EKS::FargateProfile} as CreateFargateProfile does. {@code Ref} is the cluster's and the
 * profile's name, {@code cluster|profile}. EKS has no operation that changes a profile, so every property but
 * {@code Tags} is create-only.
 */
@ApplicationScoped
public class EksFargateProfileCfnProvisioner extends EksMemberProvisioner {

    private static final String TYPE = "AWS::EKS::FargateProfile";
    private static final int MAX_GENERATED_NAME = 63;

    private final EksService eks;

    @Inject
    public EksFargateProfileCfnProvisioner(EksService eks) {
        this.eks = eks;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    EksService eks() {
        return eks;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Start start = start(r, ctx, ctx.changes(TYPE, props));
        JsonNode properties = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(properties, CfnUpdateRules.of(TYPE).readOnly());
        String clusterName = text(properties, "ClusterName");
        String role = text(properties, "PodExecutionRoleArn");
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        String name = name(text(properties, "FargateProfileName"), r, ctx, start);
        String id = clusterName + "|" + name;
        if (start.replaces() && id.equals(start.priorId())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        settledCluster(clusterName);
        FargateProfile live = start.keeps()
                ? found(() -> eks.describeFargateProfile(clusterName, name)).orElse(null) : null;
        if (live != null) {
            update(r, ctx, live.getFargateProfileArn(), MAPPER.createObjectNode(), tags, NOTHING);
        } else {
            CreateFargateProfileRequest request = new CreateFargateProfileRequest();
            request.setFargateProfileName(name);
            request.setPodExecutionRoleArn(role);
            request.setSubnets(texts(properties, "Subnets"));
            request.setSelectors(selectors(properties.path("Selectors")));
            request.setTags(tags);
            create(r, ctx, start, () -> {
                eks.createFargateProfile(clusterName, request);
                return id;
            }, () -> awaitActive(TYPE, id, eks.describeFargateProfile(clusterName, name),
                    () -> eks.describeFargateProfile(clusterName, name), FargateProfile::getStatus,
                    FargateProfile::getHealth));
        }
        r.getAttributes().put("Arn", eks.describeFargateProfile(clusterName, name).getFargateProfileArn());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** The declared name, or else the one the profile has when the update keeps it, or a generated one. */
    private static String name(String declared, StackResource r, ProvisionContext ctx, Start start) {
        if (declared != null) {
            return declared;
        }
        return start.keeps() ? start.priorId().substring(start.priorId().indexOf('|') + 1)
                : ctx.generatePhysicalName(r.getLogicalId(), MAX_GENERATED_NAME, false);
    }

    private static List<FargateProfile.Selector> selectors(JsonNode list) {
        return list.valueStream().map(item -> {
            FargateProfile.Selector selector = new FargateProfile.Selector();
            selector.setNamespace(text(item, "Namespace"));
            JsonNode labels = item.path("Labels");
            if (labels.isArray()) {
                Map<String, String> byKey = new LinkedHashMap<>();
                labels.forEach(label -> byKey.put(text(label, "Key"), text(label, "Value")));
                selector.setLabels(byKey);
            }
            return selector;
        }).toList();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        remove("EKS Fargate profile", physicalId,
                (cluster, name) -> eks.deleteFargateProfile(cluster.getName(), name));
    }
}
