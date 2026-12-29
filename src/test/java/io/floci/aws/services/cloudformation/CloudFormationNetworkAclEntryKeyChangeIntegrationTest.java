package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NetworkAclEntry;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a changed {@code RuleNumber}, {@code Egress} or {@code NetworkAclId} of an
 * {@code AWS::EC2::NetworkAclEntry} leaves in the network ACLs: the entry is keyed by all three, so the update
 * writes a new entry and the old one has to go once the update commits, or the new one when it rolls back.
 */
@QuarkusTest
class CloudFormationNetworkAclEntryKeyChangeIntegrationTest {

    private static final int IMPLICIT_DENY = 32767;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-acl-entry-key");

    private static String template(String entries) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.83.0.0/16"}},
                  "Acl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
                  "OtherAcl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}}%s
                }}""".formatted(entries);
    }

    private static String entry(String logicalId, String acl, int ruleNumber, boolean egress, String action,
                                int port, String dependsOn) {
        String depends = dependsOn == null ? "" : ", \"DependsOn\": \"" + dependsOn + "\"";
        return """
                ,
                  "%s": {"Type": "AWS::EC2::NetworkAclEntry"%s, "Properties": {
                    "NetworkAclId": {"Ref": "%s"}, "RuleNumber": %d, "Egress": %b, "Protocol": 6,
                    "RuleAction": "%s", "CidrBlock": "0.0.0.0/0", "PortRange": {"From": %d, "To": %d}
                  }}""".formatted(logicalId, depends, acl, ruleNumber, egress, action, port, port);
    }

    /** The entries the stack's template wrote to the ACL named by {@code logicalId}, by rule number and direction. */
    private Map<String, NetworkAclEntry> entries(String logicalId) {
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        String aclId = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
        Map<String, NetworkAclEntry> found = new TreeMap<>();
        ec2.describeNetworkAcls(request -> request.networkAclIds(aclId)).networkAcls().getFirst().entries().stream()
                .filter(candidate -> candidate.ruleNumber() != IMPLICIT_DENY)
                .forEach(candidate -> found.put(key(candidate.ruleNumber(), candidate.egress()), candidate));
        return found;
    }

    private static String key(int ruleNumber, boolean egress) {
        return ruleNumber + (egress ? "/egress" : "/ingress");
    }

    private static void assertEntry(NetworkAclEntry entry, String action, int port) {
        assertNotNull(entry);
        assertEquals(action, entry.ruleActionAsString());
        assertEquals(port, entry.portRange().from());
        assertEquals(port, entry.portRange().to());
    }

    @ParameterizedTest
    @CsvSource({
            "Acl, 100, false, Acl, 110, false",
            "Acl, 100, false, Acl, 100, true",
            "Acl, 100, false, OtherAcl, 100, false"})
    void aCommittedKeyChangeDeletesTheOldEntry(String beforeAcl, int beforeRule, boolean beforeEgress,
                                               String afterAcl, int afterRule, boolean afterEgress) {
        stack.create(template(entry("Entry", beforeAcl, beforeRule, beforeEgress, "allow", 22, null)));

        stack.update(template(entry("Entry", afterAcl, afterRule, afterEgress, "deny", 443, null)),
                "UPDATE_COMPLETE");

        // Catches: a changed RuleNumber, Egress or NetworkAclId left the old entry in its ACL, so the rule the
        // template no longer has (here an allow of port 22 from anywhere) kept letting traffic through.
        assertNull(entries(beforeAcl).get(key(beforeRule, beforeEgress)), "the old entry is still in " + beforeAcl);
        assertEntry(entries(afterAcl).get(key(afterRule, afterEgress)), "deny", 443);
    }

    @ParameterizedTest
    @CsvSource({
            "Acl, 100, false, Acl, 110, false",
            "Acl, 100, false, Acl, 100, true",
            "Acl, 100, false, OtherAcl, 100, false"})
    void aRolledBackKeyChangeKeepsTheOldEntryAndDeletesTheNew(String beforeAcl, int beforeRule,
                                                              boolean beforeEgress, String afterAcl, int afterRule,
                                                              boolean afterEgress) {
        stack.create(template(entry("Entry", beforeAcl, beforeRule, beforeEgress, "allow", 22, null)));

        stack.update(template(entry("Entry", afterAcl, afterRule, afterEgress, "deny", 443, null)
                + CfnStackWaits.failingResourceAfter("Entry")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rolled back key change left the entry it wrote under the new key, so a rule the stack never
        // committed (here a deny of port 443, or the same entry on another ACL) stayed in force.
        assertEntry(entries(beforeAcl).get(key(beforeRule, beforeEgress)), "allow", 22);
        assertNull(entries(afterAcl).get(key(afterRule, afterEgress)),
                "the entry the failed update wrote is still in " + afterAcl);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void renumberingOntoANumberAnotherEntryHoldsFailsTheUpdateAndKeepsBothEntries(boolean entryAFirst) {
        stack.create(template(entry("EntryA", "Acl", 100, false, "deny", 22, null)
                + entry("EntryB", "Acl", 110, false, "allow", 443, null)));

        stack.update(template(shifted(entryAFirst)), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: an entry that moved onto the number another entry still held replaced it, and the cleanup of
        // that number then deleted the entry just written there, so the deny of port 22 the template asked for
        // was gone and the ACL allowed that traffic. AWS refuses the number, as CreateNetworkAclEntry does.
        assertRefused("EntryA", "UPDATE_FAILED");
        Map<String, NetworkAclEntry> found = entries("Acl");
        assertEquals("[100/ingress, 110/ingress]", found.keySet().toString());
        assertEntry(found.get("100/ingress"), "deny", 22);
        assertEntry(found.get("110/ingress"), "allow", 443);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEntryAddedOnTheNumberAnotherLeavesFailsTheUpdateAndKeepsTheEntryThatHeldIt(boolean entryAFirst) {
        stack.create(template(entry("EntryA", "Acl", 100, false, "deny", 22, null)));

        stack.update(template(entry("EntryA", "Acl", 110, false, "deny", 22, entryAFirst ? null : "EntryC")
                + entry("EntryC", "Acl", 100, false, "allow", 443, entryAFirst ? "EntryA" : null)),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a new entry written onto the number another entry leaves replaced the entry there, and the
        // cleanup of that number after the update then deleted the new one, so the update reported
        // UPDATE_COMPLETE with the allow of port 443 it asked for missing. The number is taken until the old
        // entry is cleaned up, and AWS refuses it.
        assertRefused("EntryC", "CREATE_FAILED");
        Map<String, NetworkAclEntry> found = entries("Acl");
        assertEquals("[100/ingress]", found.keySet().toString());
        assertEntry(found.get("100/ingress"), "deny", 22);
    }

    @Test
    void aNewLogicalIdForAnEntryThatKeepsItsKeyFailsTheUpdateAndKeepsTheEntry() {
        stack.create(template(entry("EntryOld", "Acl", 100, false, "deny", 22, null)));

        stack.update(template(entry("EntryNew", "Acl", 100, false, "allow", 443, null)), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: the entry of a new logical ID overwrote the old one on the same key, and removing the old
        // resource afterwards deleted it, leaving the ACL with no rule on that number.
        assertRefused("EntryNew", "CREATE_FAILED");
        Map<String, NetworkAclEntry> found = entries("Acl");
        assertEquals("[100/ingress]", found.keySet().toString());
        assertEntry(found.get("100/ingress"), "deny", 22);
    }

    /** An update replaces the entry, which AWS refuses where there is none. The stack's deletion has nothing to do. */
    @Test
    void anEntryDeletedOutsideTheStackIsNotUpdated() {
        stack.create(template(entry("Entry", "Acl", 100, false, "deny", 22, null)));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        String aclId = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Acl")).stackResourceDetail().physicalResourceId();
        stack.client(Ec2Client.builder()).deleteNetworkAclEntry(request -> request.networkAclId(aclId).ruleNumber(100)
                .egress(false));

        stack.update(template(entry("Entry", "Acl", 100, false, "allow", 443, null)), "UPDATE_ROLLBACK_FAILED");

        assertEquals("[]", entries("Acl").keySet().toString());
        String refusal = cfn.describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> "Entry".equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse("no UPDATE_FAILED event");
        assertTrue(refusal.contains("no ingress entry with number 100 in network ACL " + aclId), refusal);
    }

    /** The stack failed {@code logicalId} with the number already taken, as CreateNetworkAclEntry answers. */
    private void assertRefused(String logicalId, String status) {
        String refusal = stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst()
                .orElse("no " + status + " event for " + logicalId);
        assertTrue(refusal.contains("already exists"), refusal);
    }

    /** Entry A moves from rule 100 to 110, onto the number entry B leaves for 120; one provisions before the other. */
    private static String shifted(boolean entryAFirst) {
        return entry("EntryA", "Acl", 110, false, "deny", 22, entryAFirst ? null : "EntryB")
                + entry("EntryB", "Acl", 120, false, "allow", 443, entryAFirst ? "EntryA" : null);
    }
}
