package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Supplies event bus policies to IAM policy evaluation, for the bus and for the rules on it, together with the account
 * that owns the bus: the one in the ARN, also when the bus does not exist or has no policy, so a call to another
 * account's bus or rule is judged as cross-account. The Amazon EventBridge User Guide ("Managing event bus
 * permissions") grants other accounts PutRule, PutTargets and the other rule actions in the bus's policy, on the ARN of
 * the rules.
 */
@ApplicationScoped
public class EventBridgeResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String BUS_PREFIX = EventBridgeResourceType.EVENT_BUS.prefix();
    private static final String RULE_PREFIX = EventBridgeResourceType.RULE.prefix();

    private final EventBridgeService eventBridgeService;

    @Inject
    public EventBridgeResourcePolicyProvider(EventBridgeService eventBridgeService) {
        this.eventBridgeService = eventBridgeService;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "events");
        if (parsed.isEmpty()) {
            return List.of();
        }
        AwsArnUtils.Arn arn = parsed.get();
        String name = busName(arn.resource());
        if (name.isBlank() || arn.resource().contains("*") || name.contains("/")) {
            return List.of();
        }
        String busArn = new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), arn.accountId(),
                BUS_PREFIX + name).toString();
        return List.of(new ResourcePolicy(eventBridgeService.findBusPolicy(busArn).orElse(null), arn.accountId()));
    }

    /** The bus of {@code event-bus/<bus>}, {@code rule/<bus>/<rule>} or the default bus's {@code rule/<rule>}. */
    private static String busName(String resource) {
        if (resource.startsWith(BUS_PREFIX)) {
            return resource.substring(BUS_PREFIX.length());
        }
        if (!resource.startsWith(RULE_PREFIX)) {
            return "";
        }
        String rule = resource.substring(RULE_PREFIX.length());
        return rule.indexOf('/') < 0 ? "default" : rule.substring(0, rule.lastIndexOf('/'));
    }
}
