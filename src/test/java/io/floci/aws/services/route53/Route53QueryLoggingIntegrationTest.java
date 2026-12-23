package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.CreateQueryLoggingConfigResponse;
import software.amazon.awssdk.services.route53.model.ListQueryLoggingConfigsResponse;
import software.amazon.awssdk.services.route53.model.NoSuchCloudWatchLogsLogGroupException;
import software.amazon.awssdk.services.route53.model.NoSuchHostedZoneException;
import software.amazon.awssdk.services.route53.model.NoSuchQueryLoggingConfigException;
import software.amazon.awssdk.services.route53.model.QueryLoggingConfig;
import software.amazon.awssdk.services.route53.model.QueryLoggingConfigAlreadyExistsException;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Route 53 query logging configurations through the SDK, and through a stack whose {@code AWS::Route53::HostedZone}
 * names the log group in {@code QueryLoggingConfig}.
 */
@QuarkusTest
class Route53QueryLoggingIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    private String logGroupArn(CloudWatchLogsClient logs, String name) {
        logs.createLogGroup(request -> request.logGroupName(name));
        return "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + name;
    }

    @Test
    void aConfigurationIsCreatedReadListedAndDeleted() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT, Region.US_EAST_1,
                     endpoint)) {
            String zone = route53.createHostedZone(request -> request.name("ql-" + suffix + ".example.com")
                    .callerReference(suffix)).hostedZone().id().replace("/hostedzone/", "");
            String group = logGroupArn(logs, "/aws/route53/ql-" + suffix);

            CreateQueryLoggingConfigResponse created = route53.createQueryLoggingConfig(request -> request
                    .hostedZoneId(zone).cloudWatchLogsLogGroupArn(group));
            QueryLoggingConfig config = created.queryLoggingConfig();

            assertEquals(zone, config.hostedZoneId());
            assertEquals(group, config.cloudWatchLogsLogGroupArn());
            assertTrue(created.location().endsWith("/queryloggingconfig/" + config.id()), created.location());
            assertEquals(config, route53.getQueryLoggingConfig(request -> request.id(config.id())).queryLoggingConfig());
            ListQueryLoggingConfigsResponse listed = route53.listQueryLoggingConfigs(request -> request
                    .hostedZoneId(zone));
            assertEquals(List.of(config), listed.queryLoggingConfigs());
            assertThrows(QueryLoggingConfigAlreadyExistsException.class, () -> route53.createQueryLoggingConfig(request ->
                    request.hostedZoneId(zone).cloudWatchLogsLogGroupArn(group)));

            route53.deleteQueryLoggingConfig(request -> request.id(config.id()));

            assertThrows(NoSuchQueryLoggingConfigException.class,
                    () -> route53.getQueryLoggingConfig(request -> request.id(config.id())));
            assertEquals(List.of(), route53.listQueryLoggingConfigs(request -> request.hostedZoneId(zone))
                    .queryLoggingConfigs());
        }
    }

    @Test
    void aConfigurationNeedsItsZoneAndItsLogGroup() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            String zone = route53.createHostedZone(request -> request.name("qm-" + suffix + ".example.com")
                    .callerReference(suffix)).hostedZone().id().replace("/hostedzone/", "");

            assertThrows(NoSuchHostedZoneException.class, () -> route53.createQueryLoggingConfig(request -> request
                    .hostedZoneId("ZNOSUCHZONE00").cloudWatchLogsLogGroupArn(
                            "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:/aws/route53/none")));
            assertThrows(NoSuchCloudWatchLogsLogGroupException.class, () -> route53.createQueryLoggingConfig(request ->
                    request.hostedZoneId(zone).cloudWatchLogsLogGroupArn(
                            "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:/aws/route53/none-" + suffix)));
            assertEquals(List.of(), route53.listQueryLoggingConfigs(request -> request.hostedZoneId(zone))
                    .queryLoggingConfigs());
        }
    }

    @Test
    void aStackStartsChangesAndEndsTheQueryLogging() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String stackName = "query-logging-" + suffix;
        try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                     Region.US_EAST_1, endpoint)) {
            Stack created = CfnStackWaits.createStack(cloudFormation, stackName, template(suffix, "First"),
                    "CREATE_COMPLETE");
            String zone = CfnStackWaits.output(created, "ZoneId");
            String first = CfnStackWaits.output(created, "FirstArn");
            String second = CfnStackWaits.output(created, "SecondArn");

            List<QueryLoggingConfig> started = route53.listQueryLoggingConfigs(request -> request.hostedZoneId(zone))
                    .queryLoggingConfigs();
            assertEquals(1, started.size());
            assertEquals(first, started.getFirst().cloudWatchLogsLogGroupArn());
            assertEquals(zone, started.getFirst().hostedZoneId());

            CfnStackWaits.updateStack(cloudFormation, stackName, template(suffix, "Second"), "UPDATE_COMPLETE");

            List<QueryLoggingConfig> changed = route53.listQueryLoggingConfigs(request -> request.hostedZoneId(zone))
                    .queryLoggingConfigs();
            assertEquals(1, changed.size());
            assertEquals(second, changed.getFirst().cloudWatchLogsLogGroupArn());

            CfnStackWaits.deleteStack(cloudFormation, stackName);

            assertThrows(NoSuchHostedZoneException.class,
                    () -> route53.listQueryLoggingConfigs(request -> request.hostedZoneId(zone)));
            assertThrows(NoSuchQueryLoggingConfigException.class,
                    () -> route53.getQueryLoggingConfig(request -> request.id(changed.getFirst().id())));
        }
    }

    /** Two log groups and a zone that logs to the one named {@code group}. */
    private static String template(String suffix, String group) {
        return """
                {"Resources": {
                  "First": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "/aws/route53/qf-%1$s"}},
                  "Second": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "/aws/route53/qs-%1$s"}},
                  "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {
                    "Name": "qs-%1$s.example.com",
                    "QueryLoggingConfig": {"CloudWatchLogsLogGroupArn": {"Fn::GetAtt": ["%2$s", "Arn"]}}}}},
                 "Outputs": {
                  "ZoneId": {"Value": {"Ref": "Zone"}},
                  "FirstArn": {"Value": {"Fn::GetAtt": ["First", "Arn"]}},
                  "SecondArn": {"Value": {"Fn::GetAtt": ["Second", "Arn"]}}}}
                """.formatted(suffix, group);
    }
}
