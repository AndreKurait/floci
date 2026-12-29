package io.floci.aws.services.iam;

import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DisassociationMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.MultiRegionConsistency;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableClass;
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus;
import software.amazon.awssdk.services.dynamodb.model.UpdateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateTimeToLiveRequest;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICATION_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.REPLICA_ACTIONS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.assertDenied;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.createsServiceLinkedRole;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An UpdateTable adding a replica needs, on the table in the replica's Region, the action botocore says its request
 * invokes there ("This request invokes the CreateTableReplica action in the destination Region") and the others the
 * global tables security page lists beside it ("You must have the following permissions on the table resource in the
 * Regions for the replicas to be added"); one updating a replica needs UpdateTable on the table in its Region. One
 * removing a replica needs there the action its request invokes, DeleteTableReplica, and the one the page lists beside
 * it ("in each Region where you're removing a replica"). Each
 * user here may also create the replication role DynamoDB creates for the account's first replica, so a replica is
 * decided on its Regions whichever test made that role; {@code DynamoDbServiceLinkedRoleCreationIntegrationTest}
 * checks the role itself.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaRegionEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void addingAReplicaNeedsItsActionsOnTheTableInTheReplicasRegion() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS);
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", tableArn("us-west-2", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2"))));
            adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            assertEquals(List.of("eu-west-1", "us-east-1"), admin.describeTable(r -> r.tableName(table)).table()
                    .replicas().stream().map(ReplicaDescription::regionName).sorted().toList());
        }
    }

    @Test
    void aReplicaRegionMissingOneOfTheListedActionsIsRefused() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS.stream()
                .filter(action -> !action.equals("dynamodb:Query")).toList());
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:Query", tableArn("eu-west-1", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1"))));
        }
    }

    /**
     * A Region no partition lists, one newer than the table of them or a name no Region has, is the destination Region
     * the request names all the same, and the replica's actions are checked there.
     */
    @Test
    void aReplicaInARegionNoPartitionListsIsCheckedThereToo() {
        String table = tableName();
        User user = userWith(table, "eu-west-1", REPLICA_ACTIONS);
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", tableArn("us-fake-1", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-fake-1"))));
            assertEquals(List.of(), admin.describeTable(r -> r.tableName(table)).table().replicas()
                    .stream().map(ReplicaDescription::regionName).toList());
        }
    }

    @Test
    void updatingAReplicaNeedsUpdateTableOnTheTableInItsRegion() {
        String table = tableName();
        User local = userWith(table, "us-east-1", List.of());
        User everywhere = userWith(table, "*", List.of("dynamodb:UpdateTable"));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient updatingHere = local.client();
             DynamoDbClient updating = everywhere.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            assertDenied(local, "dynamodb:UpdateTable", tableArn("eu-west-1", table),
                    () -> updatingHere.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1"))));
            updating.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1")));
        }
    }

    /**
     * botocore's UpdateTable documentation: "To use this operation to disassociate a local replica, you must have the
     * dynamodb:UpdateTable and dynamodb:DisassociateTableReplica IAM permissions on the local replica."
     */
    @Test
    void disassociatingTheLocalReplicaNeedsDisassociateTableReplicaOnItsTable() {
        String table = tableName();
        User updatingOnly = userWith(table, "us-east-1", List.of());
        User user = userWith(table, "us-east-1", List.of("dynamodb:DisassociateTableReplica"));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient refused = updatingOnly.client();
             DynamoDbClient disassociating = user.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            admin.updateTable(r -> r.tableName(table).disassociationProtectionEnabled(false));
            assertDenied(updatingOnly, "dynamodb:DisassociateTableReplica", tableArn("us-east-1", table),
                    () -> refused.updateTable(r -> r.tableName(table).replicaUpdates(disassociated("us-east-1"))));
            disassociating.updateTable(r -> r.tableName(table).replicaUpdates(disassociated("us-east-1")));
            assertEquals(List.of(), admin.describeTable(r -> r.tableName(table)).table().replicas());
        }
    }

    @Test
    void removingAReplicaNeedsItsActionsOnTheTableInItsRegion() {
        String table = tableName();
        User local = userWith(table, "us-east-1", List.of("dynamodb:DeleteTableReplica", "dynamodb:DeleteTable"));
        User half = userWith(table, "eu-west-1", List.of("dynamodb:DeleteTableReplica"));
        User both = userWith(table, "eu-west-1", List.of("dynamodb:DeleteTableReplica", "dynamodb:DeleteTable"));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient removingHere = local.client();
             DynamoDbClient removingHalf = half.client();
             DynamoDbClient removing = both.client()) {
            create(admin, table);
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2")));
            assertDenied(local, "dynamodb:DeleteTableReplica", tableArn("eu-west-1", table),
                    () -> removingHere.updateTable(r -> r.tableName(table).replicaUpdates(deleted("eu-west-1"))));
            assertDenied(half, "dynamodb:DeleteTable", tableArn("eu-west-1", table),
                    () -> removingHalf.updateTable(r -> r.tableName(table).replicaUpdates(deleted("eu-west-1"))));
            assertDenied(both, "dynamodb:DeleteTableReplica", tableArn("us-west-2", table),
                    () -> removing.updateTable(r -> r.tableName(table).replicaUpdates(deleted("us-west-2"))));
            removing.updateTable(r -> r.tableName(table).replicaUpdates(deleted("eu-west-1")));
            assertEquals(List.of("us-east-1", "us-west-2"), admin.describeTable(r -> r.tableName(table)).table()
                    .replicas().stream().map(ReplicaDescription::regionName).sorted().toList());
        }
    }

    /** "in all Regions containing replicas", which the table says and the request does not. */
    @Test
    void timeToLiveNeedsItsActionInTheRegionOfEachReplica() {
        String table = tableName();
        String action = "dynamodb:UpdateTimeToLive";
        String home = allow(List.of(action), tableArn("us-east-1", table));
        User local = userWith(home);
        User half = userWith(home + "," + allow(List.of(action), tableArn("eu-west-1", table)));
        User called = userWith(home + "," + Stream.of("eu-west-1", "us-west-2")
                .map(region -> inRegions(region, List.of(action))).collect(Collectors.joining(",")));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient asLocal = local.client();
             DynamoDbClient asHalf = half.client();
             DynamoDbClient asCalled = called.client()) {
            create(admin, table);
            asLocal.updateTimeToLive(timeToLive(table, true));
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            admin.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2")));
            assertDenied(local, action, tableArn("eu-west-1", table),
                    () -> asLocal.updateTimeToLive(timeToLive(table, false)));
            assertDenied(half, action, tableArn("us-west-2", table),
                    () -> asHalf.updateTimeToLive(timeToLive(table, false)));
            assertEquals(TimeToLiveStatus.ENABLED, admin.describeTimeToLive(r -> r.tableName(table))
                    .timeToLiveDescription().timeToLiveStatus());
            asCalled.updateTimeToLive(timeToLive(tableArn("us-east-1", table), false));
            admin.updateTable(r -> r.tableName(table).replicaUpdates(deleted("eu-west-1"), deleted("us-west-2")));
            asLocal.updateTimeToLive(timeToLive(table, true));
        }
    }

    private static UpdateTimeToLiveRequest timeToLive(String table, boolean enabled) {
        return UpdateTimeToLiveRequest.builder().tableName(table)
                .timeToLiveSpecification(ttl -> ttl.attributeName("until").enabled(enabled)).build();
    }

    /** The policies that page gives for a witness allow its action on the two replicas' tables, not in its Region. */
    @Test
    void aWitnessNeedsItsActionOnTheReplicasTables() {
        String table = tableName();
        List<String> replica = Stream.concat(REPLICA_ACTIONS.stream(),
                Stream.of("dynamodb:DeleteTable", "dynamodb:DeleteTableReplica")).toList();
        List<String> witness = List.of("dynamodb:CreateGlobalTableWitness", "dynamodb:DeleteGlobalTableWitness");
        String common = allow(List.of("dynamodb:UpdateTable"), tableArn("us-east-1", table)) + ","
                + allow(replica, tableArn("us-east-2", table)) + ",";
        User none = userWith(common + allow(witness, tableArn("us-west-2", table)));
        User home = userWith(common + allow(witness, tableArn("us-east-1", table)));
        User both = userWith(common + allow(witness, tableArn("us-east-1", table)) + ","
                + allow(witness, tableArn("us-east-2", table)));
        try (DynamoDbClient admin = admin(baseUri);
             DynamoDbClient asNone = none.client();
             DynamoDbClient asHome = home.client();
             DynamoDbClient asBoth = both.client()) {
            create(admin, table);
            assertDenied(none, "dynamodb:CreateGlobalTableWitness", tableArn("us-east-1", table),
                    () -> asNone.updateTable(withWitness(table)));
            assertDenied(home, "dynamodb:CreateGlobalTableWitness", tableArn("us-east-2", table),
                    () -> asHome.updateTable(withWitness(table)));
            asBoth.updateTable(withWitness(table));
            assertEquals("us-west-2", admin.describeTable(r -> r.tableName(table)).table().globalTableWitnesses()
                    .getFirst().regionName());

            assertDenied(none, "dynamodb:DeleteGlobalTableWitness", tableArn("us-east-1", table),
                    () -> asNone.updateTable(withoutWitness(table)));
            assertDenied(home, "dynamodb:DeleteGlobalTableWitness", tableArn("us-east-2", table),
                    () -> asHome.updateTable(withoutWitness(table)));
            asBoth.updateTable(withoutWitness(table));
            assertEquals(List.of(), admin.describeTable(r -> r.tableName(table)).table().globalTableWitnesses());
        }
    }

    private static Consumer<UpdateTableRequest.Builder> withWitness(String table) {
        return request -> request.tableName(table).multiRegionConsistency(MultiRegionConsistency.STRONG)
                .replicaUpdates(created("us-east-2"))
                .globalTableWitnessUpdates(update -> update.create(witness -> witness.regionName("us-west-2")));
    }

    private static Consumer<UpdateTableRequest.Builder> withoutWitness(String table) {
        return request -> request.tableName(table).replicaUpdates(deleted("us-east-2"))
                .globalTableWitnessUpdates(update -> update.delete(witness -> witness.regionName("us-west-2")));
    }

    private static String allow(List<String> actions, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":[\"" + String.join("\",\"", actions) + "\"],\"Resource\":\""
                + resource + "\"}";
    }

    /**
     * The policy that page gives for adding replicas in some Regions alone, by {@code aws:RequestedRegion}: UpdateTable
     * in the table's Region, and what a replica needs in the replicas'.
     */
    @Test
    void aReplicasActionsAreCheckedAsCalledInItsRegion() {
        String table = tableName();
        User user = userWith(inRegions("us-east-1", List.of("dynamodb:UpdateTable")) + ","
                + inRegions("eu-west-1", Stream.concat(REPLICA_ACTIONS.stream(), Stream.of("dynamodb:UpdateTable",
                        "dynamodb:DeleteTable", "dynamodb:DeleteTableReplica")).toList()));
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            assertDenied(user, "dynamodb:CreateTableReplica", tableArn("us-west-2", table),
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2"))));
            adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
            adding.updateTable(r -> r.tableName(table).replicaUpdates(updated("eu-west-1")));
            adding.updateTable(r -> r.tableName(table).replicaUpdates(deleted("eu-west-1")));
        }
    }

    @Test
    void aDenyOfARegionRefusesAReplicaThere() {
        String table = tableName();
        User user = userWith("{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"*\"},"
                + inRegions("eu-west-1", List.of("dynamodb:*")).replace("Allow", "Deny"));
        try (DynamoDbClient adding = user.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            DynamoDbException denied = assertThrows(DynamoDbException.class,
                    () -> adding.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1"))));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            adding.updateTable(r -> r.tableName(table).replicaUpdates(created("us-west-2")));
        }
    }

    /** AWS lists tags among the settings that are not synchronized across the replicas of a global table. */
    @Test
    void theTablesTagsSayNothingOfItsReplica() {
        String table = tableName();
        String tagged = "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"red\"}}}";
        User allowedByTag = userWith("{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"*\"," + tagged);
        User deniedByTag = userWith("{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"dynamodb:CreateTableReplica\",\"Resource\":\"*\"," + tagged);
        try (DynamoDbClient allowed = allowedByTag.client();
             DynamoDbClient denied = deniedByTag.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            admin.tagResource(r -> r.resourceArn(tableArn("us-east-1", table)).tags(t -> t.key("team").value("red")));
            allowed.describeTable(r -> r.tableName(table));
            assertDenied(allowedByTag, "dynamodb:CreateTableReplica", tableArn("eu-west-1", table),
                    () -> allowed.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1"))));
            denied.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
        }
    }

    /** AWS lists resource-based policies there too, so one naming the table in every Region is the table's alone. */
    @Test
    void theTablesPolicySaysNothingOfItsReplica() {
        String table = tableName();
        User allowedByPolicy = userWith(table, "eu-west-1", List.of());
        User deniedByPolicy = userWith("{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"*\"}");
        try (DynamoDbClient allowed = allowedByPolicy.client();
             DynamoDbClient denied = deniedByPolicy.client();
             DynamoDbClient admin = admin(baseUri)) {
            create(admin, table);
            admin.putResourcePolicy(r -> r.resourceArn(tableArn("us-east-1", table)).policy(
                    "{\"Version\":\"2012-10-17\",\"Statement\":["
                            + policyStatement("Allow", allowedByPolicy, "dynamodb:*", table) + ","
                            + policyStatement("Deny", deniedByPolicy, "dynamodb:CreateTableReplica", table) + "]}"));
            allowed.describeTable(r -> r.tableName(table));
            assertDenied(allowedByPolicy, "dynamodb:CreateTableReplica", tableArn("eu-west-1", table),
                    () -> allowed.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1"))));
            denied.updateTable(r -> r.tableName(table).replicaUpdates(created("eu-west-1")));
        }
    }

    private static String policyStatement(String effect, User user, String action, String table) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_ID + ":user/"
                + user.name() + "\"},\"Action\":\"" + action + "\",\"Resource\":\"" + tableArn("*", table) + "\"}";
    }

    private static String inRegions(String region, List<String> actions) {
        return "{\"Effect\":\"Allow\",\"Action\":[\"" + String.join("\",\"", actions) + "\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":[\"" + region + "\"]}}}";
    }

    private static ReplicationGroupUpdate created(String region) {
        return ReplicationGroupUpdate.builder().create(c -> c.regionName(region)).build();
    }

    private static ReplicationGroupUpdate updated(String region) {
        return ReplicationGroupUpdate.builder().update(u -> u.regionName(region).tableClassOverride(TableClass.STANDARD))
                .build();
    }

    private static ReplicationGroupUpdate disassociated(String region) {
        return ReplicationGroupUpdate.builder().disassociate(d -> d.regionName(region)
                .disassociationMode(DisassociationMode.WAIT_FOR_REPLICATION)).build();
    }

    private static ReplicationGroupUpdate deleted(String region) {
        return ReplicationGroupUpdate.builder().delete(d -> d.regionName(region)).build();
    }

    private static String tableName() {
        return "replica-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void create(DynamoDbClient admin, String table) {
        admin.createTable(r -> r.tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)));
        cleanup.register(() -> {
            try (DynamoDbClient cleaning = admin(baseUri)) {
                cleaning.deleteTable(r -> r.tableName(table));
            }
        });
    }

    /**
     * A user allowed UpdateTable on the table in us-east-1, where the requests are sent, {@code actions} on the table
     * in {@code region}, and the replication role DynamoDB creates.
     */
    private User userWith(String table, String region, List<String> actions) {
        String statements = "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:UpdateTable\",\"Resource\":\""
                + tableArn("us-east-1", table) + "\"}";
        if (!actions.isEmpty()) {
            statements += ",{\"Effect\":\"Allow\",\"Action\":[" + actions.stream()
                    .map(action -> "\"" + action + "\"").collect(Collectors.joining(",")) + "],\"Resource\":\""
                    + tableArn(region, table) + "\"}";
        }
        return userWith(statements);
    }

    /** A user allowed {@code statements} and to create the replication role. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "replica",
                statements + "," + createsServiceLinkedRole(REPLICATION, REPLICATION_ROLE));
    }
}
