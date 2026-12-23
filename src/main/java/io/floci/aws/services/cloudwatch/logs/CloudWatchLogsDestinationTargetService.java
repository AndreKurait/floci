package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Gzip;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Recipient-owned Kinesis targets used by logical Logs destinations. Logs writes to the stream as the destination's
 * role: the role has to trust {@code logs.amazonaws.com}, be allowed {@code kinesis:PutRecord} on the stream and, when
 * the stream is encrypted with a customer managed KMS key, be allowed {@code kms:GenerateDataKey} on it.
 */
@ApplicationScoped
public class CloudWatchLogsDestinationTargetService {
    private final KinesisService kinesis;
    private final IamService iam;
    private final ServiceRoleAuthorizer roles;
    private final KinesisKeyAuthorizer streamKeys;
    private final RegionResolver regions;
    private final ObjectMapper mapper;

    @Inject
    public CloudWatchLogsDestinationTargetService(KinesisService kinesis, IamService iam,
                                                  ServiceRoleAuthorizer roles, KinesisKeyAuthorizer streamKeys,
                                                  RegionResolver regions, ObjectMapper mapper) {
        this.kinesis = kinesis;
        this.iam = iam;
        this.roles = roles;
        this.streamKeys = streamKeys;
        this.regions = regions;
        this.mapper = mapper;
    }

    /** PutDestination tests delivery on the recipient's behalf before publishing metadata. */
    public void admit(LogDestination destination) {
        AwsArnUtils.Arn logical = parse(destination.getArn());
        String sourceArn = new AwsArnUtils.Arn(logical.partition(), "logs", logical.region(),
                logical.accountId(), "*").toString();
        try {
            byte[] control = Gzip.compress(mapper.writeValueAsBytes(
                    Map.of("messageType", "CONTROL_MESSAGE", "owner", logical.accountId())));
            deliver(destination, logical.accountId(), sourceArn, control, UUID.randomUUID().toString());
        } catch (JacksonException failure) {
            throw new IllegalStateException("Cannot serialize the destination test message.", failure);
        }
    }

    /** Subscription data uses the source account, while the assumed role remains recipient-owned. */
    public void deliver(LogDestination destination, String sourceAccount, String sourceArn,
                        byte[] payload, String partitionKey) {
        AwsArnUtils.Arn target = requireTarget(destination, sourceAccount, sourceArn);
        kinesis.putRecordForAccount(target.accountId(), target.resource().substring(KinesisResourceType.STREAM.prefix().length()),
                payload, partitionKey, target.region());
    }

    public void validate(LogDestination destination, String sourceAccount, String sourceArn) {
        requireTarget(destination, sourceAccount, sourceArn);
    }

    private AwsArnUtils.Arn requireTarget(LogDestination destination, String sourceAccount, String sourceArn) {
        AwsArnUtils.Arn logical = parse(destination.getArn());
        AwsArnUtils.Arn target = parse(destination.getTargetArn());
        AwsArnUtils.Arn role = parse(destination.getRoleArn());
        if (!"kinesis".equals(target.service()) || !target.resource().matches(KinesisResourceType.STREAM.prefix() + "[a-zA-Z0-9_.-]{1,128}")
                || target.region().isBlank()
                || !target.accountId().equals(logical.accountId())
                || !target.partition().equals(logical.partition())
                || !regions.partitionForRegion(target.region()).equals(target.partition())) {
            throw invalid("Logical destinations currently require a recipient-owned Kinesis stream "
                    + "in the destination's partition.");
        }
        if (!"iam".equals(role.service()) || !role.region().isEmpty()
                || !role.resource().startsWith(IamResourceType.ROLE.prefix()) || !role.accountId().equals(logical.accountId())
                || !role.partition().equals(logical.partition())) {
            throw invalid("roleArn must name an IAM role in the destination account and partition.");
        }
        String roleName = role.resource().substring(role.resource().lastIndexOf('/') + 1);
        if (iam.findRole(role.accountId(), roleName)
                .filter(found -> IamService.roleArnMatches(role.toString(), found)).isEmpty()) {
            throw invalid("The destination role does not exist.");
        }
        KinesisStream stream;
        try {
            stream = kinesis.describeStreamForAccount(target.accountId(),
                    target.resource().substring(KinesisResourceType.STREAM.prefix().length()), target.region());
        } catch (AwsException failure) {
            throw invalid("The destination stream does not exist.");
        }
        if (!target.toString().equals(stream.getStreamArn()) || !"ACTIVE".equals(stream.getStreamStatus())) {
            throw invalid("The destination must name the exact active Kinesis stream.");
        }
        roles.refusal(role.toString(), logical.accountId(), ServicePrincipals.of("logs"), sourceArn, sourceAccount,
                List.of(new Permission("kinesis:PutRecord", target.toString())))
                .ifPresent(reason -> { throw invalid(reason); });
        streamKeys.roleRefusal(role.toString(), "PutRecord", target.toString())
                .ifPresent(reason -> { throw invalid(reason); });
        return target;
    }

    private static AwsArnUtils.Arn parse(String value) {
        try {
            return AwsArnUtils.parse(value);
        } catch (IllegalArgumentException failure) {
            throw invalid("The destination, target and role must be valid ARNs.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
