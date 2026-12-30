package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.datasync.DataSyncService;
import io.floci.aws.services.datasync.DataSyncTaskExecutions;
import io.floci.aws.services.datasync.model.DataSyncAgent;
import io.floci.aws.services.datasync.model.DataSyncTask;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the agents and the tasks of AWS DataSync. */
@ApplicationScoped
public class DataSyncCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String AGENT = "AWS::DataSync::Agent";
    private static final String TASK = "AWS::DataSync::Task";

    private final DataSyncService dataSync;
    private final DataSyncTaskExecutions taskExecutions;

    @Inject
    public DataSyncCfnProvisioner(DataSyncService dataSync, DataSyncTaskExecutions taskExecutions) {
        this.dataSync = dataSync;
        this.taskExecutions = taskExecutions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(AGENT, TASK);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case AGENT -> agent(r, values, tags, creates, ctx);
            case TASK -> task(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + type);
        }
        settle(r, tags, digest);
    }

    private void agent(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = take(values, "ActivationKey", "AgentName", "VpcEndpointId", "SubnetArns",
                    "SecurityGroupArns");
            addTags(request, tags);
            r.setPhysicalId(dataSync.createAgent(request, ctx.region()).getAgentArn());
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> dataSync.updateAgent(r.getPhysicalId(), text(values, "AgentName")));
        }
        DataSyncAgent agent = dataSync.getAgent(r.getPhysicalId());
        r.getAttributes().put("AgentArn", agent.getAgentArn());
        r.getAttributes().put("EndpointType", agent.getEndpointType());
    }

    private void task(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        ObjectNode request = take(values, "Name", "SourceLocationArn", "DestinationLocationArn",
                "CloudWatchLogGroupArn", "Options", "Excludes", "Includes", "Schedule", "ManifestConfig",
                "TaskReportConfig", "TaskMode");
        if (creates) {
            addTags(request, tags);
            r.setPhysicalId(dataSync.createTask(request, ctx.region(), ctx.takesFormerValues()).getTaskArn());
        } else {
            request.put("TaskArn", r.getPhysicalId());
            change(r, r.getPhysicalId(), tags, ctx, () -> dataSync.updateTask(request, ctx.takesFormerValues()));
        }
        DataSyncTask task = dataSync.getTask(r.getPhysicalId());
        r.getAttributes().put("TaskArn", task.getTaskArn());
        r.getAttributes().put("Status", task.getStatus());
    }

    static void addTags(ObjectNode request, Map<String, String> tags) {
        ArrayNode list = request.putArray("Tags");
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return AGENT.equals(resourceType) ? Map.of("name", dataSync.getAgent(physicalId).getName())
                : dataSync.getTask(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (AGENT.equals(resourceType)) {
            dataSync.updateAgent(physicalId, text(held, "name"));
        } else {
            dataSync.restoreTask(MAPPER.convertValue(held, DataSyncTask.class));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return dataSync.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        dataSync.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        dataSync.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (!dataSync.exists(physicalId)) {
                return;
            }
            if (AGENT.equals(resourceType)) {
                dataSync.deleteAgent(physicalId);
            } else {
                taskExecutions.deleteTask(physicalId);
            }
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
