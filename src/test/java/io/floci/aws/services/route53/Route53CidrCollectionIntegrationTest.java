package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.CidrCollection;
import software.amazon.awssdk.services.route53.model.CidrCollectionChange;
import software.amazon.awssdk.services.route53.model.CollectionSummary;
import software.amazon.awssdk.services.route53.model.LocationSummary;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;
import software.amazon.awssdk.services.route53.model.TestDnsAnswerResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** CIDR collections, and the records of IP-based routing that answer for their locations. */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Route53CidrCollectionIntegrationTest {

    private static final String ACCOUNT = "555566668157";
    private static final String LIMITED = "555566668158";
    private static final String MISSING = "00000000-0000-0000-0000-000000000000";
    private static final String PUT = "PUT";
    private static final String DELETE = "DELETE_IF_EXISTS";

    private Route53Client route53;

    @BeforeAll
    void open() {
        route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    void close() {
        route53.close();
    }

    @Test
    void aCollectionIsMadeOnceForItsNameAndCallerReference() {
        CidrCollection made = create("made-once", "first");
        assertEquals("arn:aws:route53:::cidrcollection/" + made.id(), made.arn());
        assertEquals("made-once", made.name());
        assertEquals(1, made.version());
        assertEquals(made, create("made-once", "first"));
        AwsSdkErrors.assertAwsError("CidrCollectionAlreadyExistsException", 400, () -> create("made-once", "second"));
        AwsSdkErrors.assertAwsError("InvalidInput", 400, () -> create("no spaces", "first"));

        assertEquals(List.of(made.arn()), route53.listCidrCollectionsPaginator(all -> { }).cidrCollections().stream()
                .filter(summary -> summary.id().equals(made.id())).map(CollectionSummary::arn).toList());
        route53.deleteCidrCollection(request -> request.id(made.id()));
        AwsSdkErrors.assertAwsError("NoSuchCidrCollectionException", 404,
                () -> route53.deleteCidrCollection(request -> request.id(made.id())));
    }

    @Test
    void changesAreMadeTogetherAndCountTheVersionUp() {
        String id = create("changed", "changed").id();
        change(id, 1L, blocks(PUT, "office", "10.1.2.0/24", "10.0.0.0/8"), blocks(PUT, "home", "2001:DB8:1::/48"));
        assertEquals(List.of("home 2001:db8:1::/48", "office 10.0.0.0/8", "office 10.1.2.0/24"), blocksOf(id));
        assertEquals(List.of("home", "office"), locationsOf(id));

        AwsSdkErrors.assertAwsError("CidrCollectionVersionMismatchException", 409,
                () -> change(id, 1L, blocks(DELETE, "office", "10.0.0.0/8")));
        AwsSdkErrors.assertAwsError("CidrBlockInUseException", 400,
                () -> change(id, null, blocks(PUT, "home", "192.0.2.0/24", "10.0.0.0/8")));
        for (String block : List.of("10.1.2.0/25", "0.0.0.0/0", "2001:db8::/49", "10.1.2.3", "office")) {
            AwsSdkErrors.assertAwsError("InvalidInput", 400,
                    () -> change(id, null, blocks(PUT, "other", "192.0.2.0/24", block)));
        }
        AwsSdkErrors.assertAwsError("InvalidInput", 400,
                () -> change(id, null, blocks(PUT, "longer-than-16-chars", "192.0.2.0/24")));
        assertEquals(List.of("home 2001:db8:1::/48", "office 10.0.0.0/8", "office 10.1.2.0/24"), blocksOf(id));

        // A block that another location has, or none, is not there to be taken away.
        change(id, 2L, blocks(PUT, "home", "10.0.0.0/8"), blocks(DELETE, "office", "10.0.0.0/8", "198.51.100.0/24"),
                blocks(DELETE, "home", "10.1.2.0/24"));
        assertEquals(List.of("home 10.0.0.0/8", "home 2001:db8:1::/48", "office 10.1.2.0/24"), blocksOf(id));
        assertEquals(3L, route53.listCidrCollectionsPaginator(all -> { }).cidrCollections().stream()
                .filter(summary -> summary.id().equals(id)).findFirst().orElseThrow().version());

        AwsSdkErrors.assertAwsError("CidrCollectionInUseException", 400,
                () -> route53.deleteCidrCollection(request -> request.id(id)));
        change(id, null, blocks(DELETE, "home", "10.0.0.0/8", "2001:db8:1::/48"),
                blocks(DELETE, "office", "10.1.2.0/24"));
        assertEquals(List.of(), locationsOf(id));
        route53.deleteCidrCollection(request -> request.id(id));
    }

    @Test
    void listsComeInPagesAndByLocation() {
        String id = create("paged", "paged").id();
        change(id, null, blocks(PUT, "a", "10.1.0.0/16", "10.2.0.0/16"), blocks(PUT, "b", "10.3.0.0/16"));
        assertEquals(List.of("10.1.0.0/16", "10.2.0.0/16"), route53.listCidrBlocks(request -> request
                .collectionId(id).locationName("a")).cidrBlocks().stream().map(block -> block.cidrBlock()).toList());
        List<String> paged = new ArrayList<>();
        route53.listCidrBlocksPaginator(request -> request.collectionId(id).maxResults("1"))
                .forEach(page -> paged.add(page.cidrBlocks().getFirst().cidrBlock()));
        assertEquals(List.of("10.1.0.0/16", "10.2.0.0/16", "10.3.0.0/16"), paged);
        assertEquals(List.of(), route53.listCidrBlocks(request -> request.collectionId(id).locationName("c"))
                .cidrBlocks());
        AwsSdkErrors.assertAwsError("InvalidInput", 400,
                () -> route53.listCidrBlocks(request -> request.collectionId(id).nextToken("no token")));
        AwsSdkErrors.assertAwsError("NoSuchCidrCollectionException", 404,
                () -> route53.listCidrBlocks(request -> request.collectionId(MISSING)));
        AwsSdkErrors.assertAwsError("NoSuchCidrCollectionException", 404,
                () -> route53.listCidrLocations(request -> request.collectionId(MISSING)));
        AwsSdkErrors.assertAwsError("NoSuchCidrCollectionException", 404,
                () -> change(MISSING, null, blocks(PUT, "a", "10.1.0.0/16")));
        change(id, null, blocks(DELETE, "a", "10.1.0.0/16", "10.2.0.0/16"), blocks(DELETE, "b", "10.3.0.0/16"));
        route53.deleteCidrCollection(request -> request.id(id));
    }

    @Test
    void anAccountHasFiveCollectionsOfAThousandBlocks() {
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), LIMITED, Region.US_EAST_1)) {
            List<String> made = IntStream.range(0, 5).mapToObj(number -> client.createCidrCollection(request ->
                    request.name("limited-" + number).callerReference("limited")).collection().id()).toList();
            AwsSdkErrors.assertAwsError("LimitsExceeded", 400, () -> client.createCidrCollection(request ->
                    request.name("limited-5").callerReference("limited")));
            String[] thousand = IntStream.range(0, 1000).mapToObj(number -> "10." + number / 256 + "." + number % 256
                    + ".0/24").toArray(String[]::new);
            String id = made.getFirst();
            client.changeCidrCollection(request -> request.id(id).changes(blocks(PUT, "many", thousand)));
            AwsSdkErrors.assertAwsError("LimitsExceeded", 400, () -> client.changeCidrCollection(request ->
                    request.id(id).changes(blocks(PUT, "many", "192.0.2.0/24"))));
            client.changeCidrCollection(request -> request.id(id).changes(blocks(DELETE, "many", thousand)));
            made.forEach(each -> client.deleteCidrCollection(request -> request.id(each)));
        }
    }

    @Test
    void theClientsAddressChoosesTheRecord() {
        String collection = create("routed", "routed").id();
        change(collection, null, blocks(PUT, "office", "10.1.2.0/24", "2001:db8:1::/48"),
                blocks(PUT, "company", "10.0.0.0/8"));
        String name = "answer-" + UUID.randomUUID() + ".example.";
        String zone = zone(name);
        List<ResourceRecordSet> records = List.of(located(name, collection, "office", "192.0.2.1"),
                located(name, collection, "company", "192.0.2.2"), located(name, collection, "*", "192.0.2.3"));
        change(zone, ChangeAction.CREATE, records);

        assertEquals(List.of("192.0.2.1"), answer(zone, name, null, "10.1.2.77", null));
        // A client known by 16 bits of its address may be outside of a block of 24.
        assertEquals(List.of("192.0.2.2"), answer(zone, name, null, "10.1.2.77", "16"));
        assertEquals(List.of("192.0.2.2"), answer(zone, name, null, "10.9.9.9", null));
        assertEquals(List.of("192.0.2.3"), answer(zone, name, null, "10.1.2.77", "7"));
        assertEquals(List.of("192.0.2.3"), answer(zone, name, null, "198.51.100.1", null));
        assertEquals(List.of("192.0.2.1"), answer(zone, name, null, "2001:db8:1::5", null));
        assertEquals(List.of("192.0.2.3"), answer(zone, name, null, "2001:db8:2::5", null));
        // Without a client subnet the resolver stands for the client.
        assertEquals(List.of("192.0.2.1"), answer(zone, name, "10.1.2.9", null, null));
        assertEquals(List.of("192.0.2.2"), answer(zone, name, "10.1.2.9", "10.9.9.9", null));
        assertEquals(List.of("192.0.2.3"), answer(zone, name, null, null, null));

        change(collection, null, blocks(DELETE, "office", "10.1.2.0/24", "2001:db8:1::/48"),
                blocks(DELETE, "company", "10.0.0.0/8"));
        assertEquals(List.of("192.0.2.3"), answer(zone, name, null, "10.1.2.77", null));
        AwsSdkErrors.assertAwsError("CidrCollectionInUseException", 400,
                () -> route53.deleteCidrCollection(request -> request.id(collection)));
        change(zone, ChangeAction.DELETE, records);
        route53.deleteCidrCollection(request -> request.id(collection));
        route53.deleteHostedZone(request -> request.id(zone));
    }

    @Test
    void theRecordsOfANameShareACollectionAndArePublic() {
        String name = "group-" + UUID.randomUUID() + ".example.";
        String zone = zone(name);
        String one = create("group-one", "group").id();
        String two = create("group-two", "group").id();
        List<ResourceRecordSet> first = List.of(located(name, one, "*", "192.0.2.1"));
        change(zone, ChangeAction.CREATE, first);
        List<ResourceRecordSet> other = List.of(located(name, two, "*", "192.0.2.2").toBuilder()
                .setIdentifier("in two").build());
        AwsSdkErrors.assertAwsError("InvalidChangeBatch", 400, () -> change(zone, ChangeAction.CREATE, other));
        AwsSdkErrors.assertAwsError("InvalidChangeBatch", 400, () -> change(zone, ChangeAction.UPSERT, other));
        // One batch may take the whole group to another collection.
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zone).changeBatch(batch -> batch.changes(
                changeOf(ChangeAction.CREATE, other.getFirst()), changeOf(ChangeAction.DELETE, first.getFirst()))));
        change(zone, ChangeAction.DELETE, other);
        route53.deleteHostedZone(request -> request.id(zone));

        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            String vpc = ec2.createVpc(request -> request.cidrBlock("10.233.0.0/16")).vpc().vpcId();
            String closed = route53.createHostedZone(request -> request.name("private." + name)
                    .callerReference(UUID.randomUUID().toString())
                    .vpc(network -> network.vpcId(vpc).vpcRegion("us-east-1"))).hostedZone().id();
            AwsSdkErrors.assertAwsError("InvalidChangeBatch", 400, () -> change(closed, ChangeAction.CREATE,
                    List.of(located("private." + name, one, "*", "192.0.2.1"))));
            route53.deleteHostedZone(request -> request.id(closed));
            ec2.deleteVpc(request -> request.vpcId(vpc));
        }
        route53.deleteCidrCollection(request -> request.id(one));
        route53.deleteCidrCollection(request -> request.id(two));
    }

    private CidrCollection create(String name, String reference) {
        return route53.createCidrCollection(request -> request.name(name).callerReference(reference)).collection();
    }

    private void change(String collection, Long version, CidrCollectionChange... changes) {
        route53.changeCidrCollection(request -> request.id(collection).collectionVersion(version).changes(changes));
    }

    private static CidrCollectionChange blocks(String action, String location, String... blocks) {
        return CidrCollectionChange.builder().action(action).locationName(location).cidrList(blocks).build();
    }

    private List<String> blocksOf(String collection) {
        return route53.listCidrBlocks(request -> request.collectionId(collection)).cidrBlocks().stream()
                .map(block -> block.locationName() + " " + block.cidrBlock()).toList();
    }

    private List<String> locationsOf(String collection) {
        return route53.listCidrLocations(request -> request.collectionId(collection)).cidrLocations().stream()
                .map(LocationSummary::locationName).toList();
    }

    private String zone(String name) {
        return route53.createHostedZone(request -> request.name(name).callerReference(UUID.randomUUID().toString()))
                .hostedZone().id();
    }

    private static ResourceRecordSet located(String name, String collection, String location, String value) {
        return ResourceRecordSet.builder().name("www." + name).type("A").ttl(60L).setIdentifier("in " + location)
                .cidrRoutingConfig(routing -> routing.collectionId(collection).locationName(location))
                .resourceRecords(record -> record.value(value)).build();
    }

    private void change(String zone, ChangeAction action, List<ResourceRecordSet> records) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(zone).changeBatch(batch -> batch.changes(
                records.stream().map(record -> changeOf(action, record)).toList())));
    }

    private static Change changeOf(ChangeAction action, ResourceRecordSet record) {
        return Change.builder().action(action).resourceRecordSet(record).build();
    }

    private List<String> answer(String zone, String name, String resolver, String subnet, String mask) {
        TestDnsAnswerResponse answer = route53.testDNSAnswer(request -> request.hostedZoneId(zone)
                .recordName("www." + name).recordType("A").resolverIP(resolver).edns0ClientSubnetIP(subnet)
                .edns0ClientSubnetMask(mask));
        assertEquals("NOERROR", answer.responseCode());
        return answer.recordData();
    }
}
