package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iot.IotCommandService;
import io.floci.aws.services.iot.IotJobTemplateService;
import io.floci.aws.services.iot.IotLoggingService;
import io.floci.aws.services.iot.IotTagHandler;
import io.floci.aws.services.iot.model.IotCommand;
import io.floci.aws.services.iot.model.IotV2LoggingOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * AWS IoT job templates and commands, whose physical ID is the one the template gives, and the logging options of a
 * Region, whose physical ID is the account's.
 */
@ApplicationScoped
public class IotJobCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String JOB_TEMPLATE = "AWS::IoT::JobTemplate";
    private static final String COMMAND = "AWS::IoT::Command";
    private static final String LOGGING = "AWS::IoT::Logging";
    private static final String TAKEN = "ConflictException";
    private static final String NOT_CONFIGURED = "NotConfiguredException";
    /** The values of a command's parameters name their type, which the API has in capitals too. */
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(
            Map.of("ExponentialRolloutRate", "exponentialRate", "RetryCriteriaList", "criteriaList"),
            Set.of("Value", "DefaultValue"), Set.of(), true);

    private final IotJobTemplateService templates;
    private final IotCommandService commands;
    private final IotLoggingService logging;
    private final IotTagHandler tagHandler;

    @Inject
    public IotJobCfnProvisioner(IotJobTemplateService templates, IotCommandService commands,
                                IotLoggingService logging, IotTagHandler tagHandler) {
        this.templates = templates;
        this.commands = commands;
        this.logging = logging;
        this.tagHandler = tagHandler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(JOB_TEMPLATE, COMMAND, LOGGING);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return JOB_TEMPLATE.equals(resourceType)
                ? properties.identifying(id -> templates.describeJobTemplate(id.getFirst(), region) != null)
                : Optional.empty();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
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
            case JOB_TEMPLATE -> jobTemplate(r, values, tags, creates, ctx);
            case COMMAND -> command(r, values, tags, creates, ctx);
            case LOGGING -> logging(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** Every property of it makes another job template when it changes. */
    private void jobTemplate(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        if (creates) {
            String id = text(values, "JobTemplateId");
            ObjectNode request = request(take(values, "Description", "Document", "DocumentSource", "JobArn",
                    "TimeoutConfig", "JobExecutionsRolloutConfig", "AbortConfig", "PresignedUrlConfig",
                    "JobExecutionsRetryConfig", "MaintenanceWindows", "DestinationPackageVersions"), tags);
            create(JOB_TEMPLATE, id, TAKEN, () -> templates.createJobTemplate(id, request, ctx.region()));
            r.setPhysicalId(id);
        }
        r.getAttributes().put("Arn", templates.describeJobTemplate(r.getPhysicalId(), ctx.region()).jobTemplateArn());
    }

    /** UpdateCommand takes the names and the deprecation, so an update leaves the other properties as they are. */
    private void command(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            String id = text(values, "CommandId");
            ObjectNode request = request(take(values, "Namespace", "DisplayName", "Description", "Payload",
                    "PayloadTemplate", "Preprocessor", "MandatoryParameters", "RoleArn"), tags);
            create(COMMAND, id, TAKEN, () -> commands.createCommand(id, request, region));
            r.setPhysicalId(id);
            if (Boolean.TRUE.equals(flag(values, "Deprecated"))) {
                commands.updateCommand(id, MAPPER.createObjectNode().put("deprecated", true), region);
            }
        } else {
            String arn = commands.getCommand(r.getPhysicalId(), region).getCommandArn();
            change(r, arn, tags, ctx, () -> commands.updateCommand(r.getPhysicalId(),
                    request(take(values, "DisplayName", "Description", "Deprecated"), Map.of()), region));
        }
        r.getAttributes().put("CommandArn", commands.getCommand(r.getPhysicalId(), region).getCommandArn());
    }

    private void logging(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String account = text(values, "AccountId");
        if (!ctx.accountId().equals(account)) {
            throw new AwsException("InvalidRequest", "AccountId must be the ID of the stack's account, "
                    + ctx.accountId() + ", not " + account + ".", 400);
        }
        ObjectNode request = request(take(values, "RoleArn", "DefaultLogLevel"), Map.of());
        if (creates) {
            IotV2LoggingOptions held = configured(region);
            // AWS deploys over logging that was set outside the stack only once it is disabled.
            if (held != null && !held.disableAllLogs()) {
                throw CfnExceptions.alreadyExists(LOGGING, account);
            }
            logging.setV2LoggingOptions(request.put("disableAllLogs", false), region);
            r.setPhysicalId(account);
        } else {
            change(r, null, Map.of(), ctx, () -> logging.setV2LoggingOptions(request, region));
        }
    }

    private IotV2LoggingOptions configured(String region) {
        try {
            return logging.getV2LoggingOptions(region);
        } catch (AwsException e) {
            if (NOT_CONFIGURED.equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private static ObjectNode request(ObjectNode values, Map<String, String> tags) {
        return IotRegistryCfnProvisioner.withTags((ObjectNode) ApiShapeConverter.convert(values, API_NAMES), tags);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return COMMAND.equals(resourceType) ? commands.getCommand(physicalId, region)
                : logging.getV2LoggingOptions(region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (COMMAND.equals(resourceType)) {
            commands.restoreCommand(MAPPER.convertValue(held, IotCommand.class), region);
        } else {
            logging.setV2LoggingOptions(held, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return tagHandler.listTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        tagHandler.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        tagHandler.untagResource(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case JOB_TEMPLATE -> templates.deleteJobTemplate(physicalId, region);
                case COMMAND -> commands.deleteCommand(physicalId, region);
                default -> {
                    if (configured(region) != null) {
                        logging.setV2LoggingOptions(MAPPER.createObjectNode().put("disableAllLogs", true), region);
                    }
                }
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
