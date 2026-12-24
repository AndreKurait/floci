package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkConfigurationTemplate;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;

import java.time.Instant;
import java.util.List;

/** The configuration of an environment or of a template, the name of the other being null. */
public record ConfigurationSettings(String applicationName, String environmentName, String templateName,
                                    String description, String solutionStackName, String platformArn,
                                    Instant dateCreated, Instant dateUpdated,
                                    List<ConfigurationOptionSetting> optionSettings) {

    static ConfigurationSettings of(BeanstalkEnvironment environment) {
        return new ConfigurationSettings(environment.getApplicationName(), environment.getEnvironmentName(), null,
                environment.getDescription(), environment.getSolutionStackName(), environment.getPlatformArn(),
                environment.getDateCreated(), environment.getDateUpdated(),
                List.copyOf(environment.getOptionSettings()));
    }

    static ConfigurationSettings of(BeanstalkConfigurationTemplate template) {
        return new ConfigurationSettings(template.getApplicationName(), null, template.getTemplateName(),
                template.getDescription(), template.getSolutionStackName(), template.getPlatformArn(),
                template.getDateCreated(), template.getDateUpdated(), List.copyOf(template.getOptionSettings()));
    }
}
