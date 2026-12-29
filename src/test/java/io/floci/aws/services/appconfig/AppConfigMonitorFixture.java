package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import org.junit.jupiter.api.AfterEach;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationResponse;
import software.amazon.awssdk.services.appconfig.model.Monitor;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Tag;
import software.amazon.awssdk.services.iam.IamClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An application whose environment watches alarms: its first version is deployed, the second one can be. */
abstract class AppConfigMonitorFixture extends AppConfigOwnedApplicationFixture {
    static final String ORIGINAL = "{\"value\":\"original\"}";
    static final String CANDIDATE = "{\"value\":\"candidate\"}";
    static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"appconfig.amazonaws.com"},"Action":"sts:AssumeRole"}}""";
    static final String READ = IamTestPolicies.allow("\"cloudwatch:DescribeAlarms\"", "*");

    final String alarm = marker + "-alarm";
    final String role = marker + "-role";
    final List<Monitor> monitors = new ArrayList<>();
    /** The strategies beside the one the first version is deployed with. */
    final List<String> strategies = new ArrayList<>();
    CloudWatchClient metrics;
    IamClient iam;
    String roleArn;

    @Override
    void openClients(Region region) {
        if (client != null) {
            closeClients();
        }
        super.openClients(region);
        metrics = AwsTestClients.create(CloudWatchClient.builder(), accessKey(), region);
        iam = AwsTestClients.create(IamClient.builder(), accessKey(), region);
    }

    @AfterEach
    @Override
    void closeClients() {
        super.closeClients();
        metrics.close();
        iam.close();
    }

    @Override
    Collection<Monitor> monitors() {
        return monitors;
    }

    void createMonitorRole() {
        roleArn = iam.createRole(request -> request.roleName(role).path("/service-role/")
                .assumeRolePolicyDocument(TRUST)).role().arn();
        rolePolicy(READ);
    }

    void rolePolicy(String policy) {
        iam.putRolePolicy(request -> request.roleName(role).policyName("read").policyDocument(policy));
    }

    void putAlarm(String name, boolean actionsEnabled) {
        metrics.putMetricAlarm(request -> request.alarmName(name).namespace("Floci/MonitorFixture")
                .metricName("Owned").period(60).evaluationPeriods(1).threshold(1.0).statistic("Average")
                .comparisonOperator("GreaterThanThreshold").treatMissingData("ignore").actionsEnabled(actionsEnabled)
                .tags(Tag.builder().key("team").value("platform").build()));
    }

    void setAlarm(String state) {
        setAlarm(alarm, state);
    }

    void setAlarm(String name, String state) {
        metrics.setAlarmState(request -> request.alarmName(name).stateValue(state).stateReason("monitor fixture"));
    }

    /** An alarm in the state OK that the environment watches; returns its ARN. */
    String watch(String name) {
        putAlarm(name, true);
        setAlarm(name, "OK");
        String arn = metrics.describeAlarms(request -> request.alarmNames(name)).metricAlarms().getFirst().alarmArn();
        watchArn(arn);
        return arn;
    }

    void watchArn(String alarmArn) {
        monitors.add(Monitor.builder().alarmArn(alarmArn).alarmRoleArn(roleArn).build());
    }

    void deployOriginal() {
        createApplication(false);
        assertEquals(1, createVersion(profile, null, ORIGINAL.getBytes(StandardCharsets.UTF_8)));
        assertEquals(2, createVersion(profile, null, CANDIDATE.getBytes(StandardCharsets.UTF_8)));
        assertEquals("COMPLETE", start("1").stateAsString());
        assertEquals(ORIGINAL, content());
    }

    String createStrategy(int duration, int bake, String growth, float factor) {
        String id = client.createDeploymentStrategy(request -> request.name(marker + "-" + strategies.size())
                .description(marker)
                .deploymentDurationInMinutes(duration).finalBakeTimeInMinutes(bake)
                .growthType(growth).growthFactor(factor).replicateTo("NONE")).id();
        strategies.add(id);
        return id;
    }

    /** A strategy that deploys to all at once and bakes for five minutes. */
    String createBakingStrategy() {
        return createStrategy(0, 5, "LINEAR", 100f);
    }

    StartDeploymentResponse deployCandidate(AppConfigClient caller, String strategy) {
        return caller.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion("2").deploymentStrategyId(strategy));
    }

    /** GetConfiguration reads active content. It doesn't refresh a deployment or advance its clock. */
    GetConfigurationResponse active() {
        return client.getConfiguration(request -> request.application(application).environment(environment)
                .configuration(profile).clientId(marker));
    }

    String content() {
        return active().content().asUtf8String();
    }

    @Override
    Map<String, AwsResponse> snapshot() {
        Map<String, AwsResponse> state = super.snapshot();
        state.put("active", modeled(active()));
        return state;
    }
}
