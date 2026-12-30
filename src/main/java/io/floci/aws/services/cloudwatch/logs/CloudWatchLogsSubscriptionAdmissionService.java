package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseResourceType;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.lambda.LambdaService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/** Shared destination admission for the native API and CloudFormation-owned filters. */
@ApplicationScoped
public class CloudWatchLogsSubscriptionAdmissionService {
    private static final Logger LOG = Logger.getLogger(CloudWatchLogsSubscriptionAdmissionService.class);

    private interface DestinationCheck {
        void require(LogDestination destination, String account, String region);
    }

    private final EmulatorConfig config;
    private final CloudWatchLogsCrossAccountService destinations;
    private final CloudWatchLogsDestinationAccess access;
    private final CloudWatchLogsDestinationTargetService targets;
    private final LambdaService lambda;
    private final ServiceCallAuthorizer serviceCalls;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final KinesisKeyAuthorizer streamKeys;
    private final FirehoseKeyAuthorizer deliveryStreamKeys;
    private final RegionResolver regions;

    @Inject
    public CloudWatchLogsSubscriptionAdmissionService(EmulatorConfig config,
                                                      CloudWatchLogsCrossAccountService destinations,
                                                      CloudWatchLogsDestinationAccess access,
                                                      CloudWatchLogsDestinationTargetService targets,
                                                      LambdaService lambda, ServiceCallAuthorizer serviceCalls,
                                                      ServiceRoleAuthorizer serviceRoles,
                                                      RoleResourceAccessAuthorizer roleAccess,
                                                      KinesisKeyAuthorizer streamKeys,
                                                      FirehoseKeyAuthorizer deliveryStreamKeys,
                                                      RegionResolver regions) {
        this.config = config;
        this.destinations = destinations;
        this.access = access;
        this.targets = targets;
        this.lambda = lambda;
        this.serviceCalls = serviceCalls;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.streamKeys = streamKeys;
        this.deliveryStreamKeys = deliveryStreamKeys;
        this.regions = regions;
    }

    /** What a filter that is made or changed needs. */
    public void validate(String destinationArn, String logGroup, String region, String account) {
        validate(destinationArn, logGroup, region, account, access::requireSubscription);
    }

    /** As {@link #validate}, for a filter that is written as it is or was: it stays without an access policy too. */
    public void validateFormer(String destinationArn, String logGroup, String region, String account) {
        validate(destinationArn, logGroup, region, account, access::requireAccountAccess);
    }

    private void validate(String destinationArn, String logGroup, String region, String account,
                          DestinationCheck check) {
        AwsArnUtils.Arn arn = parse(destinationArn);
        if (!region.equals(arn.region()) || !regions.partitionForRegion(region).equals(arn.partition())
                || !arn.accountId().matches("[0-9]{12}")) {
            throw invalid("The subscription destination must be in the log group's Region and partition.");
        }
        String sourceArn = sourceArn(logGroup, region, account);
        if (CloudWatchLogsCrossAccountService.isCrossAccountDestinationArn(destinationArn)) {
            LogDestination destination = destinations.resolveDestination(destinationArn, region);
            check.require(destination, account, region);
            targets.validate(destination, account, sourceArn);
            return;
        }
        if (!"lambda".equals(arn.service()) || !account.equals(arn.accountId())
                || !arn.resource().matches(LambdaResourceType.FUNCTION.prefix()
                        + "[A-Za-z0-9_-]{1,64}(?::[A-Za-z0-9_$-]+)?")) {
            throw invalid("This admission path supports same-account Lambda functions and logical Logs destinations.");
        }
        if (!lambda.functionExists(region, destinationArn)) {
            throw invalid("The Lambda destination does not exist.");
        }
        if (serviceCalls.authorize("logs", "lambda:InvokeFunction", destinationArn, sourceArn, account)
                != Decision.ALLOW) {
            throw invalid("CloudWatch Logs is not authorized to invoke the Lambda destination.");
        }
    }

    /**
     * Refuses a filter to a Kinesis or Firehose stream unless CloudWatch Logs may assume its role for the log group and
     * the role may put into the stream, and may use the key of an encrypted one. {@code roleArn} is null where the
     * filter has none, which it needs. Nothing is asked with enforcement off.
     */
    public void requireStreamRole(String destinationArn, String roleArn, String logGroup, String region,
                                  String account) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn arn = parse(destinationArn);
        String service = arn.service();
        boolean kinesis = "kinesis".equals(service);
        if (roleArn == null) {
            throw invalid("destinationArn for vendor " + service + " cannot be used without roleArn");
        }
        // The stream the delivery reaches, whose ARN may leave out its Region, its account or its type.
        String type = kinesis ? KinesisResourceType.STREAM.prefix() : FirehoseResourceType.DELIVERY_STREAM.prefix();
        String streamRegion = arn.region().isBlank() ? region : arn.region();
        String stream = regions.buildArn(service, streamRegion,
                arn.accountId().isBlank() ? account : arn.accountId(),
                arn.resource().startsWith(type) ? arn.resource() : type + arn.resource());
        String name = kinesis ? "Kinesis" : "Firehose";
        String undelivered = "Could not deliver test message to specified " + name + " stream. ";
        serviceRoles.refusal(roleArn, account, ServicePrincipals.of("logs"), sourceArn(logGroup, region, account),
                List.of()).ifPresent(reason -> {
                    LOG.infov("CloudWatch Logs cannot put into {0}: {1}", stream, reason);
                    throw invalid(undelivered + "Check if the given " + name + " stream is in ACTIVE state.");
                });
        roleAccess.serviceCallRefusal(roleArn, IamAuthorizedActions.actionFor(service, "PutRecord"), stream,
                        streamRegion, Map.of())
                .or(() -> streamKeys.roleRefusal(roleArn, "PutRecord", stream))
                .or(() -> deliveryStreamKeys.roleRefusal(roleArn, "PutRecord", stream))
                .ifPresent(reason -> {
                    throw invalid(undelivered + reason);
                });
    }

    public void deliverLogical(String destinationArn, String logGroup, String region, String account,
                               byte[] payload, String partitionKey) {
        LogDestination destination = destinations.resolveDestination(destinationArn, region);
        access.requireAccountAccess(destination, account, region);
        targets.deliver(destination, account, sourceArn(logGroup, region, account), payload, partitionKey);
    }

    private String sourceArn(String group, String region, String account) {
        return regions.buildArn("logs", region, account, CloudWatchLogsResourceType.LOG_GROUP.prefix() + group + ":*");
    }

    private static AwsArnUtils.Arn parse(String value) {
        try {
            return AwsArnUtils.parse(value);
        } catch (IllegalArgumentException failure) {
            throw invalid("destinationArn must be a valid ARN.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
