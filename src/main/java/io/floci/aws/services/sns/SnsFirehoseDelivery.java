package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseResourceType;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Puts a topic's notifications on the delivery streams subscribed to it, as the role each subscription names: "Amazon
 * SNS assumes this role, which allows Amazon SNS to put records in the Firehose delivery stream", in the Amazon SNS
 * Developer Guide's prerequisites for such a subscription.
 */
@ApplicationScoped
public class SnsFirehoseDelivery {

    private final FirehoseService firehoseService;
    private final ServiceRoleAuthorizer serviceRoles;
    private final FirehoseKeyAuthorizer streamKeys;
    private final RegionResolver regionResolver;

    @Inject
    public SnsFirehoseDelivery(FirehoseService firehoseService, ServiceRoleAuthorizer serviceRoles,
                               FirehoseKeyAuthorizer streamKeys, RegionResolver regionResolver) {
        this.firehoseService = firehoseService;
        this.serviceRoles = serviceRoles;
        this.streamKeys = streamKeys;
        this.regionResolver = regionResolver;
    }

    /** A delivery stream: the account and Region holding it, and its name. */
    record Stream(String accountId, String region, String name) {}

    /**
     * Puts {@code data} on {@code stream} for {@code topicArn} as {@code roleArn}, or returns why the role may not: it
     * has to be a role of the subscriber's account {@code subscriber} that trusts {@code sns.amazonaws.com} for the
     * topic, and be allowed {@code firehose:PutRecord} on the stream and the use of the stream's KMS key. Decided only
     * under IAM enforcement, but for a key that AWS KMS cannot use.
     */
    Optional<String> put(Stream stream, byte[] data, String roleArn, String subscriber, String topicArn) {
        String streamArn = regionResolver.buildArn("firehose", stream.region(), stream.accountId(),
                FirehoseResourceType.DELIVERY_STREAM.resource(stream.name()));
        Optional<String> refusal = serviceRoles.refusal(roleArn, subscriber, ServicePrincipals.of("sns"), topicArn,
                AwsArnUtils.parse(topicArn).accountId(), List.of(new Permission("firehose:PutRecord", streamArn)))
                .or(() -> streamKeys.roleRefusal(roleArn, "PutRecord", streamArn));
        if (refusal.isEmpty()) {
            firehoseService.putRecord(stream.accountId(), stream.region(), stream.name(), new Record(data));
        }
        return refusal;
    }
}
