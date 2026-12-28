package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** IAM's lookup of the tags SNS holds on a topic, for the {@code sns} namespace. */
@ApplicationScoped
public class SnsStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "sns";

    private final SnsService sns;

    @Inject
    public SnsStoredResourceArns(SnsService sns) {
        this.sns = sns;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a topic by its ARN, or creates one by its name: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the topic whose ARN is {@code arn}, in the account the ARN names: a request naming another account's
     * topic, which a topic policy may grant it, acts on that topic, so its tags are the ones a condition reads. The
     * topic is read in place under the whole ARN, in the ARN's Region. A tag without a value reads as an empty one. Tag
     * calls give the topic a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        String account = AwsArnUtils.parse(arn).accountId();
        if (account.isBlank()) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(sns.topicTagsInAccount(account, arn));
    }

    /**
     * Whether the topic {@code arn} names is there, tagged or not. Unknown for a subscription, named below its topic,
     * and for a platform application or an endpoint, whose names have a slash that no topic's has.
     */
    @Override
    public Optional<Boolean> holds(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn topic = AwsArnUtils.parse(arn);
        return topic.accountId().isBlank() || !topic.resource().matches("[^:/]+") ? Optional.empty()
                : Optional.of(sns.holdsTopicInAccount(topic.accountId(), arn));
    }

    /**
     * A topic or subscription of another account, which SNS looks up under its whole ARN: never the caller's topic of
     * that name.
     */
    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        return AwsArnUtils.isArnFor(arn, NAMESPACE);
    }

    /** A subscription is its {@code Owner}'s, the account that subscribed, under the ARN of the topic's account. */
    @Override
    public boolean ownedByCaller(String action, String arn, String accountId) {
        return AwsArnUtils.isArnFor(arn, NAMESPACE)
                && sns.subscriptionOwner(arn).filter(accountId::equals).isPresent();
    }
}
