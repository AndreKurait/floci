package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The answers of AWS that {@link SecurityGroupNameCheck} names; a refused call makes no group. */
@QuarkusTest
class Ec2SecurityGroupNameCheckIntegrationTest {

    private static final String DESCRIPTION = "Name check";
    private static final String CHARACTERS = "characters from the following set:  a-zA-Z0-9. _-:/()#,@[]+=&;{}!$*";
    private static final String EVERY_CHARACTER = "aZ09. _-:/()#,@[]+=&;{}!$*";

    private String account;
    private Ec2Client ec2;
    private final List<String> vpcs = new ArrayList<>();

    @BeforeEach
    void createVpc() {
        account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpcs.add(ec2.createVpc(request -> request.cidrBlock("10.96.0.0/16")).vpc().vpcId());
    }

    @AfterEach
    void cleanup() {
        try (Ec2Client client = ec2) {
            for (String vpc : vpcs) {
                groups(vpc).stream().filter(group -> !"default".equals(group.groupName()))
                        .forEach(group -> client.deleteSecurityGroup(request -> request.groupId(group.groupId())));
                client.deleteVpc(request -> request.vpcId(vpc));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "Default", "DEFAULT"})
    void theNameOfTheDefaultGroupIsReserved(String name) {
        refused("Cannot use reserved security group name: " + name, name, DESCRIPTION);
    }

    /** It could be taken for the ID of another group. */
    @Test
    void aNameIsNotInTheFormOfAnId() {
        refused("Value (sg-web) for parameter GroupName is invalid. Group names may not be in the format sg-*.",
                "sg-web", DESCRIPTION);
        create("SG-web", DESCRIPTION);
        create("x-sg-web", DESCRIPTION);
        assertEquals(List.of("SG-web", "x-sg-web"), names());
    }

    /** The group's name begins with the stack's, which AWS's record of the refusal says nothing about. */
    @Test
    void aStackCalledAsAnIdNamesItsGroup() {
        String group = """
                {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": "%s", "GroupDescription": "%s"%s}}""";
        String egress = """
                , "SecurityGroupEgress": [{"IpProtocol": "-1", "CidrIp": "0.0.0.0/0", "Description": "out"}]""";
        String template = "{\"Resources\": {\"Web\": %s, \"Out\": %s%s}}";
        String vpc = vpcs.getFirst();
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cloudFormation, "sg-stack", template.formatted(
                    group.formatted(vpc, "first", ""), group.formatted(vpc, "first", egress), ""), "CREATE_COMPLETE");
            assertEquals(2, names().size());
            assertTrue(names().stream().allMatch(name -> name.startsWith("sg-stack-")), names().toString());

            CfnStackWaits.updateStack(cloudFormation, "sg-stack", template.formatted(
                    group.formatted(vpc, "second", ""), group.formatted(vpc, "first", egress), ""), "UPDATE_COMPLETE");
            List<String> updated = groups(vpc).stream().map(SecurityGroup::groupId).sorted().toList();
            assertTrue(groups(vpc).stream().anyMatch(made -> "second".equals(made.description())));

            CfnStackWaits.updateStack(cloudFormation, "sg-stack", template.formatted(
                    group.formatted(vpc, "third", ""), group.formatted(vpc, "first", egress),
                    CfnStackWaits.failingResourceAfter("Web")), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(updated, groups(vpc).stream().map(SecurityGroup::groupId).sorted().toList());

            CfnStackWaits.deleteStack(cloudFormation, "sg-stack");
        }
        assertEquals(List.of(), names());
    }

    @Test
    void aNameAndADescriptionHaveUpTo255Characters() {
        String longest = "n".repeat(255);
        refused("Value (" + longest + "n) for parameter GroupName is invalid. Length exceeds maximum of 255.",
                longest + "n", DESCRIPTION);
        refused("Invalid security group description. Valid descriptions are strings less than 256 " + CHARACTERS,
                "web", longest + "n");
        create(longest, longest);
        assertEquals(List.of(longest), names());
    }

    @Test
    void aNameAndADescriptionHaveTheCharactersThatAwsTakes() {
        refused("Value (café) for parameter GroupName is invalid. Character sets beyond ASCII are not supported.",
                "café", DESCRIPTION);
        refused("Value (café) for parameter GroupDescription is invalid. Character sets beyond ASCII are not"
                + " supported.", "web", "café");
        refused("Invalid security group name. Valid names are non-empty strings less than 256 " + CHARACTERS, "a<b",
                DESCRIPTION);
        refused("Invalid security group description. Valid descriptions are strings less than 256 " + CHARACTERS,
                "web", "a<b");
        create(EVERY_CHARACTER, EVERY_CHARACTER);
        assertEquals(List.of(EVERY_CHARACTER), names());
    }

    @Test
    void aNameThatDiffersOnlyInCaseIsTakenInItsVpc() {
        create("Web-Tier", DESCRIPTION);
        AwsSdkErrors.assertAwsError("InvalidGroup.Duplicate", 400, "The security group 'WEB-TIER' already exists for"
                + " VPC '" + vpcs.getFirst() + "'", () -> create("WEB-TIER", DESCRIPTION));
        assertEquals(List.of("Web-Tier"), names());

        vpcs.addFirst(ec2.createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId());
        create("WEB-TIER", DESCRIPTION);
        assertEquals(List.of("WEB-TIER"), names());
    }

    private void refused(String message, String name, String description) {
        AwsSdkErrors.assertAwsError("InvalidParameterValue", 400, message, () -> create(name, description));
        assertEquals(List.of(), names());
    }

    private void create(String name, String description) {
        ec2.createSecurityGroup(request -> request.vpcId(vpcs.getFirst()).groupName(name).description(description));
    }

    /** The names in the VPC but for the default group's. */
    private List<String> names() {
        return groups(vpcs.getFirst()).stream().map(SecurityGroup::groupName)
                .filter(name -> !"default".equals(name)).sorted().toList();
    }

    private List<SecurityGroup> groups(String vpc) {
        return ec2.describeSecurityGroups(request -> request.filters(filter -> filter.name("vpc-id").values(vpc)))
                .securityGroups();
    }
}
