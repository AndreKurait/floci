package io.floci.aws.services.ecs.model;

import java.util.Map;

/**
 * The {@code clientToken} a request makes itself repeatable with.
 *
 * @param parameters the request's other members but its cluster; a repeat has the same ones
 */
public record ClientToken(String value, Map<String, Object> parameters) {
}
