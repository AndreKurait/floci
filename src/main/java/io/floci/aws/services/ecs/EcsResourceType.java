package io.floci.aws.services.ecs;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum EcsResourceType implements ArnResourcePrefix {
    TASK_DEFINITION("task-definition/"),
    CAPACITY_PROVIDER("capacity-provider/"),
    CLUSTER("cluster/"),
    SERVICE("service/"),
    TASK_SET("task-set/"),
    CONTAINER_INSTANCE("container-instance/"),
    CONTAINER("container/"),
    TASK("task/"),
    SERVICE_DEPLOYMENT("service-deployment/"),
    SERVICE_REVISION("service-revision/");

    private final String prefix;

    EcsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
