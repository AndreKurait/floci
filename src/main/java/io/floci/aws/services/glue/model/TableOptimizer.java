package io.floci.aws.services.glue.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** An optimizer of an Iceberg table, with the configuration the request that created or updated it gave. */
@RegisterForReflection
public record TableOptimizer(String databaseName, String tableName, String type, Map<String, Object> configuration) {
}
