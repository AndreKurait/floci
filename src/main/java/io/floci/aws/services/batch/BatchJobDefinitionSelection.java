package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Keeps the definition revision IAM resolves for this request until Batch submits it. */
@RequestScoped
public class BatchJobDefinitionSelection {

    private final BatchService batch;
    private final RegionResolver regionResolver;
    private final Map<Reference, Selection> definitions = new HashMap<>();

    @Inject
    public BatchJobDefinitionSelection(BatchService batch, RegionResolver regionResolver) {
        this.batch = batch;
        this.regionResolver = regionResolver;
    }

    Optional<String> resolve(String reference, String region) {
        Reference key = new Reference(regionResolver.getAccountId(), region, reference);
        Selection selection = definitions.computeIfAbsent(key,
                ignored -> new Selection(batch.jobDefinitionArn(reference).orElse(null)));
        return Optional.ofNullable(selection.arn());
    }

    String forSubmission(String reference, String region) {
        Selection selection = definitions.get(new Reference(regionResolver.getAccountId(), region, reference));
        if (selection == null) {
            return reference;
        }
        if (selection.arn() == null) {
            throw new AwsException("ClientException", "Job definition not found: " + reference, 400);
        }
        return selection.arn();
    }

    private record Reference(String account, String region, String reference) {}

    private record Selection(String arn) {}
}
