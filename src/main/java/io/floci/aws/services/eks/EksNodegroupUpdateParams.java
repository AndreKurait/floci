package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.NodegroupScalingConfig;
import io.floci.aws.services.eks.model.UpdateNodegroupConfigRequest;
import io.floci.aws.services.eks.model.UpdateNodegroupVersionRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The {@code params} of a node group's {@code ConfigUpdate} and {@code VersionUpdate}, in the order and form of the
 * examples in EKS's API reference and the AWS CLI's: what the request names, each list or map as JSON.
 */
final class EksNodegroupUpdateParams {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private EksNodegroupUpdateParams() {
    }

    static List<UpdateParam> of(UpdateNodegroupConfigRequest request) {
        List<UpdateParam> params = new ArrayList<>();
        if (request.labels() != null) {
            addJson(params, "LabelsToAdd", request.labels().addOrUpdateLabels());
            addJson(params, "LabelsToRemove", request.labels().removeLabels());
        }
        if (request.taints() != null) {
            addJson(params, "TaintsToAdd", request.taints().addOrUpdateTaints());
            addJson(params, "TaintsToRemove", request.taints().removeTaints());
        }
        NodegroupScalingConfig sizes = request.scalingConfig();
        if (sizes != null) {
            add(params, "MinSize", sizes.getMinSize());
            add(params, "MaxSize", sizes.getMaxSize());
            add(params, "DesiredSize", sizes.getDesiredSize());
        }
        if (request.updateConfig() != null) {
            add(params, "MaxUnavailable", request.updateConfig().get("maxUnavailable"));
            add(params, "MaxUnavailablePercentage", request.updateConfig().get("maxUnavailablePercentage"));
            add(params, "UpdateStrategy", request.updateConfig().get("updateStrategy"));
        }
        if (request.nodeRepairConfig() != null) {
            add(params, "NodeRepairEnabled", request.nodeRepairConfig().get("enabled"));
            if (request.nodeRepairConfig().keySet().stream().anyMatch(member -> !"enabled".equals(member))) {
                addJson(params, "NodeRepairConfig", request.nodeRepairConfig());
            }
        }
        if (request.warmPoolConfig() != null) {
            add(params, "WarmPoolEnabled", request.warmPoolConfig().get("enabled"));
            add(params, "WarmPoolMaxGroupPreparedCapacity",
                    request.warmPoolConfig().get("maxGroupPreparedCapacity"));
            add(params, "WarmPoolMinSize", request.warmPoolConfig().get("minSize"));
            add(params, "WarmPoolState", request.warmPoolConfig().get("poolState"));
            add(params, "WarmPoolReuseOnScaleIn", request.warmPoolConfig().get("reuseOnScaleIn"));
        }
        return params;
    }

    /**
     * An update to a version of {@code template}, the launch template the request names, has its name and version, and
     * a version and release only when the request names them. One without has what {@code updated} runs from now on.
     */
    static List<UpdateParam> of(UpdateNodegroupVersionRequest request, Nodegroup updated, LaunchTemplate template) {
        List<UpdateParam> params = new ArrayList<>();
        add(params, "Version", template == null ? updated.getVersion() : request.version());
        add(params, "ReleaseVersion", template == null ? updated.getReleaseVersion() : request.releaseVersion());
        if (template != null) {
            add(params, "LaunchTemplateName", template.getLaunchTemplateName());
            add(params, "LaunchTemplateVersion", Objects.requireNonNullElse(request.launchTemplate().get("version"),
                    template.getDefaultVersionNumber()));
        }
        return params;
    }

    private static void add(List<UpdateParam> params, String type, Object value) {
        if (value != null) {
            params.add(new UpdateParam(type, value.toString()));
        }
    }

    private static void addJson(List<UpdateParam> params, String type, Object value) {
        boolean empty = value == null || (value instanceof Collection<?> list && list.isEmpty())
                || (value instanceof Map<?, ?> map && map.isEmpty());
        if (!empty) {
            params.add(new UpdateParam(type, MAPPER.writeValueAsString(value)));
        }
    }
}
