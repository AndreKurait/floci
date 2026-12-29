package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.AmplifyGen3TestService;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::AmplifyGen3::*} against the real service on in-memory storage. */
class AmplifyGen3CfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "site";
    private static final String APP = "AWS::AmplifyGen3::App";
    private static final String ENVIRONMENT = "AWS::AmplifyGen3::Environment";
    private static final String ARN = "arn:aws:amplifygen3:eu-west-1:000000000000:app/shop";
    private static final String LOGS =
            "arn:aws:logs:eu-west-1:000000000000:log-group:/aws/amplifygen3/shop/production/access-logs";
    private static final String ROLE = "\"EnvironmentRoleArn\":\"arn:aws:iam::000000000000:role/site\"";
    private static final String PREVIEW = "\"PreviewEnvironment\":{" + ROLE + "}";
    private static final String PLAIN = "\"ProductionEnvironment\":{" + ROLE + "}," + PREVIEW;

    private final MutableClock clock = new MutableClock();
    private final AmplifyGen3Service service = spy(AmplifyGen3TestService.create(ACCOUNT, REGION,
            mock(CloudWatchLogsService.class), clock));
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final AmplifyGen3CfnProvisioner provisioner = new AmplifyGen3CfnProvisioner(service, config);
    private final CloudFormationTemplateEngine engine =
            CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, STACK, MAPPER, value -> value);
    /** The properties each resource was last provisioned with, the previous ones of its next update. */
    private final Map<StackResource, JsonNode> applied = new IdentityHashMap<>();

    @BeforeEach
    void enableTheService() {
        when(config.services().amplifygen3().enabled()).thenReturn(true);
    }

    @Test
    void theTypesFollowTheServiceBeingTurnedOff() {
        assertFalse(provisioner.serviceDisabled());

        when(config.services().amplifygen3().enabled()).thenReturn(false);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.amplifygen3.enabled", provisioner.serviceEnabledFlag());
    }

    @Test
    void appHasItsAttributesAndTheSettingsOfItsEnvironments() {
        StackResource resource = create(APP, app("""
                "ProductionEnvironment":{%s,"EnvironmentRolePermissionMode":"FULL",
                  "EnvironmentVariables":[{"Key":"A","Value":"1","Type":"PLAINTEXT"}],
                  "Backend":{"Auth":{"siteUrl":"https://example.com"}}},
                "Backend":{},"Tags":[{"Key":"team","Value":"web"}],""".formatted(ROLE) + PREVIEW));

        assertEquals(ARN, resource.getPhysicalId());
        assertEquals(Map.of("AppArn", ARN, "CreatedAt", dateTime(service.getApp("shop", REGION).createdAt()),
                "ProductionEnvironment.EnvironmentName", "production",
                "ProductionEnvironment.EnvironmentArn", ARN + "/environment/production",
                "ProductionEnvironment.CreatedAt", dateTime(environment("production").createdAt()),
                "ProductionEnvironment.Web.AccessLogConfig.CloudWatchLogsConfig.LogGroupArn", LOGS,
                "PreviewEnvironment.EnvironmentName", "preview",
                "PreviewEnvironment.EnvironmentArn", ARN + "/environment/preview",
                "PreviewEnvironment.CreatedAt", dateTime(environment("preview").createdAt())), resource.getAttributes());
        Gen3Environment production = environment("production");
        assertEquals("FULL", production.settings().get("EnvironmentRolePermissionMode").stringValue());
        assertEquals("{\"siteUrl\":\"https://example.com\"}",
                production.settings().at("/Backend/Auth").stringValue());
        assertEquals(Set.of("A"), production.variables().keySet());
        assertEquals(Map.of("team", "web"), service.listTags(REGION, ARN));
    }

    @Test
    void updateRemovesTheBackendVariablesAndTagsItDrops() {
        StackResource resource = create(APP, app("""
                "Web":{"BuildConfig":{"InstallCommand":"npm ci","BuildCommand":"make","OutputDirectory":"dist"}},
                "Backend":{},"Tags":[{"Key":"team","Value":"web"}],
                "ProductionEnvironment":{%s,"Backend":{"Database":{"BackupRetentionDays":3}},
                  "EnvironmentVariables":[{"Key":"A","Value":"1","Type":"PLAINTEXT"}]},""".formatted(ROLE) + PREVIEW));
        Gen3App before = service.getApp("shop", REGION);
        clock.advance(Duration.ofSeconds(1));

        update(resource, app(PLAIN));

        Gen3App after = service.getApp("shop", REGION);
        assertEquals(Set.of("Web"), Set.copyOf(after.settings().propertyNames()));
        assertFalse(environment("production").settings().has("Backend"));
        assertTrue(environment("production").variables().isEmpty());
        assertTrue(after.tags().isEmpty());

        provisioner.rollbackUpdate(resource);
        assertEquals(before, service.getApp("shop", REGION));
    }

    @Test
    void repositoryChangesInPlaceAndAnEnvironmentCanLeaveIt() {
        String source = ",\"SourceConfig\":{\"GitHubSource\":{\"RepositoryUrl\":\"https://github.com/o/%s\","
                + "\"ProductionBranch\":\"main\"}}";
        StackResource app = create(APP, app(PLAIN + source.formatted("old")));
        update(app, app(PLAIN + source.formatted("new")));
        assertEquals("{\"GitHubSource\":{\"RepositoryUrl\":\"https://github.com/o/new\"}}",
                service.getApp("shop", REGION).settings().get("SourceConfig").toString());

        for (String replacing : List.of(PLAIN, PLAIN + source.formatted("new").replace("main", "trunk"))) {
            assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                    + "Rename shop and update the stack again.",
                    assertThrows(AwsException.class, () -> update(app, app(replacing))).getMessage());
        }

        StackResource custom = create(ENVIRONMENT,
                qa(",\"SourceConfig\":{\"GitSource\":{\"BranchMatchPatterns\":[\"dev\"]}}"));
        assertEquals("PUSH", environment("qa").settings()
                .at("/SourceConfig/GitSource/DeploymentTriggerEvents/0").stringValue());
        update(custom, qa(""));
        assertFalse(environment("qa").settings().has("SourceConfig"));
    }

    @Test
    void rollbackOfAnAppKeepsItsCustomEnvironmentsAsTheyAre() {
        StackResource app = create(APP, app(PLAIN));
        StackResource custom = create(ENVIRONMENT, qa(""));
        update(app, app(PLAIN + ",\"Backend\":{}"));
        update(custom, qa(",\"EnvironmentRolePermissionMode\":\"FULL\""));

        provisioner.rollbackUpdate(app);

        assertFalse(service.getApp("shop", REGION).settings().has("Backend"));
        assertEquals("FULL", environment("qa").settings().get("EnvironmentRolePermissionMode").stringValue());
    }

    /** What was made again under the name since the update is not the stack's, nor is an environment that is gone. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackLeavesAnotherOneOfTheSameNameAlone(boolean ofAnApp) {
        String full = ",\"EnvironmentRolePermissionMode\":\"FULL\"";
        StackResource app = create(APP, app(PLAIN));
        StackResource resource = ofAnApp ? app : create(ENVIRONMENT, qa(""));
        update(resource, ofAnApp ? app(PLAIN + ",\"Backend\":{}") : qa(full));
        clock.advance(Duration.ofSeconds(1));
        if (ofAnApp) {
            service.deleteApp("shop", REGION);
            create(APP, app(PLAIN.replace("/site", "/other")));
        } else {
            service.deleteEnvironment("shop", "qa", REGION);
            assertEquals("ResourceNotFoundException",
                    assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource)).getErrorCode());
            create(ENVIRONMENT, qa("").replace("/site", "/other"));
        }
        Gen3App made = service.getApp("shop", REGION);

        assertEquals("ConflictException",
                assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource)).getErrorCode());

        assertEquals(made, service.getApp("shop", REGION));
    }

    @Test
    void newNameReplacesTheApp() {
        StackResource app = create(APP, app(PLAIN));

        update(app, app(PLAIN).replace("shop", "store"));

        assertEquals(ARN.replace("shop", "store"), app.getPhysicalId());
        assertEquals("store", service.getApp("store", REGION).name());
    }

    @Test
    void rollbackOfADroppedBackendReturnsTheSettingsOfCustomEnvironments() {
        StackResource app = create(APP, app(PLAIN + ",\"Backend\":{}"));
        create(ENVIRONMENT, qa(",\"Backend\":{\"Database\":{\"BackupRetentionDays\":3}}"));
        Gen3App before = service.getApp("shop", REGION);

        update(app, app(PLAIN));
        assertFalse(environment("qa").settings().has("Backend"));

        provisioner.rollbackUpdate(app);
        assertEquals(before, service.getApp("shop", REGION));
    }

    @Test
    void dataOfADroppedBackendGoesOnlyWithTheWholeUpdate() {
        StackResource app = create(APP, app(PLAIN + ",\"Backend\":{}"));
        String wrong = PREVIEW.replace("}", ",\"EnvironmentVariables\":[{\"Key\":\"A\",\"Type\":\"PLAINTEXT\"}]}");

        assertThrows(AwsException.class, () -> update(app, app(PLAIN.replace(PREVIEW, wrong))));
        verify(service, never()).deleteBranches(any(), any());

        update(app, app(PLAIN));
        verify(service, never()).deleteBranches(any(), any());
        provisioner.completeUpdate(app);
        verify(service).deleteBranches("shop", REGION);
        provisioner.completeUpdate(app);
        verify(service).deleteBranches("shop", REGION);
    }

    @Test
    void dataOfADroppedBackendStaysWhenAnotherResourceFailsTheUpdate() {
        StackResource app = create(APP, app(PLAIN + ",\"Backend\":{}"));
        update(app, app(PLAIN));

        provisioner.rollbackUpdate(app);
        provisioner.completeUpdate(app);

        assertTrue(service.getApp("shop", REGION).settings().has("Backend"));
        verify(service, never()).deleteBranches(any(), any());
    }

    @Test
    void anUpdateThatKeepsTheBackendKeepsItsData() {
        StackResource app = create(APP, app(PLAIN + ",\"Backend\":{}"));
        update(app, app(PLAIN + ",\"Backend\":{\"MigrationsDirectory\":\"db\"}"));

        provisioner.completeUpdate(app);

        verify(service, never()).deleteBranches(any(), any());
    }

    @Test
    void reservedTagsAreLeftOutOfCreatesAndUpdates() {
        String tags = ",\"Tags\":[{\"Key\":\"floci:x\",\"Value\":\"1\"},{\"Key\":\"team\",\"Value\":\"%s\"}]";
        StackResource app = create(APP, app(PLAIN + tags.formatted("web")));

        update(app, app(PLAIN + tags.formatted("site")));

        assertEquals(Map.of("team", "site"), service.listTags(REGION, ARN));
    }

    @Test
    void accessLogGroupIsAnAttributeWhileLogsAreDelivered() {
        String attribute = "Web.AccessLogConfig.CloudWatchLogsConfig.LogGroupArn";
        String logs = ",\"Web\":{\"AccessLogConfig\":{\"CloudWatchLogsConfig\":{\"Status\":\"%s\"}}}";
        create(APP, app(PLAIN));
        StackResource custom = create(ENVIRONMENT, qa(logs.formatted("ENABLED")));
        assertEquals(LOGS.replace("production", "qa"), custom.getAttributes().get(attribute));

        update(custom, qa(logs.formatted("DISABLED")));

        assertFalse(custom.getAttributes().containsKey(attribute));
    }

    /** An update was asked for the right of what the template changes alone, and what others changed stays. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void updateWritesOnlyWhatTheTemplateChangesOfAnEnvironment(boolean ofTheApp) {
        String name = ofTheApp ? "production" : "qa";
        if (!ofTheApp) {
            create(APP, app(PLAIN));
        }
        UnaryOperator<String> template = settings -> ofTheApp
                ? app("\"ProductionEnvironment\":{" + ROLE + settings + "}," + PREVIEW) : qa(settings);
        String settings = ",\"EnvironmentRolePermissionMode\":\"%s\",\"EnvironmentVariables\":[%s]";
        StackResource resource = create(ofTheApp ? APP : ENVIRONMENT,
                template.apply(settings.formatted("SCOPED", variable("A", "1") + "," + variable("B", "1"))));
        service.putVariables("shop", name, MAPPER.readTree(
                "{\"EnvironmentVariables\":[" + variable("A", "2") + "," + variable("C", "2") + "]}"), REGION);
        clearInvocations(service);

        update(resource, template.apply(settings.formatted("FULL", variable("A", "1") + "," + variable("B", "1"))));

        verify(service, never()).putVariables(any(), any(), any(), any());
        assertEquals(Map.of("A", "2", "B", "1", "C", "2"), variables(name));
        assertEquals("FULL", environment(name).settings().get("EnvironmentRolePermissionMode").stringValue());

        service.updateEnvironment("shop", name,
                MAPPER.readTree("{\"EnvironmentRolePermissionMode\":\"SCOPED\"}"), REGION);
        clearInvocations(service);
        update(resource, template.apply(settings.formatted("FULL", variable("A", "3"))));

        verify(service, never()).updateEnvironment(any(), any(), any(), any());
        verify(service, never()).updateApp(any(), any(), any());
        assertEquals(Map.of("A", "3", "C", "2"), variables(name));
        assertEquals("SCOPED", environment(name).settings().get("EnvironmentRolePermissionMode").stringValue());
    }

    @Test
    void updateOfAnAppsWebSettingsLeavesItsRepository() {
        String source = ",\"SourceConfig\":{\"GitHubSource\":{\"RepositoryUrl\":\"https://github.com/o/%s\","
                + "\"ProductionBranch\":\"main\"}}";
        String web = ",\"Web\":{\"BuildConfig\":{\"InstallCommand\":\"npm ci\",\"BuildCommand\":\"%s\","
                + "\"OutputDirectory\":\"dist\"}}";
        StackResource app = create(APP, app(PLAIN + source.formatted("old") + web.formatted("make")));
        service.updateApp("shop", MAPPER.readTree("{" + source.formatted("outside").substring(1)
                .replace(",\"ProductionBranch\":\"main\"", "") + "}"), REGION);

        update(app, app(PLAIN + source.formatted("old") + web.formatted("build")));

        JsonNode settings = service.getApp("shop", REGION).settings();
        assertEquals("https://github.com/o/outside", settings.at("/SourceConfig/GitHubSource/RepositoryUrl").asString());
        assertEquals("build", settings.at("/Web/BuildConfig/BuildCommand").asString());
    }

    /** Its environments would keep settings of a backend that is gone. */
    @Test
    void appKeepsItsBackendAsLongAsAnEnvironmentHasSettingsOfIt() {
        String production = "\"ProductionEnvironment\":{" + ROLE
                + ",\"Backend\":{\"Database\":{\"BackupRetentionDays\":3}}}," + PREVIEW;
        StackResource app = create(APP, app(production + ",\"Backend\":{}"));
        Gen3App before = service.getApp("shop", REGION);

        assertThrows(AwsException.class, () -> update(app, app(production)));

        assertEquals(before, service.getApp("shop", REGION));
    }

    private static String variable(String key, String value) {
        return "{\"Key\":\"" + key + "\",\"Value\":\"" + value + "\",\"Type\":\"PLAINTEXT\"}";
    }

    private Map<String, String> variables(String name) {
        return environment(name).variables().entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, variable -> variable.getValue().value()));
    }

    /** A variable that the template has as before may have been changed since, or taken away. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void updatePutsAndDeletesOnlyTheVariablesTheTemplateChanges(boolean ofTheApp) {
        if (!ofTheApp) {
            create(APP, app(PLAIN));
        }
        String name = ofTheApp ? "production" : "qa";
        UnaryOperator<String> template = variables -> ofTheApp ? app("\"ProductionEnvironment\":{" + ROLE
                + ",\"EnvironmentVariables\":[" + variables + "]}," + PREVIEW)
                : qa(",\"EnvironmentVariables\":[" + variables + "]");
        StackResource resource = create(ofTheApp ? APP : ENVIRONMENT, template.apply(variable("A", "1") + ","
                + variable("B", "1") + "," + variable("C", "1") + "," + variable("D", "1")));
        service.putVariables("shop", name, MAPPER.readTree("{\"EnvironmentVariables\":["
                + variable("A", "outside") + "," + variable("E", "outside") + "]}"), REGION);
        service.deleteVariables("shop", name, List.of("B", "D"), REGION);

        clearInvocations(service);
        update(resource, template.apply(variable("A", "1") + "," + variable("B", "1")));
        verify(service, never()).putVariables(any(), any(), any(), any());
        verify(service).deleteVariables("shop", name, List.of("C"), REGION);
        assertEquals(Map.of("A", "outside", "E", "outside"), variables(name));

        clearInvocations(service);
        update(resource, template.apply(variable("A", "1") + "," + variable("B", "2") + "," + variable("F", "2")));
        verify(service, never()).deleteVariables(any(), any(), any(), any());
        assertEquals(Map.of("A", "outside", "B", "2", "E", "outside", "F", "2"), variables(name));
    }

    @Test
    void updateThatFailsKeepsTheVariablesItHadDeleted() {
        String variables = ",\"EnvironmentVariables\":[{\"Key\":\"%s\",\"Type\":\"PLAINTEXT\"%s}]";
        create(APP, app(PLAIN));
        StackResource custom = create(ENVIRONMENT, qa(variables.formatted("A", ",\"Value\":\"1\"")));

        assertThrows(AwsException.class, () -> update(custom, qa(variables.formatted("B", ""))));
        provisioner.rollbackUpdate(custom);

        assertEquals(Set.of("A"), environment("qa").variables().keySet());
    }

    @Test
    void customEnvironmentIsUpdatedInPlaceAndDeleted() {
        create(APP, app(PLAIN));
        StackResource resource = create(ENVIRONMENT, qa(",\"Tags\":[{\"Key\":\"a\",\"Value\":\"1\"}]"));
        assertEquals(ARN + "/environment/qa", resource.getPhysicalId());
        assertEquals(Map.of("EnvironmentArn", ARN + "/environment/qa", "Type", "CUSTOM",
                "CreatedAt", dateTime(environment("qa").createdAt())),
                resource.getAttributes());
        assertEquals(Map.of("a", "1"), environment("qa").tags());

        update(resource, qa(",\"Web\":{\"SkewProtectionConfig\":{\"Status\":\"DISABLED\"}}"));
        assertEquals("DISABLED", environment("qa").settings().at("/Web/SkewProtectionConfig/Status").stringValue());
        assertTrue(environment("qa").tags().isEmpty());

        provisioner.delete(resource, REGION);
        provisioner.delete(resource, REGION);
        assertEquals(Set.of("preview", "production"), service.getApp("shop", REGION).environments().keySet());
    }

    @Test
    void appThatFailsAfterItsCreateIsRemoved() {
        doThrow(new AwsException("InternalServerException", "update failed", 500))
                .when(service).updateEnvironment(eq("shop"), anyString(), any(), anyString());

        assertThrows(AwsException.class, () -> create(APP, app(PLAIN)));

        assertTrue(service.listApps(null, null, REGION).items().isEmpty());
    }

    @Test
    void refusalsAreThoseOfAResourceHandler() {
        create(APP, app(PLAIN));

        assertEquals("AlreadyExists", refusal(APP, app(PLAIN)));
        assertEquals("NotFound", refusal(ENVIRONMENT, qa("").replace("shop", "blog")));
        create(ENVIRONMENT, qa(""));
        assertTrue(assertThrows(AwsException.class, () -> create(ENVIRONMENT, qa(""))).getMessage()
                .contains("'shop|qa'"));
        assertEquals("InvalidRequest", refusal(ENVIRONMENT, qa(",\"Type\":\"CUSTOM\"")));
        assertEquals("InvalidRequest", refusal(ENVIRONMENT, qa(",\"Web\":{\"AccessLogConfig\":"
                + "{\"CloudWatchLogsConfig\":{\"Status\":\"ENABLED\",\"LogGroupArn\":\"" + LOGS + "\"}}}")));
    }

    private String refusal(String type, String properties) {
        return assertThrows(AwsException.class, () -> create(type, properties)).getErrorCode();
    }

    private Gen3Environment environment(String name) {
        return service.getEnvironment("shop", name, REGION);
    }

    private static String dateTime(double epochSeconds) {
        return Instant.ofEpochMilli(EpochSeconds.toMillis(epochSeconds)).toString();
    }

    private static String app(String properties) {
        return "{\"AppName\":\"shop\"," + properties + "}";
    }

    private static String qa(String more) {
        return "{\"AppName\":\"shop\",\"EnvironmentName\":\"qa\"," + ROLE + more + "}";
    }

    private StackResource create(String type, String properties) {
        StackResource resource = new StackResource();
        resource.setLogicalId(type.substring(type.lastIndexOf(':') + 1));
        resource.setResourceType(type);
        return provision(resource, properties, null);
    }

    private void update(StackResource resource, String properties) {
        provision(resource, properties, resource.getPhysicalId());
    }

    private StackResource provision(StackResource resource, String properties, String priorPhysicalId) {
        JsonNode props = MAPPER.readTree(properties);
        provisioner.provision(resource, props, new ProvisionContext(engine, REGION, ACCOUNT, STACK, priorPhysicalId,
                event -> { }, applied.get(resource)));
        applied.put(resource, props);
        return resource;
    }
}
