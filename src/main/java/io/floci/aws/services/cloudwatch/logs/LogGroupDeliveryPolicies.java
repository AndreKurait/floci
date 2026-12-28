package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Whether CloudWatch Logs' resource policies let a service that delivers logs of a resource write them to a log group.
 * They decide only with IAM enforcement on, as for every call one service makes to another's resource: with it off the
 * call is allowed, so a template that does not create the policy keeps working.
 */
@ApplicationScoped
public class LogGroupDeliveryPolicies {

    private static final String STREAM_SEGMENT = ":log-stream:";

    private final EmulatorConfig config;
    private final CloudWatchLogsService logs;
    private final IamPolicyEvaluator evaluator;

    @Inject
    public LogGroupDeliveryPolicies(EmulatorConfig config, CloudWatchLogsService logs, IamPolicyEvaluator evaluator) {
        this.config = config;
        this.logs = logs;
        this.evaluator = evaluator;
    }

    /**
     * Whether {@code service} may do {@code action} on the stream {@code stream} of the log group {@code groupArn}, for
     * the resource {@code sourceArn} of {@code accountId}, whose log group it is.
     */
    public boolean allow(String service, String action, String groupArn, String region, String stream, String sourceArn,
                         String accountId) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String streamArn = groupArn + STREAM_SEGMENT + stream;
        String principal = ServicePrincipals.of(service);
        Map<String, List<String>> context = IamConditionContextResolver.serviceCallContext(principal, streamArn,
                accountId, sourceArn, accountId, action);
        IamConditionContextResolver.putServiceCallTransport(context);
        return evaluator.evaluateServicePrincipal(documents(groupArn, region), principal, action, streamArn, context)
                == Decision.ALLOW;
    }

    private List<String> documents(String groupArn, String region) {
        List<String> documents = new ArrayList<>();
        for (ResourcePolicy policy : logs.describeResourcePolicies(region)) {
            documents.add(policy.getPolicyDocument());
        }
        for (ResourcePolicy policy : logs.describeResourcePolicies(true, groupArn, region)) {
            documents.add(policy.getPolicyDocument());
        }
        return documents;
    }
}
