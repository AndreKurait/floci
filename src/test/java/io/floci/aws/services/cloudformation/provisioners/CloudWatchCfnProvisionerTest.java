package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmActionConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.CompositeAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::CloudWatch::Alarm}. */
class CloudWatchCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:cpu";

    private CloudWatchMetricsService metrics;
    private CloudWatchCfnProvisioner provisioner;
    private ProvisionContext ctx;

    @BeforeEach
    void setUp() {
        metrics = mock(CloudWatchMetricsService.class);
        provisioner = new CloudWatchCfnProvisioner(metrics);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private MetricAlarm provisionAndCapture(String json) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props(json), ctx);
        ArgumentCaptor<MetricAlarm> alarm = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        return alarm.getValue();
    }

    @Test
    void refIsTheAlarmNameAndTheAlarmReachesTheService() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("""
                {"AlarmName": "cpu-high", "MetricName": "CPUUtilization", "Namespace": "AWS/EC2",
                 "ComparisonOperator": "GreaterThanThreshold", "Threshold": "80.5"}
                """), ctx);

        assertEquals("cpu-high", r.getPhysicalId(), "Ref is the alarm name");
        assertTrue(r.getAttributes().containsKey("Arn"), "aws-cloudwatch-alarm.json declares Arn read-only");

        ArgumentCaptor<MetricAlarm> alarm = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metrics).putMetricAlarm(alarm.capture(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertEquals("CPUUtilization", alarm.getValue().getMetricName());
        assertEquals("AWS/EC2", alarm.getValue().getNamespace());
        assertEquals(80.5, alarm.getValue().getThreshold());
    }

    @Test
    void aPercentileAlarmKeepsItsExtendedStatisticAndLowSampleRule() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "latency-p99", "MetricName": "Latency", "Namespace": "App",
                 "ExtendedStatistic": "p99", "EvaluateLowSampleCountPercentile": "ignore"}
                """);

        assertEquals("p99", alarm.getExtendedStatistic());
        assertNull(alarm.getStatistic());
        assertEquals("ignore", alarm.getEvaluateLowSampleCountPercentile());
    }

    @Test
    void anUnnamedAlarmGetsAGeneratedStackScopedName() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("{}"), ctx);

        assertTrue(r.getPhysicalId().startsWith("my-stack-Alarm-"), r.getPhysicalId());
    }

    @Test
    void periodAndEvaluationPeriodsFallBackToTheAwsDefaults() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a"}
                """);

        assertEquals(60, alarm.getPeriod());
        assertEquals(1, alarm.getEvaluationPeriods());
        // A template that names no M leaves the alarm without one, so DescribeAlarms omits the
        // member the way AWS does. AlarmEvaluator still evaluates M out of N off EvaluationPeriods.
        assertNull(alarm.getDatapointsToAlarm());
    }

    @Test
    void datapointsToAlarmIsAbsentUntilTheTemplateNamesOne() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "EvaluationPeriods": "5"}
                """);

        assertEquals(5, alarm.getEvaluationPeriods());
        assertNull(alarm.getDatapointsToAlarm());
    }

    @Test
    void datapointsToAlarmIsKeptWhenTheTemplateNamesOne() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "EvaluationPeriods": "5", "DatapointsToAlarm": "2"}
                """);

        assertEquals(5, alarm.getEvaluationPeriods());
        assertEquals(2, alarm.getDatapointsToAlarm());
    }

    @Test
    void metricQueriesRetainTheirPercentilesAndExpressionsWithoutASingleMetricPeriod() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "latency", "Metrics": [
                  {"Id": "sample", "ReturnData": false, "MetricStat": {
                    "Metric": {"Namespace": "Example", "MetricName": "Latency"},
                    "Period": 60, "Stat": "p90"}},
                  {"Id": "scaled", "Expression": "sample * 2", "ReturnData": true}
                ]}
                """);
        assertNull(alarm.getPeriod());
        assertEquals(2, alarm.getMetrics().size());
        assertEquals("p90", alarm.getMetrics().getFirst().metricStat().stat());
        assertEquals("Example", alarm.getMetrics().getFirst().metricStat().metric().namespace());
        assertEquals("sample * 2", alarm.getMetrics().getLast().expression());
        assertTrue(alarm.getMetrics().getLast().returnData());
    }

    @Test
    void metricsMustBeAnArrayBeforeCallingTheService() {
        for (String metricsJson : List.of("{}", "1", "\"invalid\"")) {
            AwsException refused = assertThrows(AwsException.class, () -> provisionAndCapture(
                    "{\"AlarmName\": \"latency\", \"Metrics\": " + metricsJson + "}"));
            assertEquals("ValidationError", refused.getErrorCode());
            assertTrue(refused.getMessage().startsWith("Property [Metrics] expected type: JSONArray, found: "),
                    refused.getMessage());
        }
        verifyNoInteractions(metrics);
    }

    /** The service refuses a single-metric member beside Metrics, so the alarm hands it both as set. */
    @Test
    void extendedStatisticAndMetricQueriesReachTheServiceAsMembers() {
        provisionAndCapture("""
                {"AlarmName": "latency", "ExtendedStatistic": "p90",
                 "Metrics": [{"Id": "sample", "Expression": "1"}]}
                """);
        assertTrue(evaluation().members().containsAll(Set.of("ExtendedStatistic", "Metrics")));
    }

    /** ActionsEnabled is true on AWS unless explicitly disabled, so an absent property means true. */
    @Test
    void actionsAreEnabledUnlessExplicitlyDisabled() {
        assertTrue(provisionAndCapture("""
                {"AlarmName": "a"}
                """).isActionsEnabled());

        setUp();
        assertFalse(provisionAndCapture("""
                {"AlarmName": "a", "ActionsEnabled": "false"}
                """).isActionsEnabled());
    }

    @Test
    void dimensionsAndAllThreeActionListsAreCarried() {
        MetricAlarm alarm = provisionAndCapture("""
                {
                  "AlarmName": "a",
                  "Dimensions": [{"Name": "InstanceId", "Value": "i-123"}],
                  "AlarmActions": ["arn:alarm"],
                  "OKActions": ["arn:ok"],
                  "InsufficientDataActions": ["arn:insufficient"]
                }
                """);

        assertEquals(1, alarm.getDimensions().size());
        assertEquals("InstanceId", alarm.getDimensions().get(0).name());
        assertEquals("i-123", alarm.getDimensions().get(0).value());
        assertEquals(List.of("arn:alarm"), alarm.getAlarmActions());
        assertEquals(List.of("arn:ok"), alarm.getOkActions());
        assertEquals(List.of("arn:insufficient"), alarm.getInsufficientDataActions());
    }

    @Test
    void anUnparseableThresholdIsIgnoredRatherThanFailingTheResource() {
        MetricAlarm alarm = provisionAndCapture("""
                {"AlarmName": "a", "Threshold": "high"}
                """);

        assertEquals(0.0, alarm.getThreshold());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "60|60", "\"60\"|60", "\" 60 \"|60", "99999999999|99999999999",
            "\"99999999999999999999\"|99999999999999999999",
            "{\"Fn::If\": [\"C\", 60, {\"Ref\": \"AWS::NoValue\"}]}|NONE", "\"abc\"|FAIL", "60.0|FAIL", "\"\"|FAIL"})
    void evaluationIntervalIsReadAsAnIntegerOfAnySize(String literal, String expected) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        JsonNode props = props("""
                {"AlarmName": "a", "MetricName": "Errors", "Namespace": "MyApp", "EvaluationInterval": %s}
                """.formatted(literal));

        if ("FAIL".equals(expected)) {
            AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));
            assertEquals("Value of property EvaluationInterval must be an integer.", refused.getMessage());
            verify(metrics, never()).putMetricAlarm(any(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
            return;
        }
        provisioner.provision(r, props, ctx);

        assertEquals("NONE".equals(expected) ? null : new BigInteger(expected), evaluation().interval());
    }

    private CloudWatchMetricsService.AlarmEvaluation evaluation() {
        ArgumentCaptor<CloudWatchMetricsService.AlarmEvaluation> evaluation =
                ArgumentCaptor.forClass(CloudWatchMetricsService.AlarmEvaluation.class);
        verify(metrics).putMetricAlarm(any(MetricAlarm.class), eq(REGION), evaluation.capture());
        return evaluation.getValue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|60|[Metrics]",
            "[{\"Id\": \"m1\", \"Expression\": \"1 + 1\"}]|NONE|[Metrics]",
            "[]|60|[Metrics]"})
    void theTemplatesMembersAndIntervalReachTheServiceAsSet(String metricsJson, String interval, String members) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        JsonNode props = props("""
                {"AlarmName": "a", "Metrics": %s%s}
                """.formatted(metricsJson, "NONE".equals(interval) ? "" : ", \"EvaluationInterval\": " + interval));

        provisioner.provision(r, props, ctx);

        CloudWatchMetricsService.AlarmEvaluation evaluation = evaluation();
        assertEquals("NONE".equals(interval) ? null : new BigInteger(interval), evaluation.interval());
        assertEquals(members, evaluation.members().toString());
        assertNull(evaluation.promQl());
    }

    @Test
    void promQlCriteriaReachTheServiceWithOnlyTheMembersTheTemplateSets() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props("""
                {"AlarmName": "a", "EvaluationInterval": 60, "EvaluationCriteria": {"PromQLCriteria":
                  {"Query": "up > 1", "PendingPeriod": 120, "RecoveryPeriod": "300"}}}
                """), ctx);

        CloudWatchMetricsService.AlarmEvaluation evaluation = evaluation();
        assertEquals(new CloudWatchMetricsService.PromQlCriteria("up > 1", BigInteger.valueOf(120),
                BigInteger.valueOf(300)), evaluation.promQl());
        assertEquals(BigInteger.valueOf(60), evaluation.interval());
        assertTrue(evaluation.members().isEmpty(), "the provisioner's own defaults are not the template's members");
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::CloudWatch::Alarm", "cpu-high", REGION);
        verify(metrics).deleteAlarms(List.of("cpu-high"), REGION);
    }

    // --- Tags, ThresholdMetricId, EvaluationWindow, WarmUpConfiguration and ActionConfiguration ---

    private static final String BASE = """
            {"AlarmName":"tagged","MetricName":"m","Namespace":"n","ComparisonOperator":"GreaterThanThreshold",
             "EvaluationPeriods":1,"Threshold":1,"Statistic":"Sum","Period":60}
            """;
    private static final String WITH_SETTINGS = """
            {"AlarmName":"tagged","MetricName":"m","Namespace":"n","ComparisonOperator":"GreaterThanThreshold",
             "EvaluationPeriods":1,"Threshold":1,"Statistic":"Sum","Period":60,
             "WarmUpConfiguration":{"WarmUpPeriodDurationInMinutes":30,"OnlyStartEvaluatingAfterWarmUpPeriodEnds":true},
             "ActionConfiguration":{"AlarmTagsPropagation":{"Enabled":true,"IncludedTagKeys":["team"]}},
             "EvaluationWindow":{"WallClockWindow":{"Timezone":"UTC"}},
             "Tags":[{"Key":"team","Value":"a"},{"Key":"env","Value":"dev"}]}
            """;
    private static final String WITH_BAND = """
            {"AlarmName":"band","ComparisonOperator":"GreaterThanUpperThreshold",
             "EvaluationPeriods":1,"ThresholdMetricId":"band",
             "Metrics":[{"Id":"band","Expression":"ANOMALY_DETECTION_BAND(m1, 2)","ReturnData":true},
               {"Id":"m1","ReturnData":true,"MetricStat":{"Stat":"Sum","Period":60,
                 "Metric":{"MetricName":"m","Namespace":"n"}}}]}
            """;
    private static final String WITHOUT_BAND = """
            {"AlarmName":"band","ComparisonOperator":"GreaterThanThreshold","EvaluationPeriods":1,"Threshold":1,
             "Metrics":[{"Id":"m1","ReturnData":true,"MetricStat":{"Stat":"Sum","Period":60,
                 "Metric":{"MetricName":"m","Namespace":"n"}}}]}
            """;

    private CloudWatchMetricsService realMetrics() {
        return new CloudWatchMetricsService(new InMemoryStorageFactory("000000000000"),
                new RegionResolver(REGION, "000000000000"));
    }

    private StackResource deploy(CloudWatchMetricsService real, String json) {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());
        new CloudWatchCfnProvisioner(real).provision(r, props(json),
                new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "my-stack"));
        return r;
    }

    private void update(CloudWatchMetricsService real, StackResource r, String previous, String current)
            throws Exception {
        new CloudWatchCfnProvisioner(real).provision(r, props(current),
                ProvisionContexts.update(REGION, "000000000000", "my-stack", r.getPhysicalId(), previous));
    }

    private MetricAlarm stored(CloudWatchMetricsService real, String name) {
        return real.describeAlarms(List.of(name), null, REGION).getFirst();
    }

    @Test
    void createPassesTheEvaluationSettingsToTheService() {
        MetricAlarm alarm = provisionAndCapture(WITH_SETTINGS);

        assertEquals(30, alarm.getWarmUpConfiguration().warmUpPeriodDurationInMinutes());
        assertTrue(alarm.getWarmUpConfiguration().onlyStartEvaluatingAfterWarmUpPeriodEnds());
        assertEquals(new AlarmActionConfiguration.AlarmTagsPropagation(true, null, List.of("team")),
                alarm.getActionConfiguration().alarmTagsPropagation());
        assertEquals("UTC", alarm.getEvaluationWindow().wallClockWindow().timezone());
        assertNull(alarm.getEvaluationWindow().slidingWindow());
    }

    @Test
    void createStoresTheTagsAndTheSettings() {
        CloudWatchMetricsService real = realMetrics();

        StackResource r = deploy(real, WITH_SETTINGS);

        MetricAlarm alarm = stored(real, "tagged");
        assertEquals(30, alarm.getWarmUpConfiguration().warmUpPeriodDurationInMinutes());
        assertEquals("UTC", alarm.getEvaluationWindow().wallClockWindow().timezone());
        assertEquals(List.of("team"), alarm.getActionConfiguration().alarmTagsPropagation().includedTagKeys());
        assertEquals(Map.of("team", "a", "env", "dev"),
                real.listTagsForResource(r.getAttributes().get("Arn"), REGION));
    }

    @Test
    void thresholdMetricIdIsStoredWithTheMetrics() {
        CloudWatchMetricsService real = realMetrics();

        deploy(real, WITH_BAND);

        assertEquals("band", stored(real, "band").getThresholdMetricId());
    }

    @Test
    void changedSettingsAndTagsApplyOnUpdate() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, WITH_SETTINGS);
        String changed = WITH_SETTINGS.replace("\"WarmUpPeriodDurationInMinutes\":30",
                        "\"WarmUpPeriodDurationInMinutes\":45")
                .replace("\"Timezone\":\"UTC\"", "\"Timezone\":\"Europe/Paris\"")
                .replace("{\"Key\":\"env\",\"Value\":\"dev\"}", "{\"Key\":\"env\",\"Value\":\"prod\"}");

        update(real, r, WITH_SETTINGS, changed);

        MetricAlarm alarm = stored(real, "tagged");
        assertEquals(45, alarm.getWarmUpConfiguration().warmUpPeriodDurationInMinutes());
        assertEquals("Europe/Paris", alarm.getEvaluationWindow().wallClockWindow().timezone());
        assertEquals(Map.of("team", "a", "env", "prod"),
                real.listTagsForResource(alarm.getAlarmArn(), REGION));
    }

    @Test
    void settingsAndTagsDroppedFromTheTemplateAreClearedOnUpdate() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, WITH_SETTINGS);

        update(real, r, WITH_SETTINGS, BASE);

        MetricAlarm alarm = stored(real, "tagged");
        assertNull(alarm.getWarmUpConfiguration());
        assertNull(alarm.getActionConfiguration());
        assertNull(alarm.getEvaluationWindow());
        assertTrue(real.listTagsForResource(alarm.getAlarmArn(), REGION).isEmpty());
    }

    @Test
    void aDroppedThresholdMetricIdIsClearedOnUpdate() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, WITH_BAND);

        update(real, r, WITH_BAND, WITHOUT_BAND);

        assertNull(stored(real, "band").getThresholdMetricId());
    }

    @Test
    void aTagTheTemplateDropsIsRemovedAndTheOthersStay() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, WITH_SETTINGS);
        String fewer = WITH_SETTINGS.replace(",{\"Key\":\"env\",\"Value\":\"dev\"}", "");

        update(real, r, WITH_SETTINGS, fewer);

        assertEquals(Map.of("team", "a"), real.listTagsForResource(r.getAttributes().get("Arn"), REGION));
    }

    @Test
    void tagsAddedOutsideTheStackSurviveAnUpdateThatNeverDeclaredThem() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, BASE);
        real.tagResource(r.getAttributes().get("Arn"), Map.of("outside", "yes"), REGION);

        update(real, r, BASE, BASE.replace("\"Threshold\":1", "\"Threshold\":2"));

        assertEquals(Map.of("outside", "yes"), real.listTagsForResource(r.getAttributes().get("Arn"), REGION));
    }

    @Test
    void anEvaluationWindowThatIsNotAnObjectIsRefusedBeforeTheService() {
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setAttributes(new HashMap<>());

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"AlarmName": "a", "EvaluationWindow": 30}
                """), ctx));

        verifyNoInteractions(metrics);
    }

    @Test
    void aCreateNamingAnAlarmThatExistsIsRefusedAndLeavesItAlone() {
        CloudWatchMetricsService real = realMetrics();
        deploy(real, BASE);

        // Catches: a create that overwrites an alarm somebody else made, which the stack then deletes as its own.
        AwsException refused = assertThrows(AwsException.class,
                () -> deploy(real, BASE.replace("\"Threshold\":1", "\"Threshold\":9")));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::CloudWatch::Alarm' with identifier 'tagged' already exists.",
                refused.getMessage());
        assertEquals(1.0, stored(real, "tagged").getThreshold());
    }

    @Test
    void aMoveOntoAnAlarmThatExistsIsRefusedAndLeavesBothAlarms() {
        CloudWatchMetricsService real = realMetrics();
        StackResource moving = deploy(real, BASE.replace("tagged", "first"));
        deploy(real, BASE.replace("tagged", "taken"));

        // Catches: a rename that overwrites the alarm already holding the new name, which the rollback of the
        // stack's update would then delete although the stack never created it.
        AwsException refused = assertThrows(AwsException.class, () -> update(real, moving,
                BASE.replace("tagged", "first"),
                BASE.replace("tagged", "taken").replace("\"Threshold\":1", "\"Threshold\":9")));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(1.0, stored(real, "taken").getThreshold());
        assertEquals(1, real.describeAlarms(List.of("first"), null, REGION).size());
    }

    @Test
    void aCreateNamingACompositeAlarmThatExistsIsRefusedAndLeavesItAlone() {
        CloudWatchMetricsService real = realMetrics();
        putComposite(real, "tagged");

        // Catches: a create onto a composite alarm's name answered differently from one onto a metric alarm's name
        // (the store's ValidationError), or written to before the refusal.
        AwsException refused = assertThrows(AwsException.class, () -> deploy(real, BASE));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(1, real.describeCompositeAlarms(List.of("tagged"), null, REGION).size());
        assertTrue(real.describeAlarms(List.of("tagged"), null, REGION).isEmpty());
    }

    @Test
    void aMoveOntoACompositeAlarmThatExistsIsRefusedAndLeavesBothAlarms() {
        CloudWatchMetricsService real = realMetrics();
        StackResource moving = deploy(real, BASE.replace("tagged", "first"));
        putComposite(real, "taken");

        // Catches: a rename onto a composite alarm's name answered differently from one onto a metric alarm's name
        // (the store's ValidationError), or written to before the refusal.
        AwsException refused = assertThrows(AwsException.class, () -> update(real, moving,
                BASE.replace("tagged", "first"), BASE.replace("tagged", "taken")));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(1, real.describeCompositeAlarms(List.of("taken"), null, REGION).size());
        assertTrue(real.describeAlarms(List.of("taken"), null, REGION).isEmpty());
        assertEquals(1, real.describeAlarms(List.of("first"), null, REGION).size());
    }

    private void putComposite(CloudWatchMetricsService real, String name) {
        CompositeAlarm composite = new CompositeAlarm();
        composite.setAlarmName(name);
        composite.setActionsEnabled(true);
        composite.setAlarmRule("TRUE");
        real.putCompositeAlarm(composite, REGION);
    }

    @Test
    void anUpdateKeepingItsOwnAlarmNameStillRewritesThatAlarm() throws Exception {
        CloudWatchMetricsService real = realMetrics();
        StackResource r = deploy(real, BASE);

        update(real, r, BASE, BASE.replace("\"Threshold\":1", "\"Threshold\":2"));

        assertEquals(2.0, stored(real, "tagged").getThreshold());
    }

    @Test
    void anUpdateRemovesOnlyTheTagKeysTheStackOwns() {
        StackResource r = alarm(Map.of(CloudWatchCfnProvisioner.TAG_KEYS_ATTR, "[\"team\",\"stage\"]"));

        provisioner.provision(r,
                props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}]}"),
                updating(null));

        verify(metrics).untagResource(ARN, List.of("stage"), REGION);
        verify(metrics).tagResource(ARN, Map.of("team", "data"), REGION);
        assertEquals("[\"team\"]", r.getAttributes().get(CloudWatchCfnProvisioner.TAG_KEYS_ATTR));
    }

    /** A rollback starts from the attributes of before the update, whose record lacks the keys that update added. */
    @Test
    void aRollbackRemovesTheTagsTheFailedUpdateAdded() {
        StackResource r = alarm(Map.of(CloudWatchCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]"));

        provisioner.provision(r,
                props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"core\"}]}"),
                updating("{\"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}, "
                        + "{\"Key\": \"added\", \"Value\": \"yes\"}]}"));

        verify(metrics).untagResource(ARN, List.of("added"), REGION);
        verify(metrics).tagResource(ARN, Map.of("team", "core"), REGION);
    }

    @Test
    void tagsThatDoNotResolveLeaveTheAlarmUntouched() {
        JsonNode props = props("{\"AlarmName\": \"cpu\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}]}");
        when(ctx.engine().resolveNode(props.get("Tags")))
                .thenThrow(new AwsException("ValidationError", "refused", 400));

        assertThrows(AwsException.class, () -> provisioner.provision(alarm(Map.of()), props, updating(null)));

        verify(metrics, never())
                .putMetricAlarm(any(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
    }

    private StackResource alarm(Map<String, String> attributes) {
        doAnswer(i -> {
            i.getArgument(0, MetricAlarm.class).setAlarmArn(ARN);
            return null;
        }).when(metrics).putMetricAlarm(any(), eq(REGION), any(CloudWatchMetricsService.AlarmEvaluation.class));
        StackResource r = new StackResource();
        r.setLogicalId("Alarm");
        r.setResourceType("AWS::CloudWatch::Alarm");
        r.setPhysicalId("cpu");
        r.setAttributes(new HashMap<>(attributes));
        return r;
    }

    private ProvisionContext updating(String priorProperties) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "cpu", event -> {},
                priorProperties == null ? null : props(priorProperties));
    }
}
