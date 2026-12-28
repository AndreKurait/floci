package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.CollectionSummary;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::Route53::CidrCollection}, with the records that answer for its locations. */
@QuarkusTest
class CloudFormationRoute53CidrCollectionIntegrationTest {

    private static final String ACCOUNT = "555566668159";
    private static final String NAME = "cfn-cidr-collection";
    private static final String BEFORE = """
            {"LocationName": "office", "CidrList": ["10.1.2.0/24", "10.0.0.0/8"]},
            {"LocationName": "home", "CidrList": ["192.0.2.0/24"]}""";
    private static final String AFTER = """
            {"LocationName": "office", "CidrList": ["10.1.2.0/24", "192.0.2.0/24"]},
            {"LocationName": "new", "CidrList": ["2001:db8::/32"]}""";

    @Test
    void theCollectionHasTheLocationsOfTheTemplate() {
        try (CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            List<String> before = List.of("home 192.0.2.0/24", "office 10.0.0.0/8", "office 10.1.2.0/24");
            List<String> after = List.of("new 2001:db8::/32", "office 10.1.2.0/24", "office 192.0.2.0/24");
            Stack created = CfnStackWaits.createStack(stacks, NAME, template("offices", BEFORE, ""),
                    "CREATE_COMPLETE");
            String id = output(created, "Id");
            assertEquals("arn:aws:route53:::cidrcollection/" + id, output(created, "Arn"));
            assertEquals(before, blocks(route53, id));
            assertEquals(List.of("198.51.100.1"), answer(route53, created, "10.1.2.7"));
            assertEquals(List.of("198.51.100.2"), answer(route53, created, "203.0.113.7"));

            CfnStackWaits.updateStack(stacks, NAME, template("offices", AFTER,
                    CfnStackWaits.failingResourceAfter("Collection")), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, blocks(route53, id));
            Stack updated = CfnStackWaits.updateStack(stacks, NAME, template("offices", AFTER, ""),
                    "UPDATE_COMPLETE");
            assertEquals(id, output(updated, "Id"));
            assertEquals(after, blocks(route53, id));

            // A block in two locations, and the name of another stack's collection.
            for (String[] refused : new String[][] {{"twice", BEFORE + ", "
                    + "{\"LocationName\": \"other\", \"CidrList\": [\"10.0.0.0/8\"]}", "10.0.0.0/8"},
                    {"offices", BEFORE, "already exists"}}) {
                String second = NAME + "-second";
                CfnStackWaits.createStack(stacks, second, template(refused[0], refused[1], ""),
                        "ROLLBACK_COMPLETE");
                assertThat(CfnStackWaits.failedResourceReason(second, auth(ACCOUNT, "cloudformation")),
                        containsString(refused[2]));
                CfnStackWaits.deleteStack(stacks, second);
            }
            assertEquals(List.of(id), collections(route53));

            // The records follow the new collection before the old one goes.
            Stack renamed = CfnStackWaits.updateStack(stacks, NAME, template("branches", AFTER, ""),
                    "UPDATE_COMPLETE");
            assertNotEquals(id, output(renamed, "Id"));
            assertEquals(List.of(output(renamed, "Id")), collections(route53));
            assertEquals(after, blocks(route53, output(renamed, "Id")));
            assertEquals(List.of("198.51.100.1"), answer(route53, renamed, "192.0.2.7"));

            CfnStackWaits.deleteStack(stacks, NAME);
            assertEquals(List.of(), collections(route53));
        }
    }

