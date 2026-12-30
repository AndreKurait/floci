package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.Tag;
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack adds a replica to a global table, or removes one, only as whoever runs it may do so directly. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlobalTableReplicaIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String HOME = "us-east-1";
    private static final String WEST = "us-west-2";
    private static final String OHIO = "us-east-2";
    private static final String IRELAND = "eu-west-1";
    private static final String CREATE = "dynamodb:CreateTable";
    private static final String UPDATE = "dynamodb:UpdateTable";
    private static final String DELETE = "dynamodb:DeleteTable";
    private static final String ADD_REPLICA = "dynamodb:CreateTableReplica";
    private static final String REMOVE_REPLICA = "dynamodb:DeleteTableReplica";
    private static final String DISASSOCIATE = "dynamodb:DisassociateTableReplica";
    private static final String ADD_WITNESS = "dynamodb:CreateGlobalTableWitness";
    private static final String REMOVE_WITNESS = "dynamodb:DeleteGlobalTableWitness";
    private static final String TTL = "dynamodb:UpdateTimeToLive";
    private static final String EXPIRING =
            "\"TimeToLiveSpecification\":{\"AttributeName\":\"until\",\"Enabled\":true},";
    private static final String TAG = "dynamodb:TagResource";
    private static final String UNTAG = "dynamodb:UntagResource";
    private static final String CREATE_ROLE = "iam:CreateServiceLinkedRole";

    private final String table = "global-" + suffix;
    private DynamoDbClient dynamoDb;

    @BeforeEach
    void open() {
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    @AfterEach
    void close() {
        dynamoDb.close();
    }

    @Test
    void aGlobalTableIsMadeOnlyByWhoMayAddItsReplicas() {
        String template = globalTable("", HOME, WEST);
        String makeAndDelete = String.join(",", home(CREATE), home(DELETE));

        assertCreateRefused(caller(STACKS_ONLY, makeAndDelete, home(UPDATE)), template, ADD_REPLICA, arn(WEST));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, makeAndDelete, home(UPDATE), replica(IRELAND)), template, ADD_REPLICA,
                arn(WEST));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, makeAndDelete, replica(WEST)), template, UPDATE, arn(HOME));
        deleteStack(root);
        assertEquals(List.of(), dynamoDb.listTables().tableNames());

        deploy("CreateStack", caller(STACKS_ONLY, home(CREATE), home(UPDATE), replica(WEST)), template,
                "CREATE_COMPLETE");
        assertEquals(Set.of(WEST), replicas());
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, home(CREATE)), globalTable("", HOME), "CREATE_COMPLETE");
        assertEquals(Set.of(), replicas());
        deleteStack(root);
    }

    /** The table is there before its replicas are, and the rollback deletes it only where that is allowed. */
    @Test
    void aGlobalTableWithoutItsReplicasIsDeletedOnlyByWhoMay() {
        createAs(caller(STACKS_ONLY, home(CREATE), home(UPDATE)), globalTable("", HOME, WEST), null);

        assertEquals("ROLLBACK_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + ADD_REPLICA));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DELETE));
        assertEquals(List.of(table), dynamoDb.listTables().tableNames());
        deleteStack(root);
        assertEquals(List.of(), dynamoDb.listTables().tableNames());
    }

    /** The table has its tags when its replicas are added, so an Allow and a Deny on them count. */
    @Test
    void theTagsOfANewGlobalTableSayWhoMayAddItsReplicas() {
        String tagged = tagged(globalTable("", HOME, WEST), HOME, "red");
        String make = String.join(",", home(CREATE), home(TAG), replica(WEST));

        assertCreateRefused(caller(STACKS_ONLY, make, home(UPDATE), home(DELETE), ofTeamRed("Deny")), tagged, UPDATE,
                arn(HOME));
        deleteStack(root);
        assertEquals(List.of(), dynamoDb.listTables().tableNames());
        deploy("CreateStack", caller(STACKS_ONLY, make, ofTeamRed("Allow")), tagged, "CREATE_COMPLETE");
        assertEquals(Set.of(WEST), replicas());
        deleteStack(root);
    }

    /** By the policy AWS's page gives for some Regions alone: a replica's actions are called in its Region. */
    @Test
    void aReplicasActionsAreCheckedAsCalledInItsRegion() {
        String make = String.join(",", home(CREATE), home(UPDATE));

        assertCreateRefused(caller(STACKS_ONLY, make, home(DELETE), calledIn(HOME, replicaTable(WEST))),
                globalTable("", HOME, WEST), ADD_REPLICA, arn(WEST));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, make, calledIn(WEST, replicaTable(WEST)), replicationRole()),
                globalTable("", HOME, WEST), "CREATE_COMPLETE");
        assertEquals(Set.of(WEST), replicas());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE), calledIn(WEST, removed(WEST))), globalTable("", HOME),
                "UPDATE_COMPLETE");
        assertEquals(Set.of(), replicas());
        deleteStack(root);
    }

    /** DynamoDB creates the role that replicates tables with an account's first replica, and asks for it no more. */
    @Test
    void theFirstReplicaIsAddedOnlyByWhoMayHaveItsRoleMade() {
        String template = globalTable("", HOME, WEST);
        String make = String.join(",", home(CREATE), home(UPDATE), home(DELETE), replicaTable(WEST));

        assertCreateRefused(caller(STACKS_ONLY, make), template, CREATE_ROLE, replicationRoleArn());
        deleteStack(root);
        assertEquals(List.of(), dynamoDb.listTables().tableNames());

        deploy("CreateStack", caller(STACKS_ONLY, make, replicationRole()), template, "CREATE_COMPLETE");
        assertEquals(Set.of(WEST), replicas());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, make), template, "CREATE_COMPLETE");
        assertEquals(Set.of(WEST), replicas());
        deleteStack(root);
    }

    /** AWS's page gives the witness's action on the tables of the two replicas. */
    @Test
    void aWitnessComesAndGoesOnlyAsTheCallerMay() {
        String strong = globalTable("\"MultiRegionConsistency\":\"STRONG\",\"GlobalTableWitnesses\":[{\"Region\":\""
                + WEST + "\"}],", HOME, OHIO);
        String make = String.join(",", home(CREATE), home(UPDATE), replica(OHIO), removed(OHIO));
        String addAtHome = home(ADD_WITNESS);
        String removeAtHome = home(REMOVE_WITNESS);

        assertCreateRefused(caller(STACKS_ONLY, make, home(DELETE)), strong, ADD_WITNESS, arn(HOME));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, make, home(DELETE), addAtHome), strong, ADD_WITNESS, arn(OHIO));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, make, addAtHome, statement("Allow", ADD_WITNESS, arn(OHIO))), strong,
                "CREATE_COMPLETE");
        assertEquals(1, witnesses());

        assertUpdateRefused(globalTable("", HOME), REMOVE_WITNESS, arn(HOME), make);
        assertUpdateRefused(globalTable("", HOME), REMOVE_WITNESS, arn(OHIO), make, removeAtHome);
        assertEquals(1, witnesses());
        deploy("UpdateStack", caller(STACKS_ONLY, make, removeAtHome, statement("Allow", REMOVE_WITNESS, arn(OHIO))),
                globalTable("", HOME), "UPDATE_COMPLETE");
        assertEquals(0, witnesses());
        deleteStack(root);
    }

    @Test
    void anUpdateAddsAndRemovesAReplicaOnlyAsTheCallerMay() {
        deploy("CreateStack", root, globalTable("", HOME, WEST), "CREATE_COMPLETE");
        String both = globalTable("", HOME, WEST, IRELAND);

        assertUpdateRefused(both, ADD_REPLICA, arn(IRELAND), home(UPDATE), replica(WEST));
        assertUpdateRefused(both, UPDATE, arn(HOME), home("dynamodb:UpdateItem"), replica(IRELAND));
        assertEquals(Set.of(WEST), replicas());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE), replica(IRELAND)), both, "UPDATE_COMPLETE");
        assertEquals(Set.of(WEST, IRELAND), replicas());

        assertUpdateRefused(globalTable(EXPIRING, HOME, WEST, IRELAND), TTL, arn(IRELAND), home(TTL),
                statement("Allow", TTL, arn(WEST)));
        deploy("UpdateStack", caller(STACKS_ONLY, home(TTL), statement("Allow", TTL, arn(WEST)),
                statement("Allow", TTL, arn(IRELAND))), globalTable(EXPIRING, HOME, WEST, IRELAND), "UPDATE_COMPLETE");
        assertEquals(TimeToLiveStatus.ENABLED, dynamoDb.describeTimeToLive(request -> request.tableName(table))
                .timeToLiveDescription().timeToLiveStatus());

        String fewer = globalTable(EXPIRING, HOME, IRELAND);
        assertUpdateRefused(fewer, UPDATE, arn(HOME), home("dynamodb:UpdateItem"), removed(WEST));
        assertUpdateRefused(fewer, REMOVE_REPLICA, arn(WEST), home(UPDATE), removed(IRELAND));
        assertEquals(Set.of(WEST, IRELAND), replicas());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE), removed(WEST)), fewer, "UPDATE_COMPLETE");
        assertEquals(Set.of(IRELAND), replicas());
        deleteStack(root);
    }

    /** The protection is a setting of the table, and leaving the global table has an action of its own beside it. */
    @Test
    void aReplicaLeavesItsGlobalTableOnlyAsTheCallerMay() {
        String replica = globalTable("", HOME, WEST);
        String unprotected = replica.replace("{\"Region\":\"" + HOME + "\"", "{\"Region\":\"" + HOME
                + "\",\"DisassociationProtectionEnabled\":false");
        String regional = globalTable("\"TableType\":\"Regional\",", HOME);
        deploy("CreateStack", root, replica, "CREATE_COMPLETE");

        assertUpdateRefused(unprotected, UPDATE, arn(HOME), home(DISASSOCIATE));
        assertEquals(true, dynamoDb.describeTable(request -> request.tableName(table)).table()
                .disassociationProtectionEnabled());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE)), unprotected, "UPDATE_COMPLETE");

        assertUpdateRefused(regional, DISASSOCIATE, arn(HOME), home(UPDATE), removed(WEST));
        assertUpdateRefused(regional, UPDATE, arn(HOME), home(DISASSOCIATE), removed(WEST));
        assertEquals(Set.of(WEST), replicas());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE), home(DISASSOCIATE)), regional, "UPDATE_COMPLETE");
        assertEquals(Set.of(), replicas());
        deleteStack(root);
    }

    /** The table of the new name is asked for as a new one, and the former as a delete asks. */
    @Test
    void aGlobalTableGetsAnotherNameOnlyByWhoMayMakeItWithItsReplicas() {
        String template = globalTable("", HOME, WEST);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String other = table + "-2";
        String make = String.join(",", home(CREATE), home(UPDATE), home(DELETE)).replace(table, other);
        String renamed = template.replace(table, other);

        assertUpdateRefused(renamed, ADD_REPLICA, arn(WEST) + "-2", make);
        assertEquals(List.of(table), dynamoDb.listTables().tableNames());
        assertEquals(Set.of(WEST), replicas());

        deploy("UpdateStack", caller(STACKS_ONLY, make, replica(WEST).replace(table, other), home(DELETE),
                statement("Allow", DELETE, arn(WEST))), renamed, "UPDATE_COMPLETE");
        assertEquals(List.of(other), dynamoDb.listTables().tableNames());
        deleteStack(root);
    }

    /** The table's setting is applied to each replica that is added. */
    @Test
    void aReplicaIsAddedToATableWithTimeToLiveOnlyByWhoMaySetItThere() {
        String make = String.join(",", home(CREATE), home(UPDATE), home(TTL), replica(WEST));
        assertCreateRefused(caller(STACKS_ONLY, make), globalTable(EXPIRING, HOME, WEST), TTL, arn(WEST));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, make, statement("Allow", TTL, arn(WEST))),
                globalTable(EXPIRING, HOME, WEST), "CREATE_COMPLETE");

        String both = globalTable(EXPIRING, HOME, WEST, IRELAND);
        assertUpdateRefused(both, TTL, arn(IRELAND), home(UPDATE), replica(IRELAND));
        assertEquals(Set.of(WEST), replicas());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE), replica(IRELAND),
                statement("Allow", TTL, arn(IRELAND))), both, "UPDATE_COMPLETE");
        assertEquals(Set.of(WEST, IRELAND), replicas());
        deleteStack(root);
    }

    /** The tags of each entry in {@code Replicas} are its own table's, in its own Region, and need nothing more. */
    @Test
    void theTagsOfEachReplicaChangeOnlyAsTheCallerMay() {
        String make = String.join(",", home(CREATE), home(UPDATE), home(TAG), replica(WEST));
        String red = tagged(tagged(globalTable("", HOME, WEST), HOME, "red"), WEST, "red");
        assertCreateRefused(caller(STACKS_ONLY, make), red, TAG, arn(WEST));
        deleteStack(root);
        String tagsWest = statement("Allow", TAG, arn(WEST));
        deploy("CreateStack", caller(STACKS_ONLY, make, tagsWest), red, "CREATE_COMPLETE");
        assertEquals(Map.of("team", "red"), tags());

        String blueAtHome = tagged(tagged(globalTable("", HOME, WEST), HOME, "blue"), WEST, "red");
        assertUpdateRefused(blueAtHome, TAG, arn(HOME), tagsWest);
        assertUpdateRefused(blueAtHome.replace("{\"Region\":\"" + HOME + "\"", "{\"Region\":\"" + HOME
                + "\",\"DeletionProtectionEnabled\":true"), "dynamodb:", UPDATE, home(TAG));
        assertEquals(Map.of("team", "red"), tags());
        deploy("UpdateStack", caller(STACKS_ONLY, home(TAG)), blueAtHome, "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "blue"), tags());

        String none = globalTable("", HOME, WEST);
        String untagsWest = statement("Allow", UNTAG, arn(WEST));
        assertUpdateRefused(none, UNTAG, arn(WEST), home(UNTAG), home(TAG), tagsWest);
        assertUpdateRefused(none, UNTAG, arn(HOME), untagsWest, home(TAG), tagsWest);
        assertEquals(Map.of("team", "blue"), tags());
        deploy("UpdateStack", caller(STACKS_ONLY, home(UNTAG), untagsWest), none, "UPDATE_COMPLETE");
        assertEquals(Map.of(), tags());
        deleteStack(root);
    }

    /** An update of something else leaves tags given outside the stack as they are, so it needs no action on them. */
    @Test
    void tagsGivenOutsideTheStackStayWithoutTheirActionWhereTheUpdateLeavesThem() {
        String red = tagged(globalTable("", HOME, WEST), HOME, "red");
        deploy("CreateStack", root, red, "CREATE_COMPLETE");
        dynamoDb.tagResource(request -> request.resourceArn(arn(HOME)).tags(tag -> tag.key("team").value("green")));

        deploy("UpdateStack", caller(STACKS_ONLY, home(UPDATE)), red.replace("{\"Region\":\"" + HOME + "\"",
                "{\"Region\":\"" + HOME + "\",\"TableClass\":\"STANDARD_INFREQUENT_ACCESS\""), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "green"), tags());
        deleteStack(root);
    }

    /** A new table's replicas take the tags of their entries whether or not the update changes those. */
    @Test
    void theTagsOfANewTablesReplicaNeedTheirActionWithoutAChange() {
        String red = tagged(globalTable("", HOME, WEST), WEST, "red");
        deploy("CreateStack", root, red, "CREATE_COMPLETE");
        String renamed = red.replace("\"TableName\":\"" + table, "\"TableName\":\"" + table + "-b");
        String make = Stream.of(home(CREATE), home(UPDATE), home(DELETE), replica(WEST), removed(WEST))
                .map(statement -> statement.replace(table + "\"", table + "*\"")).collect(Collectors.joining(","));

        assertUpdateRefused(renamed, TAG, arn(WEST) + "-b", make);
        deploy("UpdateStack", caller(STACKS_ONLY, make, statement("Allow", TAG, arn(WEST) + "-b")), renamed,
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** The type's schema has a delete remove each replica by DeleteTable, not by DeleteTableReplica. */
    @Test
    void aGlobalTableIsDeletedOnlyByWhoMayDeleteItsReplicas() {
        deploy("CreateStack", root, globalTable("", HOME, WEST, IRELAND), "CREATE_COMPLETE");
        String deleteWest = statement("Allow", DELETE, arn(WEST));

        cfn("DeleteStack", caller(STACKS_ONLY, home(DELETE), deleteWest)).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: " + DELETE));
        assertThat(reason, containsString(arn(IRELAND)));
        assertEquals(Set.of(WEST, IRELAND), replicas());

        deleteStack(caller(STACKS_ONLY, home(DELETE), deleteWest, statement("Allow", DELETE, arn(IRELAND))));
        assertEquals(List.of(), dynamoDb.listTables().tableNames());
    }

    /** The caller may take the replica away and not add one, or the other way round. */
    @Test
    void aRollbackPutsTheReplicasBackOnlyAsTheCallerMay() {
        String one = globalTable("", HOME);
        String two = globalTable("", HOME, WEST);
        deploy("CreateStack", root, two, "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, home(UPDATE), removed(WEST)), one, ADD_REPLICA);
        assertEquals(Set.of(), replicas());
        continueRollback(caller(STACKS_ONLY, home(UPDATE), replica(IRELAND)), "UPDATE_ROLLBACK_FAILED");
        continueRollback(caller(STACKS_ONLY, home(UPDATE), replica(WEST)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(WEST), replicas());

        deploy("UpdateStack", root, one, "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, home(UPDATE), replica(WEST)), two, REMOVE_REPLICA);
        assertEquals(Set.of(WEST), replicas());
        continueRollback(caller(STACKS_ONLY, home(UPDATE), removed(WEST)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(), replicas());
        deleteStack(root);
    }

    @Test
    void aRollbackPutsTheWitnessBackOnlyAsTheCallerMay() {
        String strong = globalTable("\"MultiRegionConsistency\":\"STRONG\",\"GlobalTableWitnesses\":[{\"Region\":\""
                + WEST + "\"}],", HOME, OHIO);
        String both = String.join(",", home(UPDATE), replica(OHIO), removed(OHIO));
        String add = home(ADD_WITNESS) + "," + statement("Allow", ADD_WITNESS, arn(OHIO));
        String remove = home(REMOVE_WITNESS) + "," + statement("Allow", REMOVE_WITNESS, arn(OHIO));
        deploy("CreateStack", root, strong, "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, both, remove), globalTable("", HOME), ADD_WITNESS);
        assertEquals(0, witnesses());
        continueRollback(caller(STACKS_ONLY, both, add), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, witnesses());

        deploy("UpdateStack", root, globalTable("", HOME), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, both, add), strong, REMOVE_WITNESS);
        continueRollback(caller(STACKS_ONLY, both, remove), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(0, witnesses());
        deleteStack(root);
    }

    /** A replica that comes back takes the tags of its entry and the table's time to live again. */
    @Test
    void aRollbackGivesAReplicaItsTagsAndTimeToLiveOnlyAsTheCallerMay() {
        String red = tagged(globalTable(EXPIRING, HOME, WEST), WEST, "red");
        String back = String.join(",", home(UPDATE), removed(WEST), replica(WEST));
        String tagsWest = statement("Allow", TAG, arn(WEST));
        String expiresWest = statement("Allow", TTL, arn(WEST));
        deploy("CreateStack", root, red, "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, back, expiresWest), globalTable(EXPIRING, HOME), TAG);
        continueRollback(caller(STACKS_ONLY, back, tagsWest), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + TTL));
        assertEquals(Set.of(), replicas());
        continueRollback(caller(STACKS_ONLY, back, tagsWest, expiresWest), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(WEST), replicas());

        String untagsWest = statement("Allow", UNTAG, arn(WEST));
        String none = globalTable(EXPIRING, HOME, WEST);
        assertUndoRefused(caller(STACKS_ONLY, home(UPDATE), untagsWest), none, TAG);
        continueRollback(caller(STACKS_ONLY, home(UPDATE), tagsWest), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /** Nothing but the tags changed, so putting them back needs nothing but their action either. */
    @Test
    void aRollbackOfTheTagsNeedsOnlyTheirAction() {
        String none = globalTable("", HOME, WEST);
        deploy("CreateStack", root, tagged(tagged(none, HOME, "red"), WEST, "red"), "CREATE_COMPLETE");
        String blue = tagged(tagged(none, HOME, "blue"), WEST, "blue");

        deploy("UpdateStack", caller(STACKS_ONLY, home(TAG), statement("Allow", TAG, arn(WEST))),
                failingAfter("Resource", blue), "UPDATE_ROLLBACK_COMPLETE");

        // The table was updated, so what is undone is its tags.
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString(refusalOf("sns:CreateTopic")));
        assertEquals(Map.of("team", "red"), tags());
        deleteStack(root);
    }

    private void assertUpdateRefused(String template, String action, String part, String... statements) {
        deploy("UpdateStack", caller(STACKS_ONLY, String.join(",", statements)), template,
                "UPDATE_ROLLBACK_COMPLETE");
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: " + action));
        assertThat(reason, containsString(part));
    }

    private String globalTable(String settings, String... regions) {
        return resource("AWS::DynamoDB::GlobalTable", "\"TableName\":\"" + table + "\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\"," + settings
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],\"Replicas\":["
                + Arrays.stream(regions).map(region -> "{\"Region\":\"" + region + "\"}")
                .collect(Collectors.joining(",")) + "]");
    }

    /** {@code template} with a tag in the entry of {@code Replicas} for {@code region}. */
    private static String tagged(String template, String region, String team) {
        return template.replace("{\"Region\":\"" + region + "\"", "{\"Region\":\"" + region
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]");
    }

    private Map<String, String> tags() {
        return dynamoDb.listTagsOfResource(request -> request.resourceArn(arn(HOME))).tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private String arn(String region) {
        return "arn:aws:dynamodb:" + region + ":" + account + ":table/" + table;
    }

    private String home(String action) {
        return statement("Allow", action, arn(HOME));
    }

    private String ofTeamRed(String effect) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + UPDATE + "\",\"Resource\":\"" + arn(HOME)
                + "\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"red\"}}}";
    }

    /** {@code statements}, each holding only for a request called in {@code region}. */
    private static String calledIn(String region, String statements) {
        return statements.replace("}", ",\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region
                + "\"}}}");
    }

    /** What a replica that is added needs, the role of an account's first one among it. */
    private String replica(String region) {
        return replicaTable(region) + "," + replicationRole();
    }

    private String replicationRole() {
        return statement("Allow", CREATE_ROLE, replicationRoleArn());
    }

    private String replicationRoleArn() {
        return "arn:aws:iam::" + account + ":role/aws-service-role/" + DynamoDbEnforcementFixtures.REPLICATION + "/"
                + DynamoDbEnforcementFixtures.REPLICATION_ROLE;
    }

    /** What a replica that is added needs on the table in its Region. */
    private String replicaTable(String region) {
        return "{\"Effect\":\"Allow\",\"Resource\":\"" + arn(region) + "\",\"Action\":[" + Stream.of(ADD_REPLICA, CREATE,
                "dynamodb:Query", "dynamodb:Scan", "dynamodb:UpdateItem", "dynamodb:PutItem", "dynamodb:GetItem",
                "dynamodb:DeleteItem", "dynamodb:BatchWriteItem").map(action -> "\"" + action + "\"")
                .collect(Collectors.joining(",")) + "]}";
    }

    /** What a replica that is removed needs on the table in its Region. */
    private String removed(String region) {
        return statement("Allow", REMOVE_REPLICA, arn(region)) + ","
                + statement("Allow", DELETE, arn(region));
    }

    private int witnesses() {
        return dynamoDb.describeTable(request -> request.tableName(table)).table().globalTableWitnesses().size();
    }

    /** The Regions of the table's replicas beside its own. */
    private Set<String> replicas() {
        return dynamoDb.describeTable(request -> request.tableName(table)).table().replicas().stream()
                .map(ReplicaDescription::regionName).filter(region -> !HOME.equals(region))
                .collect(Collectors.toSet());
    }
}
