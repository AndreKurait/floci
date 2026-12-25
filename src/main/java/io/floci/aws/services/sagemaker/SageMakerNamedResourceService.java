package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.NamedResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** What the services of SageMaker's named resources answer by a resource's ARN: its tags, and what a stack puts back. */
public abstract class SageMakerNamedResourceService {

    /** The resources of each type this service keeps. */
    abstract List<SageMakerNamedResources<?>> kept();

    /** Whether the ARN is one of a type this service keeps, the resource there or not. */
    public boolean supportsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "sagemaker") && holding(AwsArnUtils.parse(arn)).isPresent();
    }

    /** The tags of the resource the ARN names, in the account and Region it names. */
    public synchronized Map<String, String> storedTags(String arn) {
        return resource(arn).<Map<String, String>>map(resource -> new LinkedHashMap<>(resource.tags))
                .orElse(Map.of());
    }

    public synchronized ObjectNode addTags(JsonNode request, String region) {
        return tagged(request).addTags(request, region);
    }

    public synchronized ObjectNode deleteTags(JsonNode request, String region) {
        return tagged(request).deleteTags(request, region);
    }

    public synchronized ObjectNode listTags(JsonNode request, String region) {
        return tagged(request).listTags(request, region);
    }

    /** The resource the ARN names as it is kept, for {@link #restore}; null where there is none. */
    public synchronized Object stored(String arn) {
        return resource(arn).orElse(null);
    }

    /** Puts back what {@link #stored} gave, but for the tags, which a stack gives back by requests of their own. */
    public synchronized void restore(JsonNode stored) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(SageMakerService.text(stored, "arn"));
        holding(arn).orElseThrow().restore(arn, stored);
    }

    private SageMakerNamedResources<?> tagged(JsonNode request) {
        return holding(AwsArnUtils.parse(SageMakerService.required(request, "ResourceArn"))).orElseThrow();
    }

    private Optional<NamedResource> resource(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return holding(parsed).flatMap(resources -> resources.find(parsed));
    }

    private Optional<SageMakerNamedResources<?>> holding(AwsArnUtils.Arn arn) {
        return kept().stream().filter(resources -> resources.holds(arn)).findFirst();
    }
}
