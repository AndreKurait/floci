package io.floci.aws.core.common;

/**
 * A route owner's exclusion from shared CORS handling. Applies before dispatch and to responses,
 * including requests that never reach a handler.
 */
public interface GlobalCorsExclusion {

    boolean excludes(String path);
}
