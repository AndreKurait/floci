package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** IAM's lookup of the tags EventBridge Pipes holds on a pipe, for the {@code pipes} namespace. */
@ApplicationScoped
public class PipesStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "pipes";
    private static final String PIPE = PipesResourceType.PIPE.prefix();

    private final PipesService pipes;

    @Inject
    public PipesStoredResourceArns(PipesService pipes) {
        this.pipes = pipes;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a pipe by the name in its path, or by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the pipe whose ARN is {@code arn}, in the account the ARN names, whichever account the request is
     * made in, so a Deny on the pipe's tags holds for a request of another account too. The pipe is read in place by
     * the name its ARN ends in, in the ARN's Region, and matched on the whole ARN it records. A tag without a value
     * reads as an empty one. Tag calls give the pipe a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        if (account.isBlank() || !parsed.resource().startsWith(PIPE)) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(
                pipes.pipeTagsInAccount(account, arn, parsed.resource().substring(PIPE.length())));
    }
}
