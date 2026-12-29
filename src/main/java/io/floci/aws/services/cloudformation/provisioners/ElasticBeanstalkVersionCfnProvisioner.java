package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticbeanstalk.ElasticBeanstalkService;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkConfigurationTemplate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions the versions and the configuration templates of Elastic Beanstalk applications. The physical ID is
 * {@code <application>|<name>}, as each has its name only within its application; {@code Ref} is the name.
 */
@ApplicationScoped
public class ElasticBeanstalkVersionCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String VERSION = "AWS::ElasticBeanstalk::ApplicationVersion";
    private static final String TEMPLATE = "AWS::ElasticBeanstalk::ConfigurationTemplate";
    private static final String SEPARATOR = "|";
    private static final int NAME_MAX = 100;

    private final ElasticBeanstalkService beanstalk;
    private final CfnOperationCaller operationCaller;

    @Inject
    public ElasticBeanstalkVersionCfnProvisioner(ElasticBeanstalkService beanstalk,
                                                 CfnOperationCaller operationCaller) {
        this.beanstalk = beanstalk;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(VERSION, TEMPLATE);
    }

    @Override
    public String referenceValue(String physicalId) {
        return name(physicalId);
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return name(physicalId);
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
        switch (r.getResourceType()) {
            case VERSION -> version(r, values, creates, ctx);
            case TEMPLATE -> template(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void version(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String application = text(values, "ApplicationName");
        String description = text(values, "Description");
        if (creates) {
            String label = ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            JsonNode source = structure(values, "SourceBundle");
            beanstalk.createApplicationVersion(operationCaller.caller(region), region, application, label, description,
                    text(source, "S3Bucket"), text(source, "S3Key"));
            r.setPhysicalId(application + SEPARATOR + label);
        } else {
            change(r, null, Map.of(), ctx, () -> beanstalk.updateApplicationVersion(region, application,
                    name(r.getPhysicalId()), description));
        }
        r.getAttributes().put("Id", name(r.getPhysicalId()));
    }

    private void template(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String application = text(values, "ApplicationName");
        String description = text(values, "Description");
        if (creates) {
            String name = ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            JsonNode source = structure(values, "SourceConfiguration");
            beanstalk.createConfigurationTemplate(region, application, name,
                    new ElasticBeanstalkService.TemplateSource(text(values, "SolutionStackName"),
                            text(values, "PlatformArn"), text(values, "EnvironmentId"),
                            text(source, "ApplicationName"), text(source, "TemplateName")), description,
                    ElasticBeanstalkCfnProvisioner.options(values.path("OptionSettings")), Map.of());
            r.setPhysicalId(application + SEPARATOR + name);
        } else {
            change(r, null, Map.of(), ctx, () -> beanstalk.updateConfigurationTemplate(region, application,
                    name(r.getPhysicalId()), description,
                    ElasticBeanstalkCfnProvisioner.options(values.path("OptionSettings")), List.of()));
        }
        r.getAttributes().put("TemplateName", name(r.getPhysicalId()));
    }

    private static String application(String physicalId) {
        return physicalId.substring(0, physicalId.lastIndexOf(SEPARATOR));
    }

    private static String name(String physicalId) {
        return physicalId.substring(physicalId.lastIndexOf(SEPARATOR) + 1);
    }

    private Optional<?> stored(String resourceType, String physicalId, String region) {
        String application = application(physicalId);
        List<String> name = List.of(name(physicalId));
        return VERSION.equals(resourceType)
                ? beanstalk.describeApplicationVersions(region, application, name).stream().findFirst()
                : beanstalk.describeConfigurationTemplates(region, application, name).stream().findFirst();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return stored(resourceType, physicalId, region)
                .orElseThrow(() -> ElasticBeanstalkCfnProvisioner.notFound(resourceType, name(physicalId)));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (VERSION.equals(resourceType)) {
            beanstalk.restoreApplicationVersion(region,
                    MAPPER.convertValue(held, BeanstalkApplicationVersion.class));
        } else {
            beanstalk.restoreConfigurationTemplate(region,
                    MAPPER.convertValue(held, BeanstalkConfigurationTemplate.class));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (stored(resourceType, physicalId, region).isEmpty()) {
            return;
        }
        if (VERSION.equals(resourceType)) {
            beanstalk.deleteApplicationVersion(region, application(physicalId), name(physicalId));
        } else {
            beanstalk.deleteConfigurationTemplate(region, application(physicalId), name(physicalId));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        // neither type has tags in a template
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        // neither type has tags in a template
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
