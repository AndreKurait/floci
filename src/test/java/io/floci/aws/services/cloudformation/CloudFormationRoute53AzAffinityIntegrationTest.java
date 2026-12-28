package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.route53.Route53Client;

import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code AZAffinity} of an {@code AWS::Route53::RecordSet} and of the records of a group. */
@QuarkusTest
class CloudFormationRoute53AzAffinityIntegrationTest {

    private static final String ACCOUNT = "555566668160";
    private static final String NAME = "cfn-az-affinity";

    @Test
    void theRecordsAnswerForTheLocationsOfTheTemplate() {
        try (CloudFormationClient stacks =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            Set<String> before = Set.of("Region us-east-1", "Partition aws", "Global global");
            Stack created = CfnStackWaits.createStack(stacks, NAME, template("Region", "us-east-1", ""),
                    "CREATE_COMPLETE");
            assertEquals(before, locations(route53, created));

            CfnStackWaits.updateStack(stacks, NAME, template("AvailabilityZone", "use1-az1",
                    CfnStackWaits.failingResourceAfter("Near")), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, locations(route53, created));
            CfnStackWaits.updateStack(stacks, NAME, template("AvailabilityZone", "us-east-1a", ""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(NAME, auth(ACCOUNT, "cloudformation")),
                    containsString("'us-east-1a' is not the ID of a location of the type AvailabilityZone"));
            assertEquals(before, locations(route53, created));

            CfnStackWaits.updateStack(stacks, NAME, template("AvailabilityZone", "use1-az1", ""), "UPDATE_COMPLETE");
            assertEquals(Set.of("AvailabilityZone use1-az1", "Partition aws", "Global global"),
                    locations(route53, created));
            CfnStackWaits.deleteStack(stacks, NAME);
        }
    }

    private static Set<String> locations(Route53Client route53, Stack stack) {
        return route53.listResourceRecordSets(request -> request.hostedZoneId(output(stack, "Zone")))
                .resourceRecordSets().stream().filter(record -> record.azAffinity() != null)
                .map(record -> record.azAffinity().locationTypeAsString() + " " + record.azAffinity().locationId())
                .collect(Collectors.toSet());
    }

    private static String template(String type, String id, String more) {
        return """
                {"Resources": {
                  "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "near-stack.example."}},
                  "Near": {"Type": "AWS::Route53::RecordSet", "Properties": {"HostedZoneId": {"Ref": "Zone"}, %s}},
                  "Rest": {"Type": "AWS::Route53::RecordSetGroup", "Properties": {
                    "HostedZoneId": {"Ref": "Zone"}, "RecordSets": [{%s}, {%s}]}}%s},
                 "Outputs": {"Zone": {"Value": {"Ref": "Zone"}}}}"""
                .formatted(record("near", type, id), record("cloud", "Partition", "aws"),
                        record("all", "Global", "global"), more);
    }

    private static String record(String identifier, String type, String id) {
        return """
                "Name": "www.near-stack.example.", "Type": "A", "TTL": "60", "SetIdentifier": "%s",
                "ResourceRecords": ["198.51.100.1"],
                "AZAffinity": {"LocationType": "%s", "LocationId": "%s"}"""
                .formatted(identifier, type, id);
    }
}
