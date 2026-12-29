package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateNetworkAclEntryRequest;
import software.amazon.awssdk.services.ec2.model.RuleAction;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The answers of AWS that {@link NetworkAclEntryCheck} names; a refused call leaves the network ACL as it was. */
@QuarkusTest
class Ec2NetworkAclEntryCheckIntegrationTest {

    private static final List<String> NEW_ACL = List.of("out 32767 deny -1", "in 32767 deny -1");

    private Ec2Client ec2;
    private String vpc;
    private String acl;

    @BeforeEach
    void createAcl() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.95.0.0/16")).vpc().vpcId();
        acl = ec2.createNetworkAcl(request -> request.vpcId(vpc)).networkAcl().networkAclId();
    }

    @AfterEach
    void cleanup() {
        try (Ec2Client client = ec2) {
            client.deleteNetworkAcl(request -> request.networkAclId(acl));
            client.deleteVpc(request -> request.vpcId(vpc));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 32767, 32768, 40000})
    void aRuleNumberIsFrom1To32766(int number) {
        String message = "Value (" + number + ") for parameter ruleNumber is invalid. Rulenumber must be in range"
                + " 1..32766";
        refused("InvalidParameterValue", message, entry -> entry.ruleNumber(number));
        AwsSdkErrors.assertAwsError("InvalidParameterValue", 400, message, () -> ec2.deleteNetworkAclEntry(
                request -> request.networkAclId(acl).ruleNumber(number).egress(false)));
        assertEquals(NEW_ACL, entries());

        create(entry -> entry.ruleNumber(1));
        create(entry -> entry.ruleNumber(32766));
        assertEquals(List.of("out 32767 deny -1", "in 1 allow 6", "in 32766 allow 6", "in 32767 deny -1"), entries());
    }

    /** A security group rule takes the names. */
    @ParameterizedTest
    @ValueSource(strings = {"tcp", "icmp", "all", "256", "-2"})
    void aProtocolIsNamedByItsNumber(String protocol) {
        refused("InvalidParameterValue", "Invalid value '" + protocol + "' for IP protocol. Unknown protocol.",
                entry -> entry.protocol(protocol));
        assertEquals(NEW_ACL, entries());
    }

    @Test
    void anActionIsAllowOrDenyInAnyCase() {
        refused("InvalidParameterValue", "Value (reject) for parameter ruleAction is invalid. Not a valid action.",
                entry -> entry.ruleAction("reject"));
        assertEquals(NEW_ACL, entries());

        create(entry -> entry.ruleAction("Deny"));
        assertEquals(List.of("out 32767 deny -1", "in 100 deny 6", "in 32767 deny -1"), entries());
    }

    /** Refused before a rule number that is taken. */
    @ParameterizedTest
    @CsvSource({"6, , , from", "17, , 53, from", "6, 80, , to"})
    void tcpAndUdpNeedAPortRange(String protocol, Integer from, Integer to, String missing) {
        create(entry -> { });
        refused("MissingParameter", "The request must contain the parameter portRange." + missing,
                entry -> entry.protocol(protocol).portRange(range -> range.from(from).to(to)));
        assertEquals(List.of("out 32767 deny -1", "in 100 allow 6", "in 32767 deny -1"), entries());
    }

    @Test
    void anEntryHasOneWellFormedBlock() {
        refused("InvalidParameterCombination",
                "The parameter cidrBlock cannot be used with the parameter ipv6CidrBlock",
                entry -> entry.ipv6CidrBlock("::/0"));
        refused("InvalidParameterValue", "CIDR block 2001:db8::/129 is malformed",
                entry -> entry.cidrBlock(null).ipv6CidrBlock("2001:db8::/129"));
        refused("InvalidParameterValue", "CIDR block 10.0.0.0/33 is malformed",
                entry -> entry.cidrBlock("10.0.0.0/33"));
        refused("InvalidParameterValue", "CIDR block 10.0.0.0/8 is malformed",
                entry -> entry.cidrBlock(null).ipv6CidrBlock("10.0.0.0/8"));
        assertEquals(NEW_ACL, entries());

        create(entry -> entry.cidrBlock(null).ipv6CidrBlock("2001:db8::/32"));
    }

    @Test
    void anEntryThatIsNotThereIsNeitherReplacedNorDeleted() {
        create(entry -> { });
        AwsSdkErrors.assertAwsError("InvalidNetworkAclEntry.NotFound", 400,
                "no ingress entry with number 110 in network ACL " + acl, () -> ec2.replaceNetworkAclEntry(
                        request -> request.networkAclId(acl).ruleNumber(110).egress(false).protocol("6")
                                .ruleAction(RuleAction.DENY).cidrBlock("0.0.0.0/0")
                                .portRange(range -> range.from(22).to(22))));
        AwsSdkErrors.assertAwsError("InvalidNetworkAclEntry.NotFound", 400,
                "no egress entry with number 100 in network ACL " + acl, () -> ec2.deleteNetworkAclEntry(
                        request -> request.networkAclId(acl).ruleNumber(100).egress(true)));
        assertEquals(List.of("out 32767 deny -1", "in 100 allow 6", "in 32767 deny -1"), entries());

        ec2.replaceNetworkAclEntry(request -> request.networkAclId(acl).ruleNumber(100).egress(false).protocol("6")
                .ruleAction(RuleAction.DENY).cidrBlock("0.0.0.0/0").portRange(range -> range.from(22).to(22)));
        assertEquals(List.of("out 32767 deny -1", "in 100 deny 6", "in 32767 deny -1"), entries());
        ec2.deleteNetworkAclEntry(request -> request.networkAclId(acl).ruleNumber(100).egress(false));
        assertEquals(NEW_ACL, entries());
    }

    private void refused(String code, String message, Consumer<CreateNetworkAclEntryRequest.Builder> change) {
        AwsSdkErrors.assertAwsError(code, 400, message, () -> create(change));
    }

    /** Inbound rule 100 that allows TCP port 80, but for the change. */
    private void create(Consumer<CreateNetworkAclEntryRequest.Builder> change) {
        ec2.createNetworkAclEntry(request -> change.accept(request.networkAclId(acl).ruleNumber(100).egress(false)
                .protocol("6").ruleAction(RuleAction.ALLOW).cidrBlock("0.0.0.0/0")
                .portRange(range -> range.from(80).to(80))));
    }

    private List<String> entries() {
        return ec2.describeNetworkAcls(request -> request.networkAclIds(acl)).networkAcls().getFirst().entries()
                .stream().map(entry -> (entry.egress() ? "out " : "in ") + entry.ruleNumber() + " "
                        + entry.ruleActionAsString() + " " + entry.protocol()).toList();
    }
}
