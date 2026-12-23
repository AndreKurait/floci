package io.floci.aws.services.pipes;

import tools.jackson.databind.JsonNode;

/**
 * The settings of a pipe that sit beside its source, target and enrichment: the key AWS encrypts its event
 * patterns and input transformers with, and where its execution is logged. A member that is null was not
 * given.
 *
 * <p>An empty {@code kmsKeyIdentifier} is a value, not an absence: UpdatePipe reads it as "use the AWS owned
 * key again".
 */
public record PipeSettings(String kmsKeyIdentifier, JsonNode logConfiguration) {

    public static final PipeSettings NONE = new PipeSettings(null, null);
}
