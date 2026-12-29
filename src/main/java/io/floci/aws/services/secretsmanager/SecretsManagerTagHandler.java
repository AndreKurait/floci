package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.TaggingApiOnly;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Lets Resource Groups Tagging API writes reach a secret's own tags, as Secrets Manager's {@code TagResource} and
 * {@code UntagResource} write them.
 *
 * <p>A separate {@link TaggingApiOnly} bean because Secrets Manager has no {@code /tags/{arn}} path.
 */
@ApplicationScoped
@TaggingApiOnly
public class SecretsManagerTagHandler implements TagHandler {

    private final SecretsManagerService service;

    @Inject
    public SecretsManagerTagHandler(SecretsManagerService service) {
        this.service = service;
    }

    @Override
    public String serviceKey() {
        return "secretsmanager";
    }

    /** Secrets are all that Secrets Manager holds, so it answers for one it doesn't hold too. */
    @Override
    public boolean answersForEveryArn() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        requireChangeable(arn);
        return service.storedTags(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        requireChangeable(arn);
        List<Secret.Tag> written = tags.entrySet().stream()
                .map(tag -> new Secret.Tag(tag.getKey(), tag.getValue())).toList();
        SecretsManagerJsonHandler.requireTagCharacters(written);
        service.tagResource(arn, written, region);
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        requireChangeable(arn);
        service.untagResource(arn, tagKeys, region);
    }

    /**
     * Refuses an ARN that is not the whole ARN of a secret. The caller's permission was checked on the ARN as sent,
     * so a partial one, which Secrets Manager's own operations resolve, must not reach the secret it stands for.
     */
    private void requireChangeable(String arn) {
        SecretsManagerService.throwIfPendingDeletion(service.storedByArn(arn).orElseThrow(() ->
                new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret.", 400)));
    }
}
