package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticbeanstalk.ElasticBeanstalkService;
import io.floci.aws.services.elasticbeanstalk.EnvironmentRequest;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironmentTier;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Provisions Elastic Beanstalk applications and environments. {@code Ref} is the name of each. */
@ApplicationScoped
public class ElasticBeanstalkCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String APPLICATION = "AWS::ElasticBeanstalk::Application";
    private static final String ENVIRONMENT = "AWS::ElasticBeanstalk::Environment";
    private static final int APPLICATION_NAME_MAX = 100;
    private static final int ENVIRONMENT_NAME_MAX = 40;

    private final ElasticBeanstalkService beanstalk;
    private final CfnResourceAccess access;

    @Inject
    public ElasticBeanstalkCfnProvisioner(ElasticBeanstalkService beanstalk, CfnResourceAccess access) {
        this.beanstalk = beanstalk;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(APPLICATION, ENVIRONMENT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        PropertyChanges changes = ctx.changes(type, props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = APPLICATION.equals(type) ? Map.of() : ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case APPLICATION -> application(r, props, values, creates, ctx);
            case ENVIRONMENT -> environment(r, props, values, tags, creates, changes, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void application(StackResource r, JsonNode props, JsonNode values, boolean creates,
                             ProvisionContext ctx) {
        String region = ctx.region();
        String description = text(values, "Description");
        ResourceLifecycle lifecycle = lifecycle(values.path("ResourceLifecycleConfig"));
        boolean setsLifecycle = lifecycle != null
                && (creates || !ctx.leaves(APPLICATION, props, "ResourceLifecycleConfig"));
        if (setsLifecycle) {
            requirePassed(lifecycle.serviceRole(), region);
        }
        if (creates) {
            String declared = text(values, "ApplicationName");
            String name = declared != null ? declared
                    : ctx.generatePhysicalName(r.getLogicalId(), APPLICATION_NAME_MAX, false);
            if (findApplication(name, region).isPresent()) {
                throw CfnExceptions.alreadyExists(APPLICATION, name);
            }
            beanstalk.createApplication(region, name, description, Map.of(), lifecycle);
            r.setPhysicalId(name);
        } else {
            change(r, null, Map.of(), ctx, () -> {
                if (!ctx.leaves(APPLICATION, props, "Description")) {
                    beanstalk.updateApplication(region, r.getPhysicalId(), description);
                }
                if (setsLifecycle) {
                    beanstalk.updateResourceLifecycle(region, r.getPhysicalId(), lifecycle);
                }
            });
        }
    }

    private static ResourceLifecycle lifecycle(JsonNode config) {
        if (config.isMissingNode() || config.isNull()) {
            return null;
        }
        JsonNode rules = config.path("VersionLifecycleConfig");
        return new ResourceLifecycle(text(config, "ServiceRole"),
                rule(rules.path("MaxCountRule"), "MaxCount"), rule(rules.path("MaxAgeRule"), "MaxAgeInDays"));
    }

    private static ResourceLifecycle.Rule rule(JsonNode rule, String limit) {
        return rule.isObject() ? new ResourceLifecycle.Rule(flag(rule, "Enabled"), number(rule, limit),
                flag(rule, "DeleteSourceFromS3")) : null;
    }

    private void environment(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                             boolean creates, PropertyChanges changes, ProvisionContext ctx) {
        String region = ctx.region();
        String role = text(values, "OperationsRole");
        JsonNode tier = values.path("Tier");
        String template = text(values, "TemplateName");
        // A template replaces every option the environment has, so an update names only one that is new.
        EnvironmentRequest request = new EnvironmentRequest(text(values, "Description"), text(values, "VersionLabel"),
                creates || EksCfnProvisioner.changed(changes, "TemplateName", ctx) ? template : null,
                text(values, "SolutionStackName"), text(values, "PlatformArn"),
                tier.isObject() ? BeanstalkEnvironmentTier.of(text(tier, "Name"), text(tier, "Type"),
                        text(tier, "Version")) : null,
                options(values.path("OptionSettings")), List.of());
        if (creates) {
            requirePassed(role, region);
            String declared = text(values, "EnvironmentName");
            String name = declared != null ? declared
                    : ctx.generatePhysicalName(r.getLogicalId(), ENVIRONMENT_NAME_MAX, false);
            if (findEnvironment(name, region).isPresent()) {
                throw CfnExceptions.alreadyExists(ENVIRONMENT, name);
            }
            beanstalk.createEnvironment(region, text(values, "ApplicationName"), name, text(values, "CNAMEPrefix"),
                    role, request, tags);
            r.setPhysicalId(name);
        } else {
            BeanstalkEnvironment environment = required(r.getPhysicalId(), region);
            boolean takesRole = role != null && !role.equals(environment.getOperationsRole())
                    && !ctx.leaves(ENVIRONMENT, props, "OperationsRole");
            boolean dropsRole = role == null && ctx.previouslyDeclared("OperationsRole");
            if (takesRole) {
                requirePassed(role, region);
            }
            change(r, environment.getEnvironmentArn(), tags, ctx, () -> {
                if (!ctx.leavesAllBut(ENVIRONMENT, props, "OperationsRole", "Tags")) {
                    beanstalk.updateEnvironment(region, r.getPhysicalId(), null, request);
                }
                if (takesRole || dropsRole) {
                    beanstalk.setOperationsRole(region, r.getPhysicalId(), role);
                }
            });
        }
        r.getAttributes().put("EndpointURL", required(r.getPhysicalId(), region).getEndpointUrl());
    }

    static List<ConfigurationOptionSetting> options(JsonNode settings) {
        return settings.valueStream().map(option -> new ConfigurationOptionSetting(
                text(option, "Namespace"), text(option, "OptionName"), text(option, "ResourceName"),
                text(option, "Value"))).toList();
    }

    /** The stack's caller hands Elastic Beanstalk {@code role}, for which AWS asks {@code iam:PassRole}. */
    private void requirePassed(String role, String region) {
        if (role != null && access.enforces()) {
            access.requireAllowed("iam:PassRole", role,
                    Map.of("iam:PassedToService", List.of(ServicePrincipals.of("elasticbeanstalk"))), region);
        }
    }

    private Optional<BeanstalkApplication> findApplication(String name, String region) {
        return beanstalk.describeApplications(region, List.of(name)).stream().findFirst();
    }

    private Optional<BeanstalkEnvironment> findEnvironment(String name, String region) {
        return beanstalk.describeEnvironments(region, null, List.of(name), null, null, false).stream().findFirst();
    }

    private BeanstalkEnvironment required(String name, String region) {
        return findEnvironment(name, region).orElseThrow(() -> notFound(ENVIRONMENT, name));
    }

    static AwsException notFound(String resourceType, String name) {
        return new AwsException("ValidationError", "Resource of type '" + resourceType + "' with identifier '" + name
                + "' was not found.", 400);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return beanstalk.listTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        beanstalk.updateTags(region, arn, tags, List.of());
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        beanstalk.updateTags(region, arn, Map.of(), keys);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return APPLICATION.equals(resourceType)
                ? findApplication(physicalId, region).orElseThrow(() -> notFound(APPLICATION, physicalId))
                : required(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (APPLICATION.equals(resourceType)) {
            beanstalk.restoreApplication(region, MAPPER.convertValue(held, BeanstalkApplication.class));
        } else {
            beanstalk.restoreEnvironment(region, MAPPER.convertValue(held, BeanstalkEnvironment.class));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ENVIRONMENT.equals(resourceType)) {
            if (findEnvironment(physicalId, region).isPresent()) {
                beanstalk.terminateEnvironment(region, physicalId, null);
            }
        } else if (findApplication(physicalId, region).isPresent()) {
            beanstalk.deleteApplication(region, physicalId, false);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
