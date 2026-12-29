package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetEnvironmentResponse;
import software.amazon.awssdk.services.appconfig.model.Monitor;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppConfigNativeUpdateIamIntegrationTest extends AppConfigNativeUpdateFixture {
    private static final String UPDATE_ENVIRONMENT = "appconfig:UpdateEnvironment";
    private static final String UPDATE_STRATEGY = "appconfig:UpdateDeploymentStrategy";

    private String applicationArn;
    private String environmentArn;
    private String gradualArn;

    @BeforeEach
    void createResources() {
        createPairs();
        applicationArn = "arn:aws:appconfig:us-east-1:" + account.id() + ":application/" + application;
        environmentArn = applicationArn + "/environment/" + environment;
        gradualArn = "arn:aws:appconfig:us-east-1:" + account.id() + ":deploymentstrategy/" + gradual;
    }

    @Test
    void environmentPatchNeedsItsActionAndBothConcreteParentAndChildResources() {
        as("", caller -> {
            assertEnvironmentDenied(caller, environment);
            assertStrategyDenied(caller, gradual);
        });
        for (String resource : List.of(applicationArn, environmentArn)) {
            as(statement("Allow", UPDATE_ENVIRONMENT, resource), caller -> assertEnvironmentDenied(caller, environment));
        }
        as("{\"Effect\":\"Allow\",\"Action\":\"appconfig:UpdateEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/Owner\":\"team\"}}}",
                caller -> assertEnvironmentDenied(caller, environment));
        as(updateThisEnvironment(), caller -> {
            describe(caller, environment, "allowed");
            assertEnvironmentDenied(caller, sibling);
            assertStrategyDenied(caller, gradual);
        });
        as(statement("Allow", "appconfig:*", "*") + "," + statement("Deny", UPDATE_ENVIRONMENT, environmentArn), caller -> {
            assertEnvironmentDenied(caller, environment);
            describe(caller, sibling, "other");
        });
        assertEquals("allowed", stored().description());
    }

    @Test
    void strategyPatchHonorsActionResourceAndExplicitDenial() {
        as(statement("Allow", UPDATE_STRATEGY, gradualArn), caller -> {
            assertEquals(40f, grow(caller, gradual, 40f));
            assertStrategyDenied(caller, otherGradual);
            assertEnvironmentDenied(caller, environment);
        });
        as(statement("Allow", "appconfig:*", "*") + "," + statement("Deny", UPDATE_STRATEGY, gradualArn), caller -> {
            assertStrategyDenied(caller, gradual);
            grow(caller, otherGradual, 50f);
        });
        assertEquals(40f, client.getDeploymentStrategy(request -> request.deploymentStrategyId(gradual)).growthFactor());
        assertEquals(50f, client.getDeploymentStrategy(request -> request.deploymentStrategyId(otherGradual)).growthFactor());
    }

    @Test
    void readPermissionsCannotAuthorizePatchThroughAConflictingTargetHeader() {
        String strategyBefore = client.getDeploymentStrategy(request -> request.deploymentStrategyId(gradual)).description();
        String environmentBefore = stored().description();
        as(statement("Allow", "appconfig:GetEnvironment", "*") + ","
                + statement("Allow", "appconfig:GetDeploymentStrategy", "*"), caller -> {
            assertDenied(() -> caller.updateEnvironment(request -> request.applicationId(application)
                    .environmentId(environment).description("denied").overrideConfiguration(target("GetEnvironment"))));
            assertDenied(() -> caller.updateDeploymentStrategy(request -> request.deploymentStrategyId(gradual)
                    .description("denied").overrideConfiguration(target("GetDeploymentStrategy"))));
        });
        assertEquals(environmentBefore, stored().description());
        assertEquals(strategyBefore,
                client.getDeploymentStrategy(request -> request.deploymentStrategyId(gradual)).description());
    }

    @Test
    void suppliedMonitorRolesNeedPassRoleButOmittedAndEmptyMonitorsDoNot() {
        String otherRole = iam.createRole(request -> request.roleName(role + "-other")
                .assumeRolePolicyDocument(TRUST)).role().arn();
        Monitor watched = monitors.getFirst();
        Monitor other = watched.toBuilder().alarmRoleArn(otherRole).build();
        as(updateThisEnvironment(), caller -> {
            describe(caller, environment, "omitted");
            assertDenied(() -> caller.updateEnvironment(request -> request.applicationId(application)
                    .environmentId(environment).description("must-not-store").monitors(other)));
            assertEquals("omitted", stored().description());
            assertEquals(List.of(watched), stored().monitors());
            caller.updateEnvironment(request -> request.applicationId(application).environmentId(environment)
                    .monitors(List.of()));
        });
        as(updateThisEnvironment() + ",{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"" + roleArn
                + "\",\"Condition\":{\"StringEquals\":{\"iam:PassedToService\":\"appconfig.amazonaws.com\"}}}", caller -> {
            caller.updateEnvironment(request -> request.applicationId(application).environmentId(environment)
                    .monitors(watched));
            assertDenied(() -> caller.updateEnvironment(request -> request.applicationId(application)
                    .environmentId(environment).monitors(watched, other)));
            assertEquals(List.of(watched), stored().monitors());
        });
    }

    /** Runs {@code calls} as a new user whose policy has {@code statements}. */
    private void as(String statements, Consumer<AppConfigClient> calls) {
        String user = "patch-user-" + UUID.randomUUID();
        iam.createUser(request -> request.userName(user));
        iam.putUserPolicy(request -> request.userName(user).policyName("patch").policyDocument(policyOf(statements)));
        AccessKey key = iam.createAccessKey(request -> request.userName(user)).accessKey();
        try (AppConfigClient caller = AwsTestClients.create(AppConfigClient.builder(), key.accessKeyId(),
                key.secretAccessKey(), Region.US_EAST_1, ApacheHttpClient.builder())) {
            calls.accept(caller);
        }
    }

    private String updateThisEnvironment() {
        return statement("Allow", UPDATE_ENVIRONMENT, applicationArn) + ","
                + statement("Allow", UPDATE_ENVIRONMENT, environmentArn);
    }

    private GetEnvironmentResponse stored() {
        return client.getEnvironment(request -> request.applicationId(application).environmentId(environment));
    }

    private void describe(AppConfigClient caller, String id, String description) {
        caller.updateEnvironment(request -> request.applicationId(application).environmentId(id)
                .description(description));
    }

    private static float grow(AppConfigClient caller, String id, float factor) {
        return caller.updateDeploymentStrategy(request -> request.deploymentStrategyId(id).growthFactor(factor))
                .growthFactor();
    }

    private void assertEnvironmentDenied(AppConfigClient caller, String id) {
        assertDenied(() -> describe(caller, id, "denied"));
    }

    private static void assertStrategyDenied(AppConfigClient caller, String id) {
        assertDenied(() -> grow(caller, id, 30f));
    }

    private static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 403, call);
    }

    private static Consumer<AwsRequestOverrideConfiguration.Builder> target(String operation) {
        return configuration -> configuration.putHeader("X-Amz-Target", "AppConfig." + operation);
    }
}
