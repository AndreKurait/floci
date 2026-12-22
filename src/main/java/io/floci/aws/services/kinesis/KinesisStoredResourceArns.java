package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** IAM's lookup of the tags Kinesis Data Streams holds on a stream or a consumer, for the {@code kinesis} namespace. */
@ApplicationScoped
public class KinesisStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "kinesis";
    private static final String STREAM = KinesisResourceType.STREAM.prefix();

    private final KinesisService kinesis;

    @Inject
    public KinesisStoredResourceArns(KinesisService kinesis) {
        this.kinesis = kinesis;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a stream by its name or ARN and a consumer by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the stream or the consumer whose ARN is {@code arn}, in the account the ARN names, whichever account
     * the request is made in, so a Deny on the resource's tags holds for a request of another account too. A
     * consumer's ARN, a stream's with {@code /consumer/} and
     * the consumer after it, reads the consumer held under that ARN; a stream's reads the stream of its name, matched
     * on the whole ARN it records. A tag without a value reads as an empty one. Tag calls give the resource a new map,
     * so the read is of one whole set. The read is the one the resource-policy calls make: a legacy record of the
     * account is read in place, and a consumer kept from an older generation of its parent stream, one deleted and
     * created again under the same name, has no tags.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(STREAM)) {
            return Map.of();
        }
        try {
            return StoredResourceArns.withEmptyValues(kinesis.tagsInArnAccount(arn, parsed.region()));
        } catch (AwsException missing) {
            return Map.of();
        }
    }
}
