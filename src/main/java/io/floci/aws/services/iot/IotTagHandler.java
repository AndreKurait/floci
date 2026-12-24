package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.TagCommits;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

@ApplicationScoped
public class IotTagHandler implements TagHandler {

    private final IotService iotService;
    private final IotDomainConfigurationService domainConfigurationService;
    private final IotAuthorizerService authorizerService;
    private final IotPackageService packageService;
    private final IotCommandService commandService;
    private final IotJobTemplateService jobTemplateService;

    @Inject
    public IotTagHandler(IotService iotService, IotDomainConfigurationService domainConfigurationService,
                         IotAuthorizerService authorizerService, IotPackageService packageService,
                         IotCommandService commandService, IotJobTemplateService jobTemplateService) {
        this.iotService = iotService;
        this.domainConfigurationService = domainConfigurationService;
        this.authorizerService = authorizerService;
        this.packageService = packageService;
        this.commandService = commandService;
        this.jobTemplateService = jobTemplateService;
    }

    @Override
    public String serviceKey() {
        return "iot";
    }

    @Override
    public boolean tagsBodyIsList() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        if (isAuthorizer(arn)) {
            return authorizerService.listTagsForResource(arn);
        }
        if (IotPackageService.isPackageArn(arn)) {
            return packageService.listTagsForResource(arn);
        }
        if (IotCommandService.isCommandArn(arn)) {
            return commandService.listTagsForResource(arn);
        }
        if (IotJobTemplateService.isJobTemplateArn(arn)) {
            return jobTemplateService.listTagsForResource(arn);
        }
        return isDomainConfiguration(arn)
                ? domainConfigurationService.listTagsForResource(arn)
                : iotService.listTagsForResource(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (isAuthorizer(arn)) {
            authorizerService.tagResource(arn, tags);
        } else if (IotPackageService.isPackageArn(arn)) {
            packageService.tagResource(arn, tags);
        } else if (IotCommandService.isCommandArn(arn)) {
            commandService.retag(arn, current -> TagCommits.with(current, tags));
        } else if (IotJobTemplateService.isJobTemplateArn(arn)) {
            jobTemplateService.retag(arn, current -> TagCommits.with(current, tags));
        } else if (isDomainConfiguration(arn)) {
            domainConfigurationService.tagResource(arn, tags);
        } else {
            iotService.tagResource(arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (isAuthorizer(arn)) {
            authorizerService.untagResource(arn, tagKeys);
        } else if (IotPackageService.isPackageArn(arn)) {
            packageService.untagResource(arn, tagKeys);
        } else if (IotCommandService.isCommandArn(arn)) {
            commandService.retag(arn, current -> TagCommits.without(current, tagKeys));
        } else if (IotJobTemplateService.isJobTemplateArn(arn)) {
            jobTemplateService.retag(arn, current -> TagCommits.without(current, tagKeys));
        } else if (isDomainConfiguration(arn)) {
            domainConfigurationService.untagResource(arn, tagKeys);
        } else {
            iotService.untagResource(arn, tagKeys);
        }
    }

    /**
     * Domain configurations, authorizers, packages, commands and job templates have their own services; every other
     * IoT resource is tagged through IotService.
     */
    private static boolean isDomainConfiguration(String arn) {
        return arn != null && arn.contains((":" + IotResourceType.DOMAIN_CONFIGURATION.prefix()));
    }

    private static boolean isAuthorizer(String arn) {
        return AwsArnUtils.isArn(arn) && AwsArnUtils.parse(arn).resource().startsWith(IotResourceType.AUTHORIZER.prefix());
    }
}
