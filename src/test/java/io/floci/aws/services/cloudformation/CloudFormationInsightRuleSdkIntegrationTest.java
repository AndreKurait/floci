package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.GetInsightRuleReportResponse;
import software.amazon.awssdk.services.cloudwatch.model.InsightRule;
import software.amazon.awssdk.services.cloudwatch.model.InsightRuleContributor;
import software.amazon.awssdk.services.cloudwatch.model.Tag;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.PutLogEventsResponse;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code AWS::CloudWatch::InsightRule} as a stack makes, updates, replaces, retains and rolls it back, beside rules
 * no stack made, and what the rule has counted across those operations.
 */
@QuarkusTest
class CloudFormationInsightRuleSdkIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String GROUP = "/example/cfn";
    private static final String STACK = "insight-rule";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final CloudWatchClient cloudWatch = account.client(CloudWatchClient.builder());
    private final CloudWatchLogsClient logs = account.client(CloudWatchLogsClient.builder());
    private final CloudFormationClient cloudFormation = account.client(CloudFormationClient.builder());
    private final Instant base = Instant.ofEpochMilli(System.currentTimeMillis() / 60000 * 60000 - 120000);

    @Test
    void createAndRepeatedInPlaceUpdatesExposeArnRefAndBothGetAttValues() {
        create(template("current", "5", Map.of("team", "first", "drop", "old"), false, false), "CREATE_COMPLETE");
        assertOutputs("current");
        assertEquals(definition("5"), rules().get("current").definition());
        tagOutsideTheStack("current");
        update(template("current", "4", Map.of("team", "second"), false, false), "UPDATE_COMPLETE");
        assertOutputs("current");
        assertEquals(definition("4"), rules().get("current").definition());
        assertEquals(Map.of("team", "second", "external", "keep"), tags("current"));
        update(template("current", "5", Map.of(), false, false), "UPDATE_COMPLETE");
        assertOutputs("current");
        assertEquals(Map.of("external", "keep"), tags("current"));
        deleteStack();
        assertEquals(Map.of(), rules());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementDeletesOrRetainsTheOldRuleAndAlwaysDeletesTheCurrentRule(boolean retain) {
        create(template("first", "5", Map.of(), false, retain), "CREATE_COMPLETE");
        update(template("next", "4", Map.of(), false, retain), "UPDATE_COMPLETE");
        assertOutputs("next");
        assertEquals(definition("4"), rules().get("next").definition());
        assertEquals(retain ? Set.of("first", "next") : Set.of("next"), rules().keySet());
        deleteStack();
        assertEquals(retain ? Set.of("first") : Set.of(), rules().keySet());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedUpdateRestoresExactDefinitionTagsAndIdentity(boolean rename) {
        create(template("first", "5", Map.of("team", "before", "removed", "restore"), false, false), "CREATE_COMPLETE");
        tagOutsideTheStack("first");
        Map<String, InsightRule> before = rules();
        Map<String, String> beforeTags = tags("first");
        update(template(rename ? "next" : "first", "4", Map.of("team", "after", "added", "remove"), true, false),
                "UPDATE_ROLLBACK_COMPLETE");
        assertOutputs("first");
        assertEquals(before, rules());
        assertEquals(beforeTags, tags("first"));
        deleteStack();
        assertEquals(Map.of(), rules());
    }

    @Test
    void stackCreationCannotAdoptOrDeleteAnExistingNativeRule() {
        putNativeRule("existing");
        Map<String, InsightRule> before = rules();
        create(template("existing", "4", Map.of(), false, false), "ROLLBACK_COMPLETE");
        assertNativeRulesUnchanged(before);
        deleteStack();
        assertNativeRulesUnchanged(before);
    }

    // Catches: a rename onto the name of a native rule overwriting it, so the rollback or a delete removes it
    @Test
    void aRenameOntoANativeRuleThatExistsIsRefusedAndLeavesBothRules() {
        putNativeRule("existing");
        Map<String, InsightRule> nativeRules = rules();
        create(template("first", "5", Map.of(), false, false), "CREATE_COMPLETE");
        Map<String, InsightRule> before = rules();
        update(template("existing", "4", Map.of(), false, false), "UPDATE_ROLLBACK_COMPLETE");
        assertNativeRulesUnchanged(before);
        assertOutputs("first");
        deleteStack();
        assertNativeRulesUnchanged(nativeRules);
    }

    @Test
    void enabledStackCountsSdkLogsAcrossStateDefinitionAndRollbackUpdates() {
        create(countingTemplate("current", "5", "ENABLED", false, false), "CREATE_COMPLETE");
        assertOutputs("current");
        assertEquals("ENABLED", rules().get("current").state());
        assertEquals("first", logs.listTagsLogGroup(request -> request.logGroupName(GROUP)).tags().get("team"));
        assertEquals(List.of("events"), logs.describeLogStreams(request -> request.logGroupName(GROUP))
                .logStreams().stream().map(stream -> stream.logStreamName()).toList());
        put(1000, "before", "500");
        assertCounted("current", 1);
        update(countingTemplate("current", "4", "ENABLED", false, false), "UPDATE_COMPLETE");
        assertOutputs("current");
        assertEquals(definition("4"), rules().get("current").definition());
        assertCounted("current", 1);
        put(2000, "after", "400");
        put(3000, "old-filter", "500");
        assertCounted("current", 2);
        update(countingTemplate("current", "4", "DISABLED", false, false), "UPDATE_COMPLETE");
        assertEquals("DISABLED", rules().get("current").state());
        put(4000, "disabled", "400");
        assertCounted("current", 2);
        update(countingTemplate("current", "4", "ENABLED", false, false), "UPDATE_COMPLETE");
        put(5000, "reenabled", "400");
        assertCounted("current", 3);
        List<InsightRuleContributor> before = report("current").contributors();
        update(countingTemplate("current", "5", "ENABLED", true, false), "UPDATE_ROLLBACK_COMPLETE");
        assertOutputs("current");
        assertEquals(definition("4"), rules().get("current").definition());
        assertEquals("ENABLED", rules().get("current").state());
        assertEquals(before, report("current").contributors());
        put(6000, "after-rollback", "400");
        assertEquals(Set.of(List.of("before"), List.of("after"), List.of("reenabled"), List.of("after-rollback")),
                report("current").contributors().stream().map(InsightRuleContributor::keys)
                        .collect(Collectors.toSet()));
        assertEquals(List.of(4.0), cloudWatch.getMetricData(request -> request.startTime(base)
                .endTime(base.plusSeconds(60)).metricDataQueries(query -> query.id("clients").period(60)
                        .expression("INSIGHT_RULE_METRIC(\"current\", \"UniqueContributors\")")))
                .metricDataResults().getFirst().values());
        deleteStack();
        assertEquals(Map.of(), rules());
        assertEquals(List.of(), logs.describeLogGroups().logGroups());
        assertNoReport("current");
    }

    @Test
    void retainedReplacementKeepsOldCountsAndStartsNewIdentityWithEmptyHistory() {
        create(countingTemplate("first", "5", "ENABLED", false, true), "CREATE_COMPLETE");
        put(1000, "first-history", "500");
        assertCounted("first", 1);
        update(countingTemplate("next", "4", "ENABLED", false, true), "UPDATE_COMPLETE");
        assertOutputs("next");
        assertCounted("first", 1);
        assertCounted("next", 0);
        assertEquals(Map.of("team", "first"), tags("first"));
        put(2000, "new-history", "400");
        put(3000, "retained-still-enabled", "500");
        assertCounted("next", 1);
        assertCounted("first", 2);
        deleteStack();
        assertEquals(Set.of("first"), rules().keySet());
        assertEquals(List.of(), logs.describeLogGroups().logGroups());
        assertNoReport("next");
        assertCounted("first", 2);
        assertEquals("ENABLED", rules().get("first").state());
    }

    private void put(long offset, String key, String status) {
        PutLogEventsResponse response = logs.putLogEvents(request -> request.logGroupName(GROUP)
                .logStreamName("events").logEvents(InputLogEvent.builder().timestamp(base.toEpochMilli() + offset)
                        .message("{\"client\":\"" + key + "\",\"status\":\"" + status + "\"}").build()));
        assertNull(response.rejectedLogEventsInfo());
        assertNull(response.rejectedEntityInfo());
    }

    private GetInsightRuleReportResponse report(String rule) {
        return cloudWatch.getInsightRuleReport(request -> request.ruleName(rule).startTime(base)
                .endTime(base.plusSeconds(180)).period(60).maxContributorCount(100).orderBy("Sum")
                .metrics("SampleCount", "Sum", "UniqueContributors"));
    }

    private void assertCounted(String rule, double events) {
        assertEquals(events, report(rule).aggregateValue());
    }

    private void assertNoReport(String rule) {
        CloudWatchException absent = assertThrows(CloudWatchException.class, () -> report(rule));
        assertEquals(400, absent.statusCode());
        assertEquals("InvalidParameterValue", absent.awsErrorDetails().errorCode());
        assertEquals("RULE_NAME: " + rule, absent.awsErrorDetails().errorMessage());
    }

    private void create(String template, String expected) {
        CfnStackWaits.createStack(cloudFormation, STACK, template, expected);
    }

    private void update(String template, String expected) {
        CfnStackWaits.updateStack(cloudFormation, STACK, template, expected);
    }

    private void deleteStack() {
        CfnStackWaits.deleteStack(cloudFormation, STACK);
    }

    private void assertOutputs(String rule) {
        assertEquals(Map.of("RefValue", arn(rule), "ArnValue", arn(rule), "NameValue", rule),
                cloudFormation.describeStacks(request -> request.stackName(STACK)).stacks().getFirst().outputs()
                        .stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue)));
        assertNotNull(rules().get(rule));
    }

    private Map<String, InsightRule> rules() {
        return cloudWatch.describeInsightRules(request -> request.maxResults(500)).insightRules().stream()
                .collect(Collectors.toMap(InsightRule::name, Function.identity()));
    }

    private Map<String, String> tags(String rule) {
        return cloudWatch.listTagsForResource(request -> request.resourceARN(arn(rule))).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private void tagOutsideTheStack(String rule) {
        cloudWatch.tagResource(request -> request.resourceARN(arn(rule))
                .tags(Tag.builder().key("external").value("keep").build()));
    }

    private void putNativeRule(String rule) {
        cloudWatch.putInsightRule(request -> request.ruleName(rule).ruleState("DISABLED")
                .ruleDefinition(definition("7")).tags(Tag.builder().key("native").value("preserve").build()));
    }

    private void assertNativeRulesUnchanged(Map<String, InsightRule> before) {
        assertEquals(before, rules());
        assertEquals(definition("7"), rules().get("existing").definition());
        assertEquals(Map.of("native", "preserve"), tags("existing"));
    }

    /** A disabled rule alone; {@code fail} puts a resource behind it that can't be made. */
    private static String template(String rule, String prefix, Map<String, String> tags, boolean fail, boolean retain) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("Rule", Map.of("Type", "AWS::CloudWatch::InsightRule",
                "UpdateReplacePolicy", retain ? "Retain" : "Delete",
                "Properties", ruleProperties(rule, prefix, "DISABLED", tags)));
        return stackOf(resources, fail);
    }

    /** The rule behind the log group and the stream it counts. */
    private static String countingTemplate(String rule, String prefix, String state, boolean fail, boolean retain) {
        Map<String, String> tags = Map.of("team", "first");
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("Group", Map.of("Type", "AWS::Logs::LogGroup",
                "Properties", Map.of("LogGroupName", GROUP, "Tags", tagList(tags))));
        resources.put("Stream", Map.of("Type", "AWS::Logs::LogStream",
                "Properties", Map.of("LogGroupName", Map.of("Ref", "Group"), "LogStreamName", "events")));
        resources.put("Rule", Map.of("Type", "AWS::CloudWatch::InsightRule", "DependsOn", "Stream",
                "UpdateReplacePolicy", retain ? "Retain" : "Delete",
                "Properties", ruleProperties(rule, prefix, state, tags)));
        return stackOf(resources, fail);
    }

    private static Map<String, Object> ruleProperties(String rule, String prefix, String state,
                                                      Map<String, String> tags) {
        return Map.of("RuleName", rule, "RuleState", state, "RuleBody", definition(prefix), "Tags", tagList(tags));
    }

    private static List<Map<String, String>> tagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Map.of("Key", tag.getKey(), "Value", tag.getValue())).toList();
    }

    private static String stackOf(Map<String, Object> resources, boolean fail) {
        if (fail) {
            resources.put("Failure", Map.of("Type", "AWS::SecretsManager::Secret", "DependsOn", "Rule",
                    "Properties", Map.of("SecretString", "explicit",
                            "GenerateSecretString", Map.of("PasswordLength", 32))));
        }
        return MAPPER.writeValueAsString(Map.of("Resources", resources, "Outputs", Map.of(
                "RefValue", Map.of("Value", Map.of("Ref", "Rule")),
                "ArnValue", Map.of("Value", Map.of("Fn::GetAtt", List.of("Rule", "Arn"))),
                "NameValue", Map.of("Value", Map.of("Fn::GetAtt", List.of("Rule", "RuleName"))))));
    }

    private static String definition(String prefix) {
        return "{\"Schema\":{\"Name\":\"CloudWatchLogRule\",\"Version\":1},"
                + "\"LogGroupNames\":[\"" + GROUP + "\"],\"LogFormat\":\"JSON\","
                + "\"Contribution\":{\"Keys\":[\"$.client\"],\"Filters\":[{\"Match\":\"$.status\","
                + "\"StartsWith\":[\"" + prefix + "\"]}]},\"AggregateOn\":\"Count\"}";
    }

    private String arn(String rule) {
        return "arn:aws:cloudwatch:us-east-1:" + account.id() + ":insight-rule/" + rule;
    }
}
