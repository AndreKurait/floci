package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings a global table's template gives the table in the stack's Region, on create, update and rollback. */
@QuarkusTest
class CloudFormationDynamoDbGlobalTableSettingsIntegrationTest {

    private static final String ON_DEMAND = "'BillingMode':'PAY_PER_REQUEST','Replicas':[{'Region':'us-east-1'},"
            + "{'Region':'us-west-2'}],'GlobalSecondaryIndexes':[{%s}]";
    private static final String SETTINGS = "'BillingMode':'PAY_PER_REQUEST',"
            + "'WriteOnDemandThroughputSettings':{'MaxWriteRequestUnits':20},"
            + "'Replicas':[{'Region':'us-east-1','TableClass':'STANDARD_INFREQUENT_ACCESS',"
            + "'DeletionProtectionEnabled':true,'Tags':[{'Key':'team','Value':'blue'}],"
            + "'PointInTimeRecoverySpecification':{'PointInTimeRecoveryEnabled':true},"
            + "'ContributorInsightsSpecification':{'Enabled':true},"
            + "'ReadOnDemandThroughputSettings':{'MaxReadRequestUnits':50},"
            + "'GlobalSecondaryIndexes':[{'IndexName':'byDate','ReadOnDemandThroughputSettings':"
            + "{'MaxReadRequestUnits':7}}]},{'Region':'eu-west-1'}],"
            + "'GlobalSecondaryIndexes':[{%s,'WriteOnDemandThroughputSettings':{'MaxWriteRequestUnits':6}}]";
    private static final String INDEX = "'IndexName':'byDate','KeySchema':[{'AttributeName':'date','KeyType':'HASH'}],"
            + "'Projection':{'ProjectionType':'ALL'}";
    private static final String SCALED = "'WriteProvisionedThroughputSettings':{'WriteCapacityAutoScalingSettings':{"
            + "'MinCapacity':%s,'MaxCapacity':%s,'TargetTrackingScalingPolicyConfiguration':{'TargetValue':70}}},"
            + "'Replicas':[{'Region':'us-east-1','ReadProvisionedThroughputSettings':{'ReadCapacityUnits':%s}}]";
    private static final String FAILURE = """
            ,'Failure':{'Type':'AWS::IAM::Role','DependsOn':'Table','Properties':{'MaxSessionDuration':1,
              'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[]}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-global-settings");

    @Test
    void aFailedUpdatePutsTheReplicasSettingsAndRegionsBack() {
        stack.create(template(ON_DEMAND.formatted(INDEX), ""));
        assertNoSettings();

        stack.update(template(SETTINGS.formatted(INDEX), FAILURE), "UPDATE_ROLLBACK_COMPLETE");

        assertNoSettings();
    }

    @Test
    void theReplicaInTheStacksRegionTakesItsSettingsAndDropsThem() {
        stack.create(template(SETTINGS.formatted(INDEX), ""));

        TableDescription table = table();
        assertEquals("STANDARD_INFREQUENT_ACCESS", table.tableClassSummary().tableClassAsString());
        assertTrue(table.deletionProtectionEnabled());
        assertEquals(50, table.onDemandThroughput().maxReadRequestUnits());
        assertEquals(20, table.onDemandThroughput().maxWriteRequestUnits());
        assertEquals(7, table.globalSecondaryIndexes().getFirst().onDemandThroughput().maxReadRequestUnits());
        assertEquals(6, table.globalSecondaryIndexes().getFirst().onDemandThroughput().maxWriteRequestUnits());
        assertEquals(List.of("eu-west-1", "us-east-1"), replicas(table));
        assertEquals(Map.of("team", "blue"), tags(table));
        assertEquals("ENABLED", recovery());
        assertEquals("ENABLED", insights());

        stack.update(template(ON_DEMAND.formatted(INDEX), ""), "UPDATE_COMPLETE");

        assertFalse(table().deletionProtectionEnabled());
        assertEquals("STANDARD", table().tableClassSummary().tableClassAsString());
        assertNull(table().onDemandThroughput());
        assertEquals("DISABLED", recovery());
        assertEquals("DISABLED", insights());
        assertEquals(Map.of(), tags(table()));
    }

    /** The settings of the replica are compared one by one, by value: a parameter changes under its name. */
    @Test
    void theReplicaKeepsWhatWasSetOutsideTheStackUntilTheTemplateChangesIt() {
        String protectedBy = "{'Parameters':{'Protect':{'Type':'String','Default':'%s'}},'Resources'";
        String template = template(SETTINGS.formatted(INDEX), "").replace("\"DeletionProtectionEnabled\":true",
                "\"DeletionProtectionEnabled\":{\"Ref\":\"Protect\"}");
        String on = template.replace("{\"Resources\"", protectedBy.formatted("true").replace('\'', '"'));
        stack.create(on);
        dynamoDb().updateTable(request -> request.tableName(stack.name()).deletionProtectionEnabled(false));
        dynamoDb().updateContinuousBackups(request -> request.tableName(stack.name())
                .pointInTimeRecoverySpecification(recovery -> recovery.pointInTimeRecoveryEnabled(false)));

        stack.update(on.replace("STANDARD_INFREQUENT_ACCESS", "STANDARD"), "UPDATE_COMPLETE");

        assertEquals("STANDARD", table().tableClassSummary().tableClassAsString());
        assertFalse(table().deletionProtectionEnabled());
        assertEquals("DISABLED", recovery());

        dynamoDb().updateTable(request -> request.tableName(stack.name()).deletionProtectionEnabled(true));
        stack.update(template.replace("STANDARD_INFREQUENT_ACCESS", "STANDARD")
                .replace("{\"Resources\"", protectedBy.formatted("false").replace('\'', '"')), "UPDATE_COMPLETE");

        assertFalse(table().deletionProtectionEnabled());
        assertEquals("DISABLED", recovery());
    }

    /** A parameter that changes says nothing of the settings that read another one. */
    @Test
    void aSettingThatReadsAParameterStaysWhereAnotherParameterChanges() {
        String parameters = "{'Parameters':{'Expires':{'Type':'String','Default':'ttl'},'Recover':{'Type':'String',"
                + "'Default':'true'},'Protect':{'Type':'String','Default':'%s'}},'Resources'";
        String template = template(SETTINGS.formatted(INDEX)
                + ",'TimeToLiveSpecification':{'AttributeName':{'Ref':'Expires'},'Enabled':true}", "")
                .replace("\"DeletionProtectionEnabled\":true", "\"DeletionProtectionEnabled\":{\"Ref\":\"Protect\"}")
                .replace("\"PointInTimeRecoveryEnabled\":true", "\"PointInTimeRecoveryEnabled\":{\"Ref\":\"Recover\"}");
        stack.create(template.replace("{\"Resources\"", parameters.formatted("true").replace('\'', '"')));
        assertEquals("ENABLED", recovery());
        assertEquals("ENABLED", timeToLive());
        dynamoDb().updateTimeToLive(request -> request.tableName(stack.name())
                .timeToLiveSpecification(ttl -> ttl.attributeName("ttl").enabled(false)));
        dynamoDb().updateContinuousBackups(request -> request.tableName(stack.name())
                .pointInTimeRecoverySpecification(recovery -> recovery.pointInTimeRecoveryEnabled(false)));

        stack.update(template.replace("{\"Resources\"", parameters.formatted("false").replace('\'', '"')),
                "UPDATE_COMPLETE");

        assertFalse(table().deletionProtectionEnabled());
        assertEquals("DISABLED", timeToLive());
        assertEquals("DISABLED", recovery());
    }

    @Test
    void aProvisionedTableGetsTheReadCapacityAndAWriteCapacityWithinItsLimits() {
        stack.create(template(SCALED.formatted(2, 10, 7), ""));
        assertCapacity(7, 2);

        stack.update(template(SCALED.formatted(1, 10, 8), ""), "UPDATE_COMPLETE");
        assertCapacity(8, 2);

        stack.update(template(SCALED.formatted(4, 10, 8), FAILURE), "UPDATE_ROLLBACK_COMPLETE");
        assertCapacity(8, 2);
    }

    @Test
    void aCapacityThatScalesHasATargetAndAPolicyUntilTheTemplateDropsIt() {
        stack.create(template(SCALED.formatted(2, 10, 7), ""));
        String write = "dynamodb:table:WriteCapacityUnits 2-10 at 70.0";
        assertEquals(List.of(write), scaling());

        stack.update(template(SCALED.formatted(4, 12, 7), FAILURE), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(write), scaling());

        stack.update(template(ON_DEMAND.formatted(INDEX), FAILURE), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(write), scaling());

        String index = ",'GlobalSecondaryIndexes':[{" + INDEX + ",'WriteProvisionedThroughputSettings':{"
                + "'WriteCapacityAutoScalingSettings':{'MinCapacity':3,'MaxCapacity':9,"
                + "'TargetTrackingScalingPolicyConfiguration':{'TargetValue':50,'ScaleInCooldown':60}}}}]";
        stack.update(template(SCALED.formatted(4, 12, 7) + index, ""), "UPDATE_COMPLETE");
        assertEquals(List.of("dynamodb:table:WriteCapacityUnits 4-12 at 70.0",
                "dynamodb:index:WriteCapacityUnits 3-9 at 50.0"), scaling());

        stack.update(template(ON_DEMAND.formatted(INDEX), ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), scaling());
    }

    /** The table is protected last, so one whose scaling is refused goes with its stack. */
    @Test
    void aProtectedTableWhoseScalingIsRefusedDoesNotStay() {
        String settings = SCALED.formatted(10, 2, 7)
                .replace("'us-east-1'", "'us-east-1','DeletionProtectionEnabled':true");

        stack.create(template(settings, ""), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("MinCapacity <= MaxCapacity"));
        assertEquals(List.of(), tables());
        assertEquals(List.of(), scaling());
    }

    /** Another table starts with the capacity of the template. The former and its items go once the update is done. */
    @Test
    void anotherNameReplacesTheTableWithItsScalingAndAFailedUpdateKeepsIt() {
        String write = "dynamodb:table:WriteCapacityUnits 2-10 at 70.0";
        String other = stack.name() + "-2";
        String settings = SCALED.formatted(2, 10, 7);
        stack.create(template(settings, ""));
        dynamoDb().updateTable(request -> request.tableName(stack.name())
                .provisionedThroughput(units -> units.readCapacityUnits(7L).writeCapacityUnits(9L)));

        stack.update(named(other, template(settings, FAILURE)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(stack.name()), tables());
        assertCapacity(7, 9);
        assertEquals(List.of(write), scaling());
        assertEquals(List.of(), scaling(other));

        stack.update(named(other, template(settings, "")), "UPDATE_COMPLETE");
        assertEquals(List.of(other), tables());
        assertEquals(2, table(other).provisionedThroughput().writeCapacityUnits());
        assertEquals(List.of(), scaling());
        assertEquals(List.of(write), scaling(other));
    }

    @Test
    void changedKeysReplaceATableWithoutANameAndFailForANamedOne() {
        String template = template(ON_DEMAND.formatted(INDEX), "");
        String unnamed = template.replace("\"TableName\":\"" + stack.name() + "\",", "");
        stack.create(unnamed);
        String former = tables().getFirst();

        stack.update(unnamed.replace("\"id\"", "\"key\""), "UPDATE_COMPLETE");
        assertEquals(1, tables().size(), tables().toString());
        TableDescription changed = table(tables().getFirst());
        assertNotEquals(former, changed.tableName());
        assertEquals("key", changed.keySchema().getFirst().attributeName());
        assertEquals(List.of("us-east-1", "us-west-2"), replicas(changed));

        stack.update(template, "UPDATE_COMPLETE");
        assertEquals(List.of(stack.name()), tables());
        stack.update(template.replace("\"id\"", "\"key\""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("id", table().keySchema().getFirst().attributeName());
        assertEquals(List.of(stack.name()), tables());
    }

    /** AWS lists no replacement for the type alone, so the table and its items stay. */
    @Test
    void theTypeOfAnAttributeAloneDoesNotReplaceTheTable() {
        String template = template(ON_DEMAND.formatted(INDEX), "")
                .replace("\"TableName\":\"" + stack.name() + "\",", "");
        stack.create(template);
        List<String> before = tables();

        stack.update(template.replace("\"id\",\"AttributeType\":\"S\"", "\"id\",\"AttributeType\":\"N\""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, tables());
    }

    /** {@code template} with another name for its table. */
    private String named(String name, String template) {
        return template.replace("\"TableName\":\"" + stack.name() + "\"", "\"TableName\":\"" + name + "\"");
    }

    /** The names of the stack's tables. */
    private List<String> tables() {
        return dynamoDb().listTablesPaginator().tableNames().stream()
                .filter(name -> name.startsWith(stack.name())).toList();
    }

    private List<String> scaling() {
        return scaling(stack.name());
    }

    /** Each scalable target of the table and its index, with its limits and the target value of its policy. */
    private List<String> scaling(String tableName) {
        ApplicationAutoScalingClient scaling = stack.client(ApplicationAutoScalingClient.builder());
        String table = "table/" + tableName;
        return scaling.describeScalableTargets(request -> request.serviceNamespace("dynamodb")
                        .resourceIds(table, table + "/index/byDate")).scalableTargets().stream()
                .map(target -> target.scalableDimensionAsString() + " " + target.minCapacity() + "-"
                        + target.maxCapacity() + " at " + scaling.describeScalingPolicies(request -> request
                                .serviceNamespace("dynamodb").resourceId(target.resourceId())
                                .scalableDimension(target.scalableDimension())).scalingPolicies().getFirst()
                        .targetTrackingScalingPolicyConfiguration().targetValue())
                .toList();
    }

    private void assertNoSettings() {
        TableDescription table = table();
        assertFalse(table.deletionProtectionEnabled());
        assertEquals(List.of("us-east-1", "us-west-2"), replicas(table));
        assertEquals("DISABLED", recovery());
        assertEquals("DISABLED", insights());
        assertEquals(Map.of(), tags(table));
        assertTrue(table.tableClassSummary() == null
                || "STANDARD".equals(table.tableClassSummary().tableClassAsString()));
        assertNull(table.onDemandThroughput());
    }

    private void assertCapacity(long read, long write) {
        assertEquals(read, table().provisionedThroughput().readCapacityUnits());
        assertEquals(write, table().provisionedThroughput().writeCapacityUnits());
    }

    private static List<String> replicas(TableDescription table) {
        return table.replicas().stream().map(ReplicaDescription::regionName).sorted().toList();
    }

    private Map<String, String> tags(TableDescription table) {
        return dynamoDb().listTagsOfResource(request -> request.resourceArn(table.tableArn())).tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private String timeToLive() {
        return dynamoDb().describeTimeToLive(request -> request.tableName(stack.name())).timeToLiveDescription()
                .timeToLiveStatusAsString();
    }

    private String recovery() {
        return dynamoDb().describeContinuousBackups(request -> request.tableName(stack.name()))
                .continuousBackupsDescription().pointInTimeRecoveryDescription().pointInTimeRecoveryStatusAsString();
    }

    private String insights() {
        return dynamoDb().describeContributorInsights(request -> request.tableName(stack.name()))
                .contributorInsightsStatusAsString();
    }

    private TableDescription table() {
        return table(stack.name());
    }

    private TableDescription table(String name) {
        return dynamoDb().describeTable(request -> request.tableName(name)).table();
    }

    private DynamoDbClient dynamoDb() {
        return stack.client(DynamoDbClient.builder());
    }

    private String template(String properties, String more) {
        String attributes = "{'AttributeName':'id','AttributeType':'S'}"
                + (properties.contains("byDate") ? ",{'AttributeName':'date','AttributeType':'S'}" : "");
        return """
                {'Resources':{'Table':{'Type':'AWS::DynamoDB::GlobalTable','Properties':{'TableName':'%s',
                  'AttributeDefinitions':[%s],'KeySchema':[{'AttributeName':'id','KeyType':'HASH'}],%s}}%s}}
                """.formatted(stack.name(), attributes, properties, more).replace('\'', '"');
    }
}
