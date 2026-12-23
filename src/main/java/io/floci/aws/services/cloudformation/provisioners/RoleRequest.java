package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;

/**
 * A request a resource's service takes roles with, as far as it names them: the body of {@code operation}, as
 * {@code <namespace>:<Operation>}, in the API's own member names.
 */
record RoleRequest(String operation, JsonNode body) {
}
