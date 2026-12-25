package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.AnomalyDetectorDescription;
import software.amazon.awssdk.services.amp.model.LimitsPerLabelSet;
import software.amazon.awssdk.services.amp.model.QueryLoggingConfigurationMetadata;
import software.amazon.awssdk.services.amp.model.ResourceNotFoundException;
import software.amazon.awssdk.services.amp.model.ScraperDescription;
import software.amazon.awssdk.services.amp.model.WorkspaceConfigurationDescription;
import software.amazon.awssdk.services.amp.model.WorkspaceDescription;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** The {@code AWS::APS} types, with stand-ins for Cortex and the Random Cut Forest container. */
@QuarkusTest
class ApsCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";

    @InjectMock
    CortexSidecarClient cortex;

    @InjectMock
    CortexAdminClient cortexAdmin;

    @InjectMock
    RcfSidecarClient forest;

    @Inject
    ApsService workspaces;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-aps");

    @BeforeEach
    void answerEveryQueryButTheBrokenOne() {
        cortexAdmin = StubbedMocks.install(CortexAdminClient.class, mock -> {
            when(mock.require()).thenReturn(new CortexSidecarManager.Ready("http://cortex.test:9009", 1));
            when(mock.writeRuntimeConfig(anyString())).thenReturn(true);
        });
        cortex = StubbedMocks.install(CortexSidecarClient.class, mock -> {
            when(mock.forward(any(), anyString(), eq("GET"), eq("api/v1/query_range"), any(), any(), any()))
                    .thenAnswer(query -> reply(200, "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\","
                            + "\"result\":[]}}"));
            when(mock.forward(any(), anyString(), eq("GET"), eq("api/v1/query_range"),
                    argThat(query -> String.valueOf(query).contains("broken")), any(), any()))
                    .thenAnswer(query -> reply(422, "{\"status\":\"error\",\"error\":\"no such metric\"}"));
            when(mock.forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(), any()))
                    .thenAnswer(write -> reply(200, ""));
        });
        forest = StubbedMocks.install(RcfSidecarClient.class,
                mock -> when(mock.detect(anyList(), any())).thenReturn(List.of()));
    }

    @Test
    void aWorkspaceAndWhatIsInItChangeWhereTheyAreAndRollBack() {
        Stack created = stack.create(workspace("""
                "Alias": "one", "AlertManagerDefinition": "alertmanager_config: |\\n  route:\\n    receiver: one\\n\
                  receivers:\\n    - name: one\\n",
                "LoggingConfiguration": {"LogGroupArn": {"Fn::GetAtt": ["LogsA", "Arn"]}},
                "WorkspaceConfiguration": {"RetentionPeriodInDays": 30, "LimitsPerLabelSets": [
                  {"Limits": {"MaxSeries": 5}, "LabelSet": [{"Name": "team", "Value": "a"}]}]},
                "Tags": [{"Key": "env", "Value": "one"}]""", "one", "QueryMetrics", ""));
        String id = output(created, "WorkspaceId");
        WorkspaceDescription workspace = describe(id);
        assertEquals(output(created, "Workspace"), workspace.arn());
        assertEquals(output(created, "WorkspaceArn"), workspace.arn());
        assertEquals(output(created, "Endpoint"), workspace.prometheusEndpoint());
        assertEquals(output(created, "Policy"), workspace.arn());
        assertThat(output(created, "Rules"), containsString(":rulegroupsnamespace/" + id + "/rules"));
        assertFirst(id);

        String next = """
                "Alias": "two",
                "QueryLoggingConfiguration": {"Destinations": [{"Filters": {"QspThreshold": 7},
                  "CloudWatchLogs": {"LogGroupArn": {"Fn::GetAtt": ["LogsB", "Arn"]}}}]},
                "WorkspaceConfiguration": {"RetentionPeriodInDays": 60, "LimitsPerLabelSets": []},
                "Tags": [{"Key": "env", "Value": "two"}]""";
        String failing = CfnStackWaits.failingResourceAfter("Policy");
        stack.update(workspace(next, "two", "RemoteWrite", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertFirst(id);

        Stack updated = stack.update(workspace(next, "two", "RemoteWrite", ""), "UPDATE_COMPLETE");
        assertEquals(id, output(updated, "WorkspaceId"));
        assertEquals("two", describe(id).alias());
        assertEquals("two", describe(id).tags().get("env"));
        assertThrows(ResourceNotFoundException.class,
                () -> amp().describeAlertManagerDefinition(request -> request.workspaceId(id)));
        assertThrows(ResourceNotFoundException.class,
                () -> amp().describeLoggingConfiguration(request -> request.workspaceId(id)));
        QueryLoggingConfigurationMetadata queries = amp()
                .describeQueryLoggingConfiguration(request -> request.workspaceId(id)).queryLoggingConfiguration();
        assertEquals(7, queries.destinations().getFirst().filters().qspThreshold());
        assertEquals(60, configuration(id).retentionPeriodInDays());
        assertEquals(List.of(), configuration(id).limitsPerLabelSet());
        assertThat(rules(id), containsString("record: two"));
        assertThat(policy(id), containsString("aps:RemoteWrite"));
    }

    // Catches: a rollback refused, or leaving the update's contents, because what it puts back was stored before AMP's
    // quotas were applied: a rule group evaluated every 15 seconds, a definition of 101 inhibition rules.
    @Test
    void aRollbackPutsBackWhatWasStoredBeforeTheQuotas() {
        String definition = "\"AlertManagerDefinition\": \"alertmanager_config: |\\n  route:\\n    receiver: %s\\n"
                + "  receivers:\\n    - name: %1$s\\n\"";
        String id = output(stack.create(workspace(definition.formatted("one"), "one", "QueryMetrics", "")),
                "WorkspaceId");
        String inhibitions = "alertmanager_config: |\n  route:\n    receiver: old\n  receivers:\n    - name: old\n"
                + "  inhibit_rules:\n" + "    - source_matchers: ['a=\"b\"']\n      target_matchers: ['c=\"d\"']\n"
                .repeat(101);
        workspaces.restoreAlertManagerDefinition(REGION, id, encoded(inhibitions));
        String fast = "groups:\n- name: g\n  interval: 15s\n  rules:\n  - record: old\n    expr: sum(up)\n";
        workspaces.restoreRuleGroupsNamespace(REGION, id, "rules", encoded(fast));

        String failing = CfnStackWaits.failingResourceAfter("Policy");
        stack.update(workspace(definition.formatted("two"), "two", "QueryMetrics", failing),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(inhibitions, definition(id));
        assertEquals(fast, rules(id));

        stack.update(workspace("", "two", "QueryMetrics", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(inhibitions, definition(id));
        assertEquals(fast, rules(id));
    }

    @Test
    void aWorkspaceWhoseLogGroupIsMissingFailsTheStackAndIsRemoved() {
        String name = stack.name();
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), name, """
                {"Resources": {"Workspace": {"Type": "AWS::APS::Workspace", "Properties": {"Alias": "%s",
                  "LoggingConfiguration": {
                    "LogGroupArn": "arn:aws:logs:us-east-1:000000000000:log-group:missing-%1$s:*"}}}}}"""
                .formatted(name), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString("CREATION_FAILED"));
        assertEquals(List.of(), amp().listWorkspaces(request -> request.alias(name)).workspaces());
        CfnStackWaits.deleteStack(name);
    }

    @Test
    void aDetectorIsReadyWhenItsStackIs() {
        Stack created = stack.create(detector("sum(up)", 120, ""));
        String workspace = output(created, "WorkspaceId");
        String arn = output(created, "Detector");
        String id = AwsArnUtils.afterLastSlash(arn);
        assertDetector(workspace, id, "sum(up)", 120);

        stack.update(detector("sum(broken)", 180, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("no such metric"));
        assertDetectorSettings(workspace, id, "sum(up)", 120);

        Stack updated = stack.update(detector("max(up)", 180, ""), "UPDATE_COMPLETE");
        assertEquals(arn, output(updated, "Detector"));
        assertDetector(workspace, id, "max(up)", 180);
    }

    @Test
    void aScraperRunsWhenItsStackDoes() {
        Stack created = stack.create(scraper("one", 30, ""));
        String id = output(created, "ScraperId");
        assertEquals(output(created, "Scraper"), scraper(id).arn());
        assertEquals(output(created, "Role"), scraper(id).roleArn());
        assertScraper(id, "one", 30);
        assertThat(amp().describeScraperLoggingConfiguration(request -> request.scraperId(id)).loggingDestination()
                .cloudWatchLogs().logGroupArn(), containsString("log-group:"));

        String failing = CfnStackWaits.failingResourceAfter("Scraper");
        stack.update(scraper("two", 60, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(scraper(id).alias(), containsString("one"));
        stack.update(scraper("two", 60, ""), "UPDATE_COMPLETE");
        assertScraper(id, "two", 60);

        // An update of the tags alone leaves a setting that was changed outside the stack.
        amp().updateScraper(request -> request.scraperId(id).alias("outside"));
        stack.update(scraper("two", 60, "").replace("\"Alias\"",
                "\"Tags\": [{\"Key\": \"env\", \"Value\": \"b\"}], \"Alias\""), "UPDATE_COMPLETE");
        assertScraper(id, "outside", 60);
        assertEquals("b", scraper(id).tags().get("env"));
    }

    private void assertFirst(String id) {
        assertEquals("one", describe(id).alias());
        assertEquals("one", describe(id).tags().get("env"));
        assertThat(definition(id), containsString("receiver: one"));
        assertEquals("ACTIVE", amp().describeLoggingConfiguration(request -> request.workspaceId(id))
                .loggingConfiguration().status().statusCodeAsString());
        assertThrows(ResourceNotFoundException.class,
                () -> amp().describeQueryLoggingConfiguration(request -> request.workspaceId(id)));
        assertEquals(30, configuration(id).retentionPeriodInDays());
        LimitsPerLabelSet limit = configuration(id).limitsPerLabelSet().getFirst();
        assertEquals(5, limit.limits().maxSeries());
        assertEquals(Map.of("team", "a"), limit.labelSet());
        assertThat(rules(id), containsString("record: one"));
        assertThat(policy(id), containsString("aps:QueryMetrics"));
    }

    private void assertDetector(String workspace, String id, String query, int interval) {
        assertEquals("ACTIVE", detectorOf(workspace, id).status().statusCodeAsString());
        assertDetectorSettings(workspace, id, query, interval);
    }

    private void assertDetectorSettings(String workspace, String id, String query, int interval) {
        AnomalyDetectorDescription detector = detectorOf(workspace, id);
        assertEquals("latency", detector.alias());
        assertEquals(query, detector.configuration().randomCutForest().query());
        assertEquals(0.5, detector.configuration().randomCutForest().ignoreNearExpectedFromAbove().ratio());
        assertEquals(interval, detector.evaluationIntervalInSeconds());
        assertEquals(true, detector.missingDataAction().skip());
        assertEquals(Map.of("team", "a"), detector.labels());
    }

    private void assertScraper(String id, String alias, int interval) {
        ScraperDescription scraper = scraper(id);
        assertEquals("ACTIVE", scraper.status().statusCodeAsString());
        assertEquals(alias, scraper.alias());
        assertThat(scraper.scrapeConfiguration().configurationBlob().asUtf8String(),
                containsString("scrape_interval: " + interval + "s"));
    }

    private AmpClient amp() {
        return stack.client(AmpClient.builder());
    }

    private WorkspaceDescription describe(String id) {
        return amp().describeWorkspace(request -> request.workspaceId(id)).workspace();
    }

    private WorkspaceConfigurationDescription configuration(String id) {
        return amp().describeWorkspaceConfiguration(request -> request.workspaceId(id)).workspaceConfiguration();
    }

    private String definition(String id) {
        return amp().describeAlertManagerDefinition(request -> request.workspaceId(id)).alertManagerDefinition()
                .data().asUtf8String();
    }

    private String rules(String id) {
        return amp().describeRuleGroupsNamespace(request -> request.workspaceId(id).name("rules"))
                .ruleGroupsNamespace().data().asUtf8String();
    }

    private String policy(String id) {
        return amp().describeResourcePolicy(request -> request.workspaceId(id)).policyDocument();
    }

    private AnomalyDetectorDescription detectorOf(String workspace, String id) {
        return amp().describeAnomalyDetector(request -> request.workspaceId(workspace).anomalyDetectorId(id))
                .anomalyDetector();
    }

    private ScraperDescription scraper(String id) {
        return amp().describeScraper(request -> request.scraperId(id)).scraper();
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static CortexSidecarClient.Reply reply(int status, String body) {
        return new CortexSidecarClient.Reply(status, Map.of(),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String workspace(String properties, String record, String action, String more) {
        return """
                {"Resources": {
                  "LogsA": {"Type": "AWS::Logs::LogGroup"}, "LogsB": {"Type": "AWS::Logs::LogGroup"},
                  "Workspace": {"Type": "AWS::APS::Workspace", "Properties": {%s}},
                  "Rules": {"Type": "AWS::APS::RuleGroupsNamespace", "Properties": {"Name": "rules",
                    "Workspace": {"Ref": "Workspace"},
                    "Data": "groups:\\n- name: g\\n  rules:\\n  - record: %s\\n    expr: sum(up)\\n"}},
                  "Policy": {"Type": "AWS::APS::ResourcePolicy", "DependsOn": "Rules", "Properties": {
                    "WorkspaceArn": {"Fn::GetAtt": ["Workspace", "Arn"]},
                    "PolicyDocument": {"Fn::Sub": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Effect\\":\
                \\"Allow\\",\\"Principal\\":{\\"AWS\\":\\"111122223333\\"},\\"Action\\":\\"aps:%s\\",\
                \\"Resource\\":\\"${Workspace}\\"}]}"}}}%s},
                 "Outputs": {
                  "Workspace": {"Value": {"Ref": "Workspace"}},
                  "WorkspaceArn": {"Value": {"Fn::GetAtt": ["Workspace", "Arn"]}},
                  "WorkspaceId": {"Value": {"Fn::GetAtt": ["Workspace", "WorkspaceId"]}},
                  "Endpoint": {"Value": {"Fn::GetAtt": ["Workspace", "PrometheusEndpoint"]}},
                  "Rules": {"Value": {"Ref": "Rules"}}, "Policy": {"Value": {"Ref": "Policy"}}}}"""
                .formatted(properties, record, action, more);
    }

    private static String detector(String query, int interval, String more) {
        return """
                {"Resources": {
                  "Workspace": {"Type": "AWS::APS::Workspace"},
                  "Detector": {"Type": "AWS::APS::AnomalyDetector", "Properties": {"Alias": "latency",
                    "Workspace": {"Ref": "Workspace"}, "EvaluationIntervalInSeconds": %d,
                    "MissingDataAction": {"Skip": true}, "Labels": [{"Key": "team", "Value": "a"}],
                    "Configuration": {"RandomCutForest": {"Query": "%s",
                      "IgnoreNearExpectedFromAbove": {"Ratio": 0.5}}}}}%s},
                 "Outputs": {
                  "WorkspaceId": {"Value": {"Fn::GetAtt": ["Workspace", "WorkspaceId"]}},
                  "Detector": {"Value": {"Ref": "Detector"}}}}""".formatted(interval, query, more);
    }

    private String scraper(String alias, int interval, String more) {
        String configuration = "global:\n  scrape_interval: " + interval + "s\nscrape_configs: []\n";
        return """
                {"Resources": {
                  "Logs": {"Type": "AWS::Logs::LogGroup"},
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.71.1.0/24"}},
                  "Cluster": {"Type": "AWS::EKS::Cluster", "Properties": {"Name": "%s",
                    "RoleArn": "arn:aws:iam::000000000000:role/eks",
                    "ResourcesVpcConfig": {"SubnetIds": [{"Ref": "Subnet"}]}}},
                  "Workspace": {"Type": "AWS::APS::Workspace"},
                  "Scraper": {"Type": "AWS::APS::Scraper", "Properties": {"Alias": "%s",
                    "ScrapeConfiguration": {"ConfigurationBlob": "%s"},
                    "Source": {"EksConfiguration": {"ClusterArn": {"Fn::GetAtt": ["Cluster", "Arn"]},
                      "SubnetIds": [{"Ref": "Subnet"}]}},
                    "Destination": {"AmpConfiguration": {"WorkspaceArn": {"Ref": "Workspace"}}},
                    "ScraperLoggingConfiguration": {"ScraperComponents": [{"Type": "COLLECTOR"}],
                      "LoggingDestination": {"CloudWatchLogs": {
                        "LogGroupArn": {"Fn::GetAtt": ["Logs", "Arn"]}}}}}}%s},
                 "Outputs": {
                  "Scraper": {"Value": {"Ref": "Scraper"}},
                  "ScraperId": {"Value": {"Fn::GetAtt": ["Scraper", "ScraperId"]}},
                  "Role": {"Value": {"Fn::GetAtt": ["Scraper", "RoleArn"]}}}}"""
                .formatted(stack.name(), alias,
                        encoded(configuration), more);
    }
}
