package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.model.ServiceWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.ObjectNode;

import java.util.Objects;

/**
 * Decides whether an AWS service may use the AWS KMS key of an object it writes as itself. S3 asks AWS KMS for the key
 * as whoever writes, here a service principal, which no identity policy is of: the key's own policy decides alone, with
 * the {@code aws:SourceArn} and {@code aws:SourceAccount} of what the service writes for and the encryption context S3
 * sends. The policy of an AWS managed key lets in no service, and cannot be changed. With IAM enforcement off nothing
 * is checked.
 */
@ApplicationScoped
public class ServiceWriterKeyAccess {

    private final ServiceCallAuthorizer serviceCalls;
    private final IamConditionContextResolver conditions;

    @Inject
    public ServiceWriterKeyAccess(ServiceCallAuthorizer serviceCalls, IamConditionContextResolver conditions) {
        this.serviceCalls = Objects.requireNonNull(serviceCalls);
        this.conditions = conditions;
    }

    /**
     * Refuses the request {@code use} gives, whose body is {@code request}, where the policy of the key {@code keyArn}
     * does not let {@code writer} make it.
     */
    void require(ServiceWriter writer, IamAuthorizedActions.Forwarded use, String keyArn, String region,
                 ObjectNode request) {
        if (serviceCalls.authorize(writer.service(), use.action(), keyArn, writer.sourceArn(), writer.sourceAccount(),
                conditions.forwardedConditions(use, keyArn, region, AwsArnUtils.parse(keyArn).partition(),
                        writer.sourceAccount(), request)) != Decision.ALLOW) {
            throw new AwsException("AccessDenied", ServicePrincipals.of(writer.service())
                    + " is not authorized to perform: " + use.action() + " on resource: " + keyArn, 403);
        }
    }
}
