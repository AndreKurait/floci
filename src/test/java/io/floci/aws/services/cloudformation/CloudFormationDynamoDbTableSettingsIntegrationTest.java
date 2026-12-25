package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsAction;
import software.amazon.awssdk.services.dynamodb.model.DescribeContributorInsightsResponse;
import software.amazon.awssdk.services.dynamodb.model.OnDemandThroughput;
import software.amazon.awssdk.services.dynamodb.model.TableClass;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.Tag;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A table's class, on-demand maximums and Contributor Insights come from the template, on its indexes too. */
@QuarkusTest
class CloudFormationDynamoDbTableSettingsIntegrationTest {

    private static final String ALL = "'TableClass':'STANDARD_INFREQUENT_ACCESS',"
            + "'OnDemandThroughput':{'MaxReadRequestUnits':50,'MaxWriteRequestUnits':20},"
            + "'ContributorInsightsSpecification':{'Enabled':true,'Mode':'THROTTLED_KEYS'},";
    private static final String INDEX = ",'OnDemandThroughput':{'MaxReadRequestUnits':7},"
            + "'ContributorInsightsSpecification':{'Enabled':true}";
    private static final String FAILURE = """
            ,'Failure':{'Type':'AWS::IAM::Role','DependsOn':'Table','Properties':{'MaxSessionDuration':1,
              'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[]}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-table-settings");

    @Test
    void aNewTableHasTheSettingsTheTemplateDeclares() {
        stack.create(template(ALL, INDEX, ""));

        assertEverySettingApplied();
    }

    @Test
    void anUpdateAppliesTheSettingsAndDroppingThemPutsTheDefaultsBack() {
        stack.create(template("", "", ""));
        assertDefaults(null);

        stack.update(template(ALL, INDEX, ""), "UPDATE_COMPLETE");
        assertEverySettingApplied();

        stack.update(template("", "", ""), "UPDATE_COMPLETE");
        assertDefaults(-1L);
    }

    @Test
    void aFailedUpdatePutsTheEarlierSettingsBack() {
        stack.create(template(ALL, INDEX, ""));

        stack.update(template("'OnDemandThroughput':{'MaxReadRequestUnits':9},", "", FAILURE),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEverySettingApplied();
    }

    @Test
    void aSettingTheStackNeverDeclaredSurvivesAnUpdate() {
        stack.create(template("", "", ""));
        dynamoDb().updateTable(request -> request.tableName(name())
                .onDemandThroughput(OnDemandThroughput.builder().maxReadRequestUnits(12L).build()));
        dynamoDb().updateContributorInsights(request -> request.tableName(name())
                .contributorInsightsAction(ContributorInsightsAction.ENABLE));

        stack.update(template("'DeletionProtectionEnabled':false,", "", ""), "UPDATE_COMPLETE");

        assertEquals(12, table().onDemandThroughput().maxReadRequestUnits());
        assertEquals("ENABLED", insights(null).contributorInsightsStatusAsString());
    }

    /** CloudFormation changes what the template changed, so an update of the tags is none of the settings. */
    @Test
    void whatAnUpdateDoesNotChangeStaysAsItWasSetOutsideTheStack() {
        String settings = ALL + "'DeletionProtectionEnabled':true,'StreamSpecification':{'StreamViewType':'KEYS_ONLY'},"
                + "'TimeToLiveSpecification':{'AttributeName':'ttl','Enabled':true},"
                + "'PointInTimeRecoverySpecification':{'PointInTimeRecoveryEnabled':true},'Tags':[{'Key':'team',"
                + "'Value':'%s'}],";
        stack.create(template(settings.formatted("red"), INDEX, ""));
        String table = name();
        dynamoDb().updateTable(request -> request.tableName(table).deletionProtectionEnabled(false));
        dynamoDb().updateTable(request -> request.tableName(table).tableClass(TableClass.STANDARD));
        dynamoDb().updateTable(request -> request.tableName(table)
                .onDemandThroughput(OnDemandThroughput.builder().maxReadRequestUnits(12L).build()));
        dynamoDb().updateTable(request -> request.tableName(table)
                .streamSpecification(stream -> stream.streamEnabled(false)));
        dynamoDb().updateTimeToLive(request -> request.tableName(table)
                .timeToLiveSpecification(ttl -> ttl.attributeName("ttl").enabled(false)));
        dynamoDb().updateContinuousBackups(request -> request.tableName(table)
                .pointInTimeRecoverySpecification(recovery -> recovery.pointInTimeRecoveryEnabled(false)));
        for (String index : Arrays.asList(null, "by-other")) {
            dynamoDb().updateContributorInsights(request -> request.tableName(table).indexName(index)
                    .contributorInsightsAction(ContributorInsightsAction.DISABLE));
        }

        stack.update(template(settings.formatted("blue"), INDEX, ""), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "blue"), tags());
        assertFalse(table().deletionProtectionEnabled());
        assertEquals("STANDARD", table().tableClassSummary().tableClassAsString());
        assertEquals(12, table().onDemandThroughput().maxReadRequestUnits());
        assertNull(table().streamSpecification());
        assertEquals("DISABLED", dynamoDb().describeTimeToLive(request -> request.tableName(table))
                .timeToLiveDescription().timeToLiveStatusAsString());
        assertEquals("DISABLED", dynamoDb().describeContinuousBackups(request -> request.tableName(table))
                .continuousBackupsDescription().pointInTimeRecoveryDescription().pointInTimeRecoveryStatusAsString());
        assertEquals("DISABLED", insights(null).contributorInsightsStatusAsString());
        assertEquals("DISABLED", insights("by-other").contributorInsightsStatusAsString());

        dynamoDb().tagResource(request -> request.resourceArn(table().tableArn())
                .tags(tag -> tag.key("team").value("green")));
        stack.update(template(settings.formatted("blue").replace("'MaxReadRequestUnits':50",
                "'MaxReadRequestUnits':60"), INDEX, ""), "UPDATE_COMPLETE");

        assertEquals(60, table().onDemandThroughput().maxReadRequestUnits());
        assertEquals(Map.of("team", "green"), tags());
    }

    @Test
    void aCapacityAndAnIndexAnUpdateDoesNotChangeStayAsTheyWereSetOutsideTheStack() {
        String capacity = "'ProvisionedThroughput':{'ReadCapacityUnits':3,'WriteCapacityUnits':3}";
        String tagged = capacity + ",'Tags':[{'Key':'team','Value':'%s'}],";
        stack.create(provisioned(template(tagged.formatted("red"), "," + capacity, "")));
        String table = name();
        dynamoDb().updateTable(request -> request.tableName(table)
                .provisionedThroughput(units -> units.readCapacityUnits(9L).writeCapacityUnits(8L)));
        dynamoDb().updateTable(request -> request.tableName(table)
                .globalSecondaryIndexUpdates(update -> update.delete(index -> index.indexName("by-other"))));

        stack.update(provisioned(template(tagged.formatted("blue"), "," + capacity, "")), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "blue"), tags());
        assertEquals(9, table().provisionedThroughput().readCapacityUnits());
        assertEquals(8, table().provisionedThroughput().writeCapacityUnits());
        assertFalse(table().hasGlobalSecondaryIndexes());
    }

    @Test
    void anUnknownTableClassFailsTheCreateAndLeavesNoTable() {
        String refused = stack.name() + "-refused";
        try {
            CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), refused,
                    template("'TableName':'" + refused + "','TableClass':'COLD',", "", ""), "ROLLBACK_COMPLETE");

            assertFalse(dynamoDb().listTables().tableNames().contains(refused));
        } finally {
            CfnStackWaits.deleteStack(refused);
        }
    }

    private void assertEverySettingApplied() {
        TableDescription table = table();
        assertEquals("STANDARD_INFREQUENT_ACCESS", table.tableClassSummary().tableClassAsString());
        assertEquals(50, table.onDemandThroughput().maxReadRequestUnits());
        assertEquals(20, table.onDemandThroughput().maxWriteRequestUnits());
        assertEquals(7, table.globalSecondaryIndexes().getFirst().onDemandThroughput().maxReadRequestUnits());
        DescribeContributorInsightsResponse insights = insights(null);
        assertEquals("ENABLED", insights.contributorInsightsStatusAsString());
        assertEquals("THROTTLED_KEYS", insights.contributorInsightsModeAsString());
        assertEquals("ENABLED", insights("by-other").contributorInsightsStatusAsString());
    }

    private void assertDefaults(Long noMaximum) {
        TableDescription table = table();
        assertEquals("STANDARD", table.tableClassSummary().tableClassAsString());
        OnDemandThroughput index = table.globalSecondaryIndexes().getFirst().onDemandThroughput();
        if (noMaximum == null) {
            assertNull(table.onDemandThroughput());
            assertNull(index);
        } else {
            assertEquals(noMaximum, table.onDemandThroughput().maxReadRequestUnits());
            assertEquals(noMaximum, table.onDemandThroughput().maxWriteRequestUnits());
            assertEquals(noMaximum, index.maxReadRequestUnits());
        }
        assertEquals("DISABLED", insights(null).contributorInsightsStatusAsString());
        assertEquals("DISABLED", insights("by-other").contributorInsightsStatusAsString());
    }

    private static String template(String settings, String indexSettings, String more) {
        return ("{'Resources':{'Table':{'Type':'AWS::DynamoDB::Table','Properties':{'BillingMode':'PAY_PER_REQUEST',"
                + settings + "'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},"
                + "{'AttributeName':'other','AttributeType':'S'}],'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'}],"
                + "'GlobalSecondaryIndexes':[{'IndexName':'by-other','KeySchema':[{'AttributeName':'other',"
                + "'KeyType':'HASH'}],'Projection':{'ProjectionType':'ALL'}" + indexSettings + "}]}}" + more + "}}")
                .replace('\'', '"');
    }

    private static String provisioned(String template) {
        return template.replace("PAY_PER_REQUEST", "PROVISIONED");
    }

    private Map<String, String> tags() {
        return dynamoDb().listTagsOfResource(request -> request.resourceArn(table().tableArn())).tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private TableDescription table() {
        return dynamoDb().describeTable(request -> request.tableName(name())).table();
    }

    private DescribeContributorInsightsResponse insights(String index) {
        return dynamoDb().describeContributorInsights(request -> request.tableName(name()).indexName(index));
    }

    private DynamoDbClient dynamoDb() {
        return stack.client(DynamoDbClient.builder());
    }

    private String name() {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Table")).stackResourceDetail().physicalResourceId();
    }
}
