package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AppConfigResourceArnsTest {
    private static final String ACCOUNT = "111122223333";

    @ParameterizedTest
    @CsvSource({"1,1", "01,1", "+1,1", "-0,0", "2147483647,2147483647",
            "2147483648,2147483648", "invalid,invalid"})
    void deploymentPathsUseTheControllersIntegerValue(String pathNumber, String expectedNumber) {
        Fixture fixture = fixture("us-east-1");
        String prefix = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + fixture.application()
                + "/environment/" + fixture.environment() + "/deployment/";
        Map<String, String> variables = Map.of("ApplicationId", fixture.application(),
                "EnvironmentId", fixture.environment(), "DeploymentNumber", pathNumber);

        assertEquals(prefix + expectedNumber,
                fixture.arns().findByVariables("deployment", variables, "us-east-1").orElseThrow());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void theSameFinderResolvesStoredNamesAndTags(String region, String partition) {
        Fixture fixture = fixture(region);
        fixture.service().tagApplication(fixture.application(), Map.of("team", "data"));
        String prefix = "arn:" + partition + ":appconfig:" + region + ":" + ACCOUNT + ":application/";
        assertEquals(prefix + fixture.application(),
                fixture.arns().resolveStoredArn(prefix + "orders").orElseThrow());
        assertEquals(Map.of("team", "data"), fixture.arns().storedTags(prefix + fixture.application()));
        assertTrue(fixture.arns().storedTags(prefix + "absent").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void namesAndIdsAuthorizeTheSameResources(String region, String partition) {
        Fixture fixture = fixture(region);
        String prefix = "arn:" + partition + ":appconfig:" + region + ":" + ACCOUNT + ":";
        Map<String, String> names = Map.of("ApplicationId", "orders", "EnvironmentId", "production",
                "ConfigurationProfileId", "settings", "DeploymentNumber", "42");
        Map<String, String> ids = Map.of("ApplicationId", fixture.application(), "EnvironmentId", fixture.environment(),
                "ConfigurationProfileId", fixture.profile(), "DeploymentNumber", "42");
        String application = "application/" + fixture.application();
        assertEquals(prefix + application, fixture.arns().find("application", List.of("orders"), region).orElseThrow());
        assertEquals(prefix + application,
                fixture.arns().find("application", List.of(fixture.application()), region).orElseThrow());
        Map<String, String> resources = Map.of(
                "application", application,
                "environment", application + "/environment/" + fixture.environment(),
                "configurationprofile", application + "/configurationprofile/" + fixture.profile(),
                "hostedconfigurationversion", application + "/configurationprofile/" + fixture.profile(),
                "configuration", application + "/environment/" + fixture.environment()
                        + "/configuration/" + fixture.profile(),
                "deployment", application + "/environment/" + fixture.environment() + "/deployment/42");
        resources.forEach((type, resource) -> {
            assertEquals(prefix + resource, fixture.arns().findByVariables(type, names, region).orElseThrow());
            assertEquals(prefix + resource, fixture.arns().findByVariables(type, ids, region).orElseThrow());
        });
        assertTrue(fixture.arns().findByVariables("configurationprofile",
                Map.of("ApplicationId", fixture.application()), region).isEmpty());
        assertTrue(fixture.arns().findByVariables("application", names, "eu-west-1").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void authorizationDoesNotConsumeTheTokenOrReinterpretADeletedProfile(String region, String partition) {
        Fixture fixture = fixture(region);
        String token = fixture.data().startConfigurationSession(Map.of(
                "ApplicationIdentifier", "orders", "EnvironmentIdentifier", "production",
                "ConfigurationProfileIdentifier", "settings"));
        String arn = "arn:" + partition + ":appconfig:" + region + ":" + ACCOUNT
                + ":application/" + fixture.application() + "/environment/" + fixture.environment()
                + "/configuration/" + fixture.profile();
        assertEquals(List.of(arn), fixture.arns().through("ConfigurationToken", token, region));
        assertEquals(List.of(arn), fixture.arns().through("ConfigurationToken", token, region));
        String next = fixture.data().getLatestConfiguration(token).nextPollConfigurationToken();
        assertEquals("BadRequestException",
                assertThrows(AwsException.class, () -> fixture.arns().through("ConfigurationToken", token, region))
                        .getErrorCode());
        assertEquals(List.of(arn), fixture.arns().through("ConfigurationToken", next, region));

        // A deleted profile's ID must not be reinterpreted as a different profile's name.
        fixture.service().deleteConfigurationProfileById(fixture.application(), fixture.profile());
        fixture.service().createConfigurationProfile(fixture.application(),
                Map.of("Name", fixture.profile(), "LocationUri", "hosted"));
        assertEquals(List.of(arn), fixture.arns().through("ConfigurationToken", next, region));
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void storedTagsUseOnlyExactApplicationIdsInTheCurrentAccountAndRegion(String region, String partition) {
        Fixture fixture = fixture(region);
        Map<String, String> tags = new HashMap<>();
        tags.put("protected", "true");
        tags.put("empty", "");
        fixture.service().setApplicationTags(fixture.application(), tags);
        String prefix = "arn:" + partition + ":appconfig:" + region + ":" + ACCOUNT + ":";
        String arn = prefix + "application/" + fixture.application();
        assertEquals(Map.of("protected", "true", "empty", ""), fixture.arns().storedTags(arn));
        assertTrue(fixture.arns().storedTags(arn.replace(ACCOUNT, "999900001111")).isEmpty());
        assertTrue(fixture.arns().storedTags(arn.replace(region, "eu-west-1")).isEmpty());
        assertTrue(fixture.arns().storedTags(prefix + "application/orders").isEmpty());
        assertTrue(fixture.arns().storedTags(arn + "/environment/" + fixture.environment()).isEmpty());
        assertTrue(fixture.arns().storedTags(arn.replace(":appconfig:", ":ec2:")).isEmpty());
        assertTrue(fixture.arns().storedTags("invalid").isEmpty());
        assertTrue(fixture.arns().storedTags(arn.replace("arn:" + partition + ":", "arn:aws-iso:")).isEmpty());
        fixture.service().deleteApplicationById(fixture.application());
        String replacement = fixture.service().createApplication(Map.of("Name", fixture.application())).getId();
        fixture.service().setApplicationTags(replacement, Map.of("protected", "false"));
        assertTrue(fixture.arns().storedTags(arn).isEmpty());
    }

    private static Fixture fixture(String region) {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(region, ACCOUNT);
        AppConfigService service = new AppConfigService(storage, regions, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        AppConfigDataService data = new AppConfigDataService(storage, service, new ObjectMapper(), regions);
        String app = service.createApplication(Map.of("Name", "orders")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        String profile = service.createConfigurationProfile(app,
                Map.of("Name", "settings", "LocationUri", "hosted")).getId();
        return new Fixture(service, data, new AppConfigResourceArns(service, data, regions, new AppConfigRequestTargets(service)), app, env, profile);
    }

    private record Fixture(AppConfigService service, AppConfigDataService data, AppConfigResourceArns arns,
                           String application, String environment, String profile) {}
}
