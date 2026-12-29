package io.floci.aws.services.appconfig;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationResponse;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentsResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Whether the function's resource policy lets AppConfig call it, for a validation and for a deployment. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigLambdaPermissionIntegrationTest extends AppConfigLambdaValidatorFixture {
    private static final Outcome REFUSED = new Outcome(400, "BadRequestException");
    private static final Outcome STARTED = new Outcome(201, null);
    private static final Outcome VALID = new Outcome(204, null);

    @Override
    String accessKey() {
        return "test";
    }

    @AfterEach
    void deleteApplicationAndFunction() {
        deleteApplication();
        lambda.deleteFunction(request -> request.functionName(marker));
        iam.deleteRole(request -> request.roleName(marker));
    }

    @ParameterizedTest
    @CsvSource({"missing,false", "account,true", "wrong-account,false", "profile,true",
            "application,false", "subtree,true", "wildcard,true", "removed,false"})
    void resourcePermissionControlsValidateAndStartWithoutChangingRefusedState(String permission, boolean allowed) {
        assertEquals(STARTED, startByName(1));
        configurePermission(permission);
        Map<String, AwsResponse> before = snapshot();
        int priorCalls = invocations.size();
        assertEquals(allowed ? VALID : REFUSED, validateByName(2));
        assertEquals(before, snapshot());
        if (allowed) {
            assertInvokedOnce(priorCalls, 2);
            assertEquals(STARTED, startByName(2));
            assertInvokedOnce(priorCalls + 1, 2);
            assertDeployed(before, 2);
        } else {
            assertEquals(REFUSED, startByName(2));
            assertEquals(priorCalls, invocations.size(), "Permission is evaluated before executor dispatch");
            assertEquals(before, snapshot());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "object", "throw"})
    void deploymentUsesFunctionErrorAndRetainsEveryPreviousRecord(String behavior) {
        assertEquals(STARTED, startByName(1));
        outcome = behavior;
        for (int version = 2; version <= CONTENTS.size(); version++) {
            Map<String, AwsResponse> before = snapshot();
            int priorCalls = invocations.size();
            assertEquals("throw".equals(behavior) ? REFUSED : STARTED, startByName(version));
            assertInvokedOnce(priorCalls, version);
            if ("throw".equals(behavior)) {
                assertEquals(before, snapshot(), "Refusal preserves every deployment and active byte");
            } else {
                assertDeployed(before, version);
            }
        }
    }

    private void configurePermission(String variant) {
        lambda.removePermission(request -> request.functionName(marker).statementId("appconfig-validation"));
        String appConfig = "arn:aws:appconfig:us-east-1:000000000000:";
        String root = appConfig + "application/" + application;
        String sourceArn = switch (variant) {
            case "profile" -> root + "/configurationprofile/" + profile;
            case "application" -> root;
            case "subtree" -> root + "/*";
            case "wildcard" -> appConfig + "*";
            default -> null;
        };
        if (!"missing".equals(variant)) {
            permit(request -> request.sourceArn(sourceArn)
                    .sourceAccount("wrong-account".equals(variant) ? "999999999999" : "000000000000"));
        }
        if ("removed".equals(variant)) {
            assertEquals(VALID, validate("1"));
            lambda.removePermission(request -> request.functionName(marker).statementId("appconfig-validation"));
        }
    }

    private Outcome validateByName(int version) {
        return attempt(() -> client.validateConfiguration(request -> request.applicationId(marker)
                .configurationProfileId(marker + "-primary").configurationVersion(Integer.toString(version))));
    }

    private Outcome startByName(int version) {
        return attempt(() -> client.startDeployment(request -> request.applicationId(marker).environmentId(marker)
                .configurationProfileId(marker + "-primary").configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy)));
    }

    /** That a deployment of {@code version}, numbered as it is, is all that is new since {@code before}. */
    private void assertDeployed(Map<String, AwsResponse> before, int version) {
        Map<String, AwsResponse> after = snapshot();
        GetDeploymentResponse added = (GetDeploymentResponse) after.remove("deployment/" + version);
        assertEquals(Integer.toString(version), added.configurationVersion());
        assertEquals("COMPLETE", added.stateAsString());
        GetConfigurationResponse active = (GetConfigurationResponse) after.put("active", before.get("active"));
        assertEquals(Integer.toString(version), active.configurationVersion());
        assertArrayEquals(CONTENTS.get(version - 1), active.content().asByteArray());
        assertEquals("application/json", active.contentType());
        ListDeploymentsResponse deployments = (ListDeploymentsResponse) after.get("deployments");
        assertEquals(version, deployments.items().size());
        after.put("deployments", deployments.toBuilder().items(deployments.items().stream()
                .filter(deployment -> deployment.deploymentNumber() != version).toList()).build());
        assertEquals(before, after);
    }

    @Override
    Map<String, AwsResponse> snapshot() {
        Map<String, AwsResponse> state = super.snapshot();
        state.put("active", modeled(client.getConfiguration(request -> request.application(application)
                .environment(environment).configuration(profile).clientId(marker))));
        return state;
    }
}
