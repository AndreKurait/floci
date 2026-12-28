package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;
import java.util.Set;

/**
 * A stack's state from before an update, which the rollback of that update restores. A rollback
 * that fails keeps it on the stack, so ContinueUpdateRollback can run the rollback again after the
 * update that took it has returned, or after a restart.
 *
 * @param tags prior tags, or null when a legacy snapshot did not capture them
 * @param storedByFailedUpdate true when the failed update stored this snapshot for a retry, null for legacy JSON
 * @param importedExports the export names the stack imported, or null when a legacy snapshot did not capture them
 * @param attemptedResources the resource definitions of the update as a JSON object, so that each rollback of it can
 *                           take away what only the update gave; null when a legacy snapshot did not capture them
 * @param ssmReferenceValues what the {@code {{resolve:ssm:...}}} references of the template resolved to, or null when a
 *                           legacy snapshot did not capture them
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record StackUpdateSnapshot(
        String templateBody,
        String originalTemplateBody,
        Map<String, String> parameters,
        Map<String, String> resolvedParameters,
        Map<String, String> outputs,
        Map<String, String> exports,
        Map<String, String> outputExportNames,
        Map<String, StackResource> resources,
        Map<String, String> tags,
        Boolean storedByFailedUpdate,
        Set<String> importedExports,
        String attemptedResources,
        Map<String, String> ssmReferenceValues) {

    public StackUpdateSnapshot(String templateBody, String originalTemplateBody,
                               Map<String, String> parameters, Map<String, String> resolvedParameters,
                               Map<String, String> outputs, Map<String, String> exports,
                               Map<String, String> outputExportNames, Map<String, StackResource> resources,
                               Map<String, String> tags, Boolean storedByFailedUpdate) {
        this(templateBody, originalTemplateBody, parameters, resolvedParameters, outputs, exports,
                outputExportNames, resources, tags, storedByFailedUpdate, null, null, null);
    }

    public StackUpdateSnapshot(String templateBody, String originalTemplateBody,
                               Map<String, String> parameters, Map<String, String> resolvedParameters,
                               Map<String, String> outputs, Map<String, String> exports,
                               Map<String, String> outputExportNames, Map<String, StackResource> resources,
                               Map<String, String> tags) {
        this(templateBody, originalTemplateBody, parameters, resolvedParameters, outputs, exports,
                outputExportNames, resources, tags, false);
    }

    public StackUpdateSnapshot(String templateBody, String originalTemplateBody,
                               Map<String, String> parameters, Map<String, String> resolvedParameters,
                               Map<String, String> outputs, Map<String, String> exports,
                               Map<String, String> outputExportNames, Map<String, StackResource> resources) {
        this(templateBody, originalTemplateBody, parameters, resolvedParameters, outputs, exports,
                outputExportNames, resources, null, false);
    }

    public StackUpdateSnapshot storedByTheFailedUpdate() {
        return new StackUpdateSnapshot(templateBody, originalTemplateBody, parameters, resolvedParameters,
                outputs, exports, outputExportNames, resources, tags, true, importedExports, attemptedResources,
                ssmReferenceValues);
    }

    /** This state of a stack whose resources are deployed from {@code deployedTemplate} instead of its template. */
    public StackUpdateSnapshot deployedFrom(String deployedTemplate) {
        return new StackUpdateSnapshot(deployedTemplate, deployedTemplate, parameters, resolvedParameters,
                outputs, exports, outputExportNames, resources, tags, storedByFailedUpdate, importedExports,
                attemptedResources, ssmReferenceValues);
    }

    public StackUpdateSnapshot withAttemptedResources(String attempted) {
        return new StackUpdateSnapshot(templateBody, originalTemplateBody, parameters, resolvedParameters,
                outputs, exports, outputExportNames, resources, tags, storedByFailedUpdate, importedExports, attempted,
                ssmReferenceValues);
    }

    /** The parameter values the template was deployed with: the resolved ones, else the raw ones of an older stack. */
    public Map<String, String> deployedParameters() {
        return resolvedParameters.isEmpty() ? parameters : resolvedParameters;
    }
}
