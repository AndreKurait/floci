package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.ModelPackageGroup;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SageMaker's model package groups with the resource policy of each, which IAM enforcement decides requests on the
 * group with. No model package is registered in one.
 */
@ApplicationScoped
public class SageMakerModelPackageGroupService extends SageMakerNamedResourceService {

    private static final String NAME = "ModelPackageGroupName";
    private static final String ARN = "ModelPackageGroupArn";
    private static final String CREATION_TIME = "CreationTime";

    /** The status of a group: it is made at once. */
    public static final String STATUS = "Completed";

    private final SageMakerNamedResources<ModelPackageGroup> groups;
    private final IamPolicyEvaluator policies;
    private final ObjectMapper mapper;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    @Inject
    public SageMakerModelPackageGroupService(StorageFactory storage, IamPolicyEvaluator policies,
                                             RegionResolver regions, ObjectMapper mapper, Clock clock) {
        this(storage.create("sagemaker", "sagemaker-model-package-groups.json",
                new TypeReference<Map<String, ModelPackageGroup>>() { }), policies, regions, mapper, clock);
    }

    SageMakerModelPackageGroupService(StorageBackend<String, ModelPackageGroup> groups, IamPolicyEvaluator policies,
                                      RegionResolver regions, ObjectMapper mapper, Clock clock) {
        this.groups = new SageMakerNamedResources<>(groups, SageMakerResourceType.MODEL_PACKAGE_GROUP,
                ModelPackageGroup.class, regions, mapper, clock);
        this.policies = policies;
        this.mapper = mapper;
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    @Override
    List<SageMakerNamedResources<?>> kept() {
        return List.of(groups);
    }

    public synchronized ObjectNode createGroup(JsonNode request, String region) {
        SageMakerRequestShapes.check("CreateModelPackageGroup", request);
        ModelPackageGroup group = groups.named(new ModelPackageGroup(), request, NAME, region);
        if (groups.find(region, group.name).isPresent()) {
            throw SageMakerService.validation("Model Package Group already exists: " + group.arn);
        }
        group.description = SageMakerService.text(request, "ModelPackageGroupDescription");
        if (request.hasNonNull("ManagedConfiguration")) {
            group.managedConfiguration = SageMakerService.map(request.path("ManagedConfiguration"));
        }
        groups.put(group);
        return mapper.createObjectNode().put(ARN, group.arn);
    }

    public synchronized ObjectNode describeGroup(JsonNode request, String region) {
        ObjectNode out = summary(group("DescribeModelPackageGroup", request, region));
        // Studio's user profile, or nothing for a caller that is none.
        out.putObject("CreatedBy");
        return out;
    }

    public synchronized ObjectNode deleteGroup(JsonNode request, String region) {
        ModelPackageGroup group = group("DeleteModelPackageGroup", request, region);
        groups.delete(group);
        policyPrincipals.keep(group.arn, null);
        return mapper.createObjectNode();
    }

    /** The caller's groups; no other account's is shared with it, so {@code CrossAccount} lists none. */
    public synchronized ObjectNode listGroups(JsonNode request, String region) {
        SageMakerRequestShapes.check("ListModelPackageGroups", request);
        boolean own = !"CrossAccount".equals(SageMakerService.text(request, "CrossAccountFilterOption"));
        return groups.list(request, region, "ModelPackageGroupSummaryList", CREATION_TIME,
                Map.of("Name", group -> group.name,
                        CREATION_TIME, group -> SageMakerNamedResources.sortable(group.creationTime)),
                group -> own, this::summary);
    }

    public synchronized ObjectNode putPolicy(JsonNode request, String region) {
        ModelPackageGroup group = group("PutModelPackageGroupPolicy", request, region);
        String policy = SageMakerService.required(request, "ResourcePolicy");
        if (!policies.readsAsPolicyDocument(policy)) {
            throw SageMakerService.validation("ResourcePolicy is not a valid policy document");
        }
        group.policy = policy;
        groups.changed(group);
        policyPrincipals.keep(group.arn, policy);
        return mapper.createObjectNode().put(ARN, group.arn);
    }

    public synchronized ObjectNode getPolicy(JsonNode request, String region) {
        ModelPackageGroup group = group("GetModelPackageGroupPolicy", request, region);
        if (group.policy == null) {
            throw SageMakerService.validation("Cannot find Model Package Group Policy of " + group.arn);
        }
        return mapper.createObjectNode().put("ResourcePolicy", policyOf(group));
    }

    /** The group's resource policy as it is shown and evaluated, null for none. */
    synchronized String policyOf(ModelPackageGroup group) {
        return policyPrincipals.shown(group.arn, group.policy);
    }

    @Override
    public synchronized Object stored(String arn) {
        return ofArn(arn).<Object>map(group -> mapper.<ObjectNode>valueToTree(group).put("policy", policyOf(group)))
                .orElse(null);
    }

    @Override
    public synchronized void restore(JsonNode stored) {
        super.restore(stored);
        policyPrincipals.keep(SageMakerService.text(stored, "arn"), SageMakerService.text(stored, "policy"));
    }

    public synchronized ObjectNode deletePolicy(JsonNode request, String region) {
        ModelPackageGroup group = group("DeleteModelPackageGroupPolicy", request, region);
        group.policy = null;
        groups.changed(group);
        policyPrincipals.keep(group.arn, null);
        return mapper.createObjectNode();
    }

    /** The group the ARN names, whichever account's it is. */
    public synchronized Optional<ModelPackageGroup> ofArn(String arn) {
        return supportsArn(arn) ? groups.find(AwsArnUtils.parse(arn)) : Optional.empty();
    }

    /** The group a request names, by its name or, another account's too, by its ARN. */
    private ModelPackageGroup group(String operation, JsonNode request, String region) {
        SageMakerRequestShapes.check(operation, request);
        String named = SageMakerService.required(request, NAME);
        String arn = AwsArnUtils.isArn(named) ? named : groups.arn(region, named);
        return ofArn(arn).filter(group -> region.equals(AwsArnUtils.parse(arn).region()))
                .orElseThrow(() -> SageMakerService.validation("ModelPackageGroup " + arn + " does not exist."));
    }

    private ObjectNode summary(ModelPackageGroup group) {
        ObjectNode out = mapper.createObjectNode();
        out.put(NAME, group.name);
        out.put(ARN, group.arn);
        if (group.description != null) {
            out.put("ModelPackageGroupDescription", group.description);
        }
        out.put(CREATION_TIME, EpochSeconds.fromMillis(group.creationTime));
        out.put("ModelPackageGroupStatus", STATUS);
        if (group.managedConfiguration != null) {
            out.set("ManagedConfiguration", mapper.valueToTree(group.managedConfiguration));
        }
        return out;
    }
}
