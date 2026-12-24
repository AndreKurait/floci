package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Listener;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * What an in-place update of an {@code AWS::ElasticLoadBalancingV2::Listener} changes with its ModifyListener request:
 * the port, protocol, SSL policy, certificates, ALPN policy and default actions. They are kept until the update commits,
 * and a rollback puts them back. The previous template cannot give them all: it may name a secret by reference, or ask
 * to keep the client secret the update replaced. So the snapshot holds that secret, as the stored listener does, and
 * like every {@code __Floci} attribute it is in no answer, event or {@code Fn::GetAtt}.
 */
final class ElbV2CfnListenerSettings {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR;
    private final ElbV2Service service;

    ElbV2CfnListenerSettings(ElbV2Service service) {
        this.service = service;
    }

    /** Keeps the settings {@code listener} has now, before an update changes it. */
    void record(StackResource resource, Listener listener) {
        resource.getAttributes().put(SNAPSHOT, settings(listener));
    }

    void restore(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (saved == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        Listener current = service.describeListeners(region, null, List.of(arn)).getFirst();
        if (!saved.toString().equals(settings(current))) {
            service.restoreListenerSettings(region, arn, MAPPER.convertValue(saved, Listener.class));
        }
        resource.getAttributes().remove(SNAPSHOT);
    }

    private static String settings(Listener listener) {
        ObjectNode settings = MAPPER.valueToTree(listener);
        settings.retain("port", "protocol", "sslPolicy", "defaultCertificate", "certificateList", "alpnPolicy",
                "defaultActions");
        return settings.toString();
    }
}