    /** The rollback writes the records first, to a location the collection gets back only after them. */
    @Test
    void recordsMovedToARenamedLocationRollBack() {
        String name = NAME + "-moved";
        try (CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            Stack created = CfnStackWaits.createStack(stacks, name, moved("office", ""), "CREATE_COMPLETE");
            List<String> before = List.of("one.cidr-stack.example. office", "www.cidr-stack.example. office");
            assertEquals(before, routes(route53, created));

            CfnStackWaits.updateStack(stacks, name, moved("branch", CfnStackWaits.failingResourceAfter("One")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, routes(route53, created));
            assertEquals(List.of("office 10.0.0.0/8"), blocks(route53, output(created, "Id")));

            CfnStackWaits.updateStack(stacks, name, moved("branch", ""), "UPDATE_COMPLETE");
            assertEquals(List.of("one.cidr-stack.example. branch", "www.cidr-stack.example. branch"),
                    routes(route53, created));
            CfnStackWaits.deleteStack(stacks, name);
        }
    }

    private static List<String> routes(Route53Client route53, Stack stack) {
        return route53.listResourceRecordSets(request -> request.hostedZoneId(output(stack, "Zone")))
                .resourceRecordSets().stream().filter(record -> record.cidrRoutingConfig() != null)
                .map(record -> record.name() + " " + record.cidrRoutingConfig().locationName()).toList();
    }

    /** A group's record and one of its own, both answering for {@code location}, the only one of the collection. */
    private static String moved(String location, String more) {
        return """
                {"Resources": {
                  "Collection": {"Type": "AWS::Route53::CidrCollection", "Properties": {
                    "Name": "moved", "Locations": [{"LocationName": "%1$s", "CidrList": ["10.0.0.0/8"]}]}},
                  "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "cidr-stack.example."}},
                  "Records": {"Type": "AWS::Route53::RecordSetGroup", "Properties": {
                    "HostedZoneId": {"Ref": "Zone"}, "RecordSets": [%2$s]}},
                  "One": {"Type": "AWS::Route53::RecordSet", "DependsOn": "Records", "Properties": {
                    "HostedZoneId": {"Ref": "Zone"}, "Name": "one.cidr-stack.example.", "Type": "A", "TTL": "60",
                    "SetIdentifier": "one", "ResourceRecords": ["198.51.100.3"],
                    "CidrRoutingConfig": {"CollectionId": {"Ref": "Collection"}, "LocationName": "%1$s"}}}%3$s},
                 "Outputs": {"Id": {"Value": {"Ref": "Collection"}}, "Zone": {"Value": {"Ref": "Zone"}}}}"""
                .formatted(location, record(location, "198.51.100.1"), more);
    }

    private static List<String> collections(Route53Client route53) {
        return route53.listCidrCollections(all -> { }).cidrCollections().stream().map(CollectionSummary::id).toList();
    }

    private static List<String> blocks(Route53Client route53, String id) {
        return route53.listCidrBlocks(request -> request.collectionId(id)).cidrBlocks().stream()
                .map(block -> block.locationName() + " " + block.cidrBlock()).toList();
    }

    private static List<String> answer(Route53Client route53, Stack stack, String client) {
        return route53.testDNSAnswer(request -> request.hostedZoneId(output(stack, "Zone"))
                .recordName("www.cidr-stack.example.").recordType("A").edns0ClientSubnetIP(client)).recordData();
    }

    private static String template(String name, String locations, String more) {
        return """
                {"Resources": {
                  "Collection": {"Type": "AWS::Route53::CidrCollection", "Properties": {
                    "Name": "%s", "Locations": [%s]}},
                  "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "cidr-stack.example."}},
                  "Records": {"Type": "AWS::Route53::RecordSetGroup", "Properties": {
                    "HostedZoneId": {"Ref": "Zone"}, "RecordSets": [%s, %s]}}%s},
                 "Outputs": {"Id": {"Value": {"Ref": "Collection"}}, "Zone": {"Value": {"Ref": "Zone"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Collection", "Arn"]}}}}"""
                .formatted(name, locations, record("office", "198.51.100.1"), record("*", "198.51.100.2"), more);
    }

    private static String record(String location, String value) {
        return """
                {"Name": "www.cidr-stack.example.", "Type": "A", "TTL": "60", "SetIdentifier": "in %s",
                 "ResourceRecords": ["%s"],
                 "CidrRoutingConfig": {"CollectionId": {"Ref": "Collection"}, "LocationName": "%s"}}"""
                .formatted(location, value, location);
    }
}
