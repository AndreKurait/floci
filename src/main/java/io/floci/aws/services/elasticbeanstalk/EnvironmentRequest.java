package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironmentTier;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;

import java.util.List;

/** What a CreateEnvironment or an UpdateEnvironment sets, null or empty for what it leaves out. */
public record EnvironmentRequest(String description, String versionLabel, String templateName,
                                 String solutionStackName, String platformArn, BeanstalkEnvironmentTier tier,
                                 List<ConfigurationOptionSetting> optionSettings,
                                 List<ConfigurationOptionSetting> optionsToRemove) {
}
