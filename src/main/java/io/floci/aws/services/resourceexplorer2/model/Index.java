package io.floci.aws.services.resourceexplorer2.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The index of a Region. {@code baseline} is true for one Floci made by itself, until a request changes it, and null
 * otherwise.
 */
@RegisterForReflection
public record Index(
        String arn,
        String region,
        IndexType type,
        IndexState state,
        Map<String, String> tags,
        Instant createdAt,
        Instant lastUpdatedAt,
        List<String> replicatingFrom,
        List<String> replicatingTo,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean baseline) implements Taggable {

    /** New index: lastUpdatedAt tracks createdAt, replication lists start empty. */
    public Index(String arn, String region, IndexType type, IndexState state,
                 Map<String, String> tags, Instant createdAt) {
        this(arn, region, type, state, tags, createdAt, createdAt, List.of(), List.of(), null);
    }

    /** This index as one Floci made by itself. */
    public Index asBaseline() {
        return new Index(arn, region, type, state, tags, createdAt, lastUpdatedAt, replicatingFrom, replicatingTo,
                true);
    }

    public Index withState(IndexState state) {
        return new Index(arn, region, type, state, tags, createdAt, lastUpdatedAt, replicatingFrom, replicatingTo,
                baseline);
    }

    public Index withType(IndexType type) {
        return new Index(arn, region, type, state, tags, createdAt, lastUpdatedAt, replicatingFrom, replicatingTo,
                null);
    }

    public Index withLastUpdatedAt(Instant lastUpdatedAt) {
        return new Index(arn, region, type, state, tags, createdAt, lastUpdatedAt, replicatingFrom, replicatingTo,
                baseline);
    }

    @Override
    public Index withTags(Map<String, String> tags) {
        return new Index(arn, region, type, state, tags, createdAt, lastUpdatedAt, replicatingFrom, replicatingTo,
                null);
    }
}
