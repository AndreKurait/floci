package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.Rule;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * What an in-place update of an {@code AWS::ElasticLoadBalancingV2::Listener} changes with its ModifyListener request,
 * the port, protocol, SSL policy, certificates, ALPN policy, mutual authentication and default actions, and one of a
 * {@code ListenerRule} with its SetRulePriorities and ModifyRule requests, the priority, conditions, actions and
 * transforms. They are kept until the update commits, and a rollback puts them back. The previous template cannot give
 * them all: it may name a secret by reference, or ask to keep the client secret the update replaced. So the snapshot
 * holds that secret, as the stored listener or rule does, and like every {@code __Floci} attribute it is in no answer,
 * event or {@code Fn::GetAtt}.
 */
final class ElbV2CfnListenerSettings {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR;
    private static final String[] LISTENER = {"port", "protocol", "sslPolicy", "defaultCertificate", "certificateList",
            "alpnPolicy", "defaultActions", "mutualAuthentication"};
    private static final String[] RULE = {"priority", "conditions", "actions", "transforms"};
    private static final String[] MODIFY_RULE = {"conditions", "actions", "transforms"};
    private final ElbV2Service service;

    ElbV2CfnListenerSettings(ElbV2Service service) {
        this.service = service;
    }

    /** Keeps the settings {@code listener} has now, before an update changes it. */
    void record(StackResource resource, Listener listener) {
        resource.getAttributes().put(SNAPSHOT, settings(listener, LISTENER));
    }

    /** Keeps the settings {@code rule} has now, before an update changes it. */
    void record(StackResource resource, Rule rule) {
        resource.getAttributes().put(SNAPSHOT, settings(rule, RULE));
    }

    /** What the listener or the rule has now of the settings {@link #record} kept. */
    Map<String, JsonNode> now(StackResource resource, boolean isRule) {
        return ChangedMembers.now(resource, SNAPSHOT, before -> MAPPER.readTree(
                isRule ? settings(rule(resource), RULE) : settings(listener(resource), LISTENER)));
    }

    boolean isListenerAsBefore(StackResource resource) {
        return snapshot(resource, Listener.class).map(prior -> settings(prior, LISTENER)
                .equals(settings(listener(resource), LISTENER))).orElse(true);
    }

    boolean isRuleAsBefore(StackResource resource) {
        return snapshot(resource, Rule.class).map(prior -> settings(prior, RULE)
                .equals(settings(rule(resource), RULE))).orElse(true);
    }

    private Listener listener(StackResource resource) {
        String arn = resource.getPhysicalId();
        return service.describeListeners(AwsArnUtils.parse(arn).region(), null, List.of(arn)).getFirst();
    }

    private Rule rule(StackResource resource) {
        String arn = resource.getPhysicalId();
        return service.describeRules(AwsArnUtils.parse(arn).region(), null, List.of(arn)).getFirst();
    }

    void restoreListener(StackResource resource) {
        restore(resource, Listener.class, (region, prior) -> {
            String arn = resource.getPhysicalId();
            if (!settings(prior, LISTENER).equals(settings(listener(resource), LISTENER))) {
                service.restoreListenerSettings(region, arn, prior);
            }
        });
    }

    void restoreRule(StackResource resource) {
        restore(resource, Rule.class, (region, prior) -> {
            String arn = resource.getPhysicalId();
            Rule current = rule(resource);
            // Another rule may hold the priority by now, which must not keep the actions from going back.
            ElbV2CfnProvisioner.restoreEach(() -> {
                if (!prior.getPriority().equals(current.getPriority())) {
                    service.setRulePriorities(region, Map.of(arn, Integer.parseInt(prior.getPriority())));
                }
            }, () -> {
                if (!settings(prior, MODIFY_RULE).equals(settings(current, MODIFY_RULE))) {
                    service.modifyRule(region, arn, prior.getConditions(), prior.getActions(), prior.getTransforms());
                }
            });
        });
    }

    private static <T> void restore(StackResource resource, Class<T> type, BiConsumer<String, T> restore) {
        snapshot(resource, type).ifPresent(prior -> {
            restore.accept(AwsArnUtils.parse(resource.getPhysicalId()).region(), prior);
            resource.getAttributes().remove(SNAPSHOT);
        });
    }

    private static <T> Optional<T> snapshot(StackResource resource, Class<T> type) {
        return Optional.ofNullable(CfnRollback.updateSnapshot(resource, SNAPSHOT))
                .map(saved -> MAPPER.convertValue(saved, type));
    }

    private static String settings(Object stored, String... names) {
        ObjectNode settings = MAPPER.valueToTree(stored);
        return settings.retain(names).toString();
    }
}
