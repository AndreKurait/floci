package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the types of a JSON API share: each is one definition that the API creates, changes and deletes, so a stack sends
 * the API's own requests.
 */
abstract class ApiCfnLifecycle extends InPlaceCfnLifecycle {

    /** The API's answer to {@code request}. */
    abstract Object send(String action, JsonNode request, String region) throws Exception;

    /** The error of a request the API cannot read. */
    abstract String malformedCode();

    /** Whether a create failed because its name is taken. */
    abstract boolean taken(AwsException refused);

    /** Whether a delete failed because the resource is gone already. */
    abstract boolean gone(AwsException refused);

    /** The request that deletes {@code physicalId}. */
    abstract ObjectNode deletion(String resourceType, String physicalId);

    /** What the names of the type's API operations end in: {@code Job} of {@code CreateJob} and {@code DeleteJob}. */
    static String entity(String resourceType) {
        return resourceType.substring(resourceType.lastIndexOf(':') + 1);
    }

    Object call(String action, JsonNode request, String region) {
        try {
            return send(action, request, region);
        } catch (JacksonException malformed) {
            throw new AwsException(malformedCode(), malformed.getOriginalMessage(), 400);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(action + " failed", failure);
        }
    }

    /** As {@link #call} for a create: a name that is taken fails as it does for every CloudFormation type. */
    Object create(String resourceType, String name, ObjectNode request, String region) {
        try {
            return call("Create" + entity(resourceType), request, region);
        } catch (AwsException refused) {
            if (taken(refused)) {
                throw CfnExceptions.alreadyExists(resourceType, name);
            }
            throw refused;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            call("Delete" + entity(resourceType), deletion(resourceType, physicalId), region);
        } catch (AwsException refused) {
            if (!gone(refused)) {
                throw refused;
            }
        }
    }
}
