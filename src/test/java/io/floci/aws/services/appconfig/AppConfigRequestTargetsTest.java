package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AppConfigRequestTargetsTest {
    private final AppConfigService service = new AppConfigService(new InMemoryStorageFactory("000000000000"),
            new RegionResolver("us-east-1", "000000000000"));
    private final AppConfigRequestTargets targets = new AppConfigRequestTargets(service);

    @Test
    void requestKeepsResolvedIdentityButReadsUpdatedEnvironmentById() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String original = service.createEnvironment(app, Map.of("Name", "production")).getId();
        String sibling = service.createEnvironment(app, Map.of("Name", "staging")).getId();
        assertEquals(original, targets.environment("orders", "production").environmentId());
        service.updateEnvironment(app, original, Map.of("Name", "retired", "Description", "updated"));
        service.updateEnvironment(app, sibling, Map.of("Name", "production"));
        Environment selected = targets.getEnvironment("orders", "production");
        assertEquals(original, selected.getId());
        assertEquals("updated", selected.getDescription());
        assertEquals(sibling, new AppConfigRequestTargets(service).getEnvironment("orders", "production").getId());
    }

    /** The pinned read reports the State the deployments give the environment, not the stored one. */
    @Test
    void pinnedEnvironmentReadReportsTheDeploymentState() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        String profile = service.createConfigurationProfile(app,
                Map.of("Name", "profile", "LocationUri", "hosted")).getId();
        service.createHostedConfigurationVersion(app, profile, "{}".getBytes(StandardCharsets.UTF_8),
                "application/json", null);
        assertEquals("ReadyForDeployment", targets.getEnvironment("orders", "production").getState());
        String strategy = service.createDeploymentStrategy(Map.of("Name", "slow",
                "DeploymentDurationInMinutes", 10, "FinalBakeTimeInMinutes", 5)).getId();
        service.startDeployment(app, env, Map.of("ConfigurationProfileId", profile, "ConfigurationVersion", "1",
                "DeploymentStrategyId", strategy));
        assertEquals("Deploying", service.getEnvironment(app, env).getState());
        assertEquals("Deploying", targets.getEnvironment("orders", "production").getState());
        assertEquals("Deploying", new AppConfigRequestTargets(service).getEnvironment(app, env).getState());
    }

    @Test
    void parentAndEnvironmentResolutionUseTheSameApplicationIdentity() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        String other = service.createApplication(Map.of("Name", "other")).getId();
        service.createEnvironment(other, Map.of("Name", "production"));
        assertEquals(app, targets.application("orders"));
        service.updateApplication(app, Map.of("Name", "retired"));
        service.updateApplication(other, Map.of("Name", "orders"));
        assertEquals(env, targets.getEnvironment("orders", "production").getId());
    }

    @Test
    void deletedIdIsNeverReinterpretedAsAName() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String original = service.createEnvironment(app, Map.of("Name", "production")).getId();
        targets.environment(app, original);
        service.deleteEnvironment(app, original, null);
        service.createEnvironment(app, Map.of("Name", original));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> targets.getEnvironment(app, original)).getErrorCode());
    }

    @Test
    void missingSelectionCannotBecomeANewTargetDuringTheRequest() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String missing = "Environment with Application Id " + app
                + " and Environment Id production could not be found for account 000000000000.";
        assertEquals(missing, assertThrows(AwsException.class,
                () -> targets.environment(app, "production")).getMessage());
        service.createEnvironment(app, Map.of("Name", "production"));
        assertEquals(missing, assertThrows(AwsException.class,
                () -> targets.getEnvironment(app, "production")).getMessage());
    }

    @Test
    void missingApplicationRetainsItsOriginalError() {
        String missing = "Application with Id orders could not be found for account 000000000000.";
        assertEquals(missing, assertThrows(AwsException.class,
                () -> targets.environment("orders", "production")).getMessage());
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        service.createEnvironment(app, Map.of("Name", "production"));
        assertEquals(missing, assertThrows(AwsException.class,
                () -> targets.getEnvironment("orders", "production")).getMessage());
    }

    @Test
    void handlerWithoutPriorIamResolutionStillAcceptsNames() {
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        assertEquals(env, targets.getEnvironment("orders", "production").getId());
    }
}
