package io.floci.aws.services.appconfig;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppConfigResourceTypeTest {

    @Test
    void nestsConfigurationAndDeploymentUnderTheirEnvironment() {
        assertThat(AppConfigResourceType.APPLICATION.resource("app")).isEqualTo("application/app");
        assertThat(AppConfigResourceType.ENVIRONMENT.resource("app", "env"))
                .isEqualTo("application/app/environment/env");
        assertThat(AppConfigResourceType.CONFIGURATION_PROFILE.resource("app", "profile"))
                .isEqualTo("application/app/configurationprofile/profile");
        assertThat(AppConfigResourceType.CONFIGURATION.resource("app", "env", "profile"))
                .isEqualTo("application/app/environment/env/configuration/profile");
        assertThat(AppConfigResourceType.DEPLOYMENT.resource("app", "env", "12"))
                .isEqualTo("application/app/environment/env/deployment/12");
        assertThat(AppConfigResourceType.DEPLOYMENT_STRATEGY.resource("strategy"))
                .isEqualTo("deploymentstrategy/strategy");
    }

    @Test
    void requiresEveryParentIdentifier() {
        assertThatThrownBy(() -> AppConfigResourceType.CONFIGURATION.resource("app", "profile"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppConfigResourceType.APPLICATION.resource("app", "extra"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
