package io.floci.aws.services.batch;

import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Keeps the job definition revision stable between IAM evaluation and dispatch in one request. */
@RequestScoped
public class BatchJobDefinitionSelections {
    private record Key(String account, String region, String reference) {
    }

    /** A null ARN records that authorization found no definition for the reference. */
    record Selection(String arn) {
    }

    private final Map<Key, Selection> selections = new HashMap<>();

    Selection resolve(String account, String region, String reference, Supplier<String> lookup) {
        return selections.computeIfAbsent(new Key(account, region, reference), ignored -> new Selection(lookup.get()));
    }

    Selection get(String account, String region, String reference) {
        return selections.get(new Key(account, region, reference));
    }
}
