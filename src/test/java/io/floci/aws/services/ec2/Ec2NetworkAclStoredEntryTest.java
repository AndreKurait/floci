package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** An entry that an earlier version of Floci stored under a number that is refused today. */
class Ec2NetworkAclStoredEntryTest {

    private static final String REGION = "us-east-1";

    private final Ec2Service service = mockModeService();

    @Test
    void anEntryOutsideTheRangeCanBeDeletedAndTheLastRuleCannot() {
        String vpc = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
        NetworkAcl acl = service.createNetworkAcl(REGION, vpc);
        String id = acl.getNetworkAclId();
        NetworkAclEntry stored = new NetworkAclEntry();
        stored.setRuleNumber(40000);
        stored.setProtocol("tcp");
        stored.setRuleAction("allow");
        stored.setCidrBlock("0.0.0.0/0");
        List<NetworkAclEntry> entries = new ArrayList<>(acl.getEntries());
        entries.add(stored);
        acl.setEntries(entries);

        service.deleteNetworkAclEntry(REGION, id, 40000, false);

        assertEquals(List.of(32767, 32767), numbers(id));
        for (int number : new int[] {32767, 40000}) {
            AwsException refusal = assertThrows(AwsException.class,
                    () -> service.deleteNetworkAclEntry(REGION, id, number, false));
            assertEquals("InvalidParameterValue", refusal.getErrorCode());
        }
        assertEquals(List.of(32767, 32767), numbers(id));
    }

    @Test
    void anEntryIsPutBackAsItWas() {
        String vpc = service.createVpc(REGION, "10.71.0.0/16", false).getVpcId();
        String id = service.createNetworkAcl(REGION, vpc).getNetworkAclId();
        service.createNetworkAclEntry(REGION, id, 100, "6", "allow", false, "0.0.0.0/0", null, null, null, 443, 443,
                false);

        service.restoreNetworkAclEntry(REGION, id, 100, "tcp", "deny", false, "10.71.1.0/24", null, null, null, null,
                null);

        assertEquals(List.of(100, 32767, 32767), numbers(id).stream().sorted().toList());
        NetworkAclEntry entry = service.describeNetworkAcls(REGION, List.of(id), List.of()).getFirst().getEntries()
                .stream().filter(each -> each.getRuleNumber() == 100).findFirst().orElseThrow();
        assertEquals("tcp deny 10.71.1.0/24", String.join(" ", entry.getProtocol(), entry.getRuleAction(),
                entry.getCidrBlock()));
        assertNull(entry.getPortRangeFrom());
    }

    @Test
    void anEntryThatIsGoneIsNotMadeAgain() {
        String vpc = service.createVpc(REGION, "10.72.0.0/16", false).getVpcId();
        String id = service.createNetworkAcl(REGION, vpc).getNetworkAclId();

        AwsException refusal = assertThrows(AwsException.class, () -> service.restoreNetworkAclEntry(REGION, id, 100,
                "6", "deny", false, "10.72.1.0/24", null, null, null, 22, 22));

        assertEquals("InvalidNetworkAclEntry.NotFound", refusal.getErrorCode());
        assertEquals(List.of(32767, 32767), numbers(id));
    }

    private List<Integer> numbers(String id) {
        return service.describeNetworkAcls(REGION, List.of(id), List.of()).getFirst().getEntries().stream()
                .map(NetworkAclEntry::getRuleNumber).toList();
    }
}
