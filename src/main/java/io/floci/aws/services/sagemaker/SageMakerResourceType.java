package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SageMakerResourceType implements ArnResourcePrefix {
    ENDPOINT("endpoint/"),
    MODEL("model/"),
    ENDPOINT_CONFIG("endpoint-config/"),
    TRAINING_JOB("training-job/"),
    NOTEBOOK_INSTANCE("notebook-instance/"),
    NOTEBOOK_INSTANCE_LIFECYCLE_CONFIG("notebook-instance-lifecycle-config/"),
    CODE_REPOSITORY("code-repository/"),
    MODEL_PACKAGE_GROUP("model-package-group/");

    private final String prefix;

    SageMakerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
