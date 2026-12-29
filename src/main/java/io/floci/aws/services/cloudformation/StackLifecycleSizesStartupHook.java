package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.S3CfnProvisioner;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Gives the lifecycle rules of the buckets in stacks the object sizes their templates declare. An earlier version left
 * {@code ObjectSizeGreaterThan} and {@code ObjectSizeLessThan} out, so the rules expired every object of their prefix,
 * and the stored rules would go on doing so until the next update of the stack.
 *
 * <p>Only rules that are exactly what that version wrote for the stored template are changed. Where a bucket's rules
 * have no sizes and are anything else, somebody may have set them since: they stay, and a warning names the bucket.
 *
 * <p>It runs before the first lifecycle sweep, and reads the stored stacks itself: creating
 * {@link CloudFormationService} takes up interrupted operations, which wait for the HTTP server.
 */
@ApplicationScoped
public class StackLifecycleSizesStartupHook implements StartupHook {

    private static final Logger LOG = Logger.getLogger(StackLifecycleSizesStartupHook.class);
    private static final String BUCKET = "AWS::S3::Bucket";

    private final EmulatorConfig config;
    private final StorageFactory storageFactory;
    private final ObjectMapper objectMapper;
    private final S3CfnProvisioner buckets;

    @Inject
    public StackLifecycleSizesStartupHook(EmulatorConfig config, StorageFactory storageFactory,
                                          ObjectMapper objectMapper, S3CfnProvisioner buckets) {
        this.config = config;
        this.storageFactory = storageFactory;
        this.objectMapper = objectMapper;
        this.buckets = buckets;
    }

    @Override
    public String startupHookName() {
        return "S3 lifecycle rules of stacks";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 65;
    }

    @Override
    public void onStartup() {
        // Memory storage holds no stack from before the start.
        if (!StorageSettings.MEMORY.equals(config.storage().mode())) {
            restoreSizes();
        }
    }

    void restoreSizes() {
        AccountAwareStorageBackend<Stack> stacks = storageFactory.create("cloudformation", "cloudformation-stacks.json",
                new TypeReference<Map<String, Stack>>() {}, WriteProfile.APPEND_HEAVY);
        for (AccountEntry<Stack> entry : stacks.scanAllAccountEntries(key -> true)) {
            Stack stack = entry.value();
            String accountId = stack.getAccountId() == null ? entry.accountId() : stack.getAccountId();
            List<Deployment> deployments = deployments(stack);
            if (deployments.isEmpty()) {
                continue;
            }
            for (StackResource resource : stack.resourcesSnapshot().values()) {
                if (BUCKET.equals(resource.getResourceType()) && resource.getPhysicalId() != null) {
                    RequestScopes.runAs(accountId, stack.getRegion(),
                            () -> restoreSizes(stack, resource, deployments, accountId));
                }
            }
        }
    }

    private void restoreSizes(Stack stack, StackResource bucket, List<Deployment> deployments, String accountId) {
        String name = bucket.getPhysicalId();
        if (!buckets.hasLifecycleRulesWithoutSizes(name)) {
            return;
        }
        boolean declared = false;
        for (Deployment deployment : deployments) {
            try {
                JsonNode template = new CloudFormationTemplateParser(objectMapper).parse(deployment.template());
                CloudFormationTemplateEngine engine = engine(stack, template, deployment.parameters(), accountId);
                JsonNode properties = engine.omitNoValue(
                        template.path("Resources").path(bucket.getLogicalId()).path("Properties"));
                if (!S3CfnProvisioner.declaresLifecycleSizes(properties)) {
                    continue;
                }
                declared = true;
                ProvisionContext context = new ProvisionContext(engine, stack.getRegion(), accountId,
                        stack.getStackName(), name);
                if (buckets.restoreLifecycleSizes(name, properties, context)) {
                    LOG.warnv("The lifecycle rules of bucket {0} have the object sizes again that stack {1} declares. "
                            + "An earlier version left them out, and may have expired objects of other sizes",
                            name, stack.getStackName());
                    return;
                }
            } catch (CloudFormationTemplateParser.TemplateFormatException | RuntimeException e) {
                declared = true;
                LOG.warnv("Could not read what stack {0} declares for bucket {1}: {2}", stack.getStackName(), name,
                        e.getMessage());
            }
        }
        if (declared) {
            LOG.warnv("The lifecycle rules of bucket {0} apply to objects of every size, though stack {1} declares "
                    + "object sizes for them. They are not the rules of its template, so they stay as they are: set "
                    + "them again if they are to have the sizes", name, stack.getStackName());
        }
    }

    private CloudFormationTemplateEngine engine(Stack stack, JsonNode template, Map<String, String> given,
                                                String accountId) {
        String region = stack.getRegion();
        Map<String, String> parameters = CloudFormationService.resolveDefaultParameters(template, given);
        Map<String, Boolean> conditions = CloudFormationService.resolveConditions(objectMapper, template, parameters,
                stack.getStackName(), stack.getStackId(), region, accountId);
        return CloudFormationService.storedEngine(objectMapper, stack, template, parameters, conditions, region,
                accountId, name -> exports().getForAccount(accountId, CloudFormationService.exportKey(region, name))
                        .orElse(null));
    }

    private AccountAwareStorageBackend<String> exports() {
        return storageFactory.create("cloudformation", "cloudformation-exports.json",
                new TypeReference<Map<String, String>>() {});
    }

    /** What the buckets of the stack may be deployed from, if it declares an object size: an interrupted update too. */
    private static List<Deployment> deployments(Stack stack) {
        List<Deployment> deployments = new ArrayList<>();
        Map<String, String> resolved = stack.resolvedParametersSnapshot();
        deployments.add(new Deployment(
                stack.getDeployedTemplateBody() == null ? stack.getTemplateBody() : stack.getDeployedTemplateBody(),
                resolved.isEmpty() ? stack.parametersSnapshot() : resolved));
        StackUpdateSnapshot previous = stack.getUpdateRollbackSnapshot();
        // An update that is only cleaning up is committed.
        if (previous != null && !"UPDATE_COMPLETE_CLEANUP_IN_PROGRESS".equals(stack.getStatus())) {
            deployments.add(new Deployment(previous.templateBody(), previous.deployedParameters()));
        }
        deployments.removeIf(deployment -> deployment.template() == null
                || !deployment.template().contains("ObjectSize"));
        return deployments;
    }

    private record Deployment(String template, Map<String, String> parameters) {
    }
}
