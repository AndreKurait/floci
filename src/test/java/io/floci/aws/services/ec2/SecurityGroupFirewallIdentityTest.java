package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.SecurityGroup;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A peer's security-group access follows its current identity: an account change, a retired
 * interface whose transport address is reused, a revoked rule or a changed IPv6 address never
 * leaves a peer accepting the old identity.
 */
class SecurityGroupFirewallIdentityTest extends SecurityGroupFirewallPeerFixture {

    /** Ingress accepts granted to a managed peer's transport address. */
    private static final Pattern PEER_INGRESS_ACCEPT = Pattern.compile(
            "add rule inet floci_sg ingress ip saddr (172\\.18\\.\\d+\\.\\d+) .*accept");

    @Test
    void replacementAccountWithdrawsOldPeerAccess() {
        SecurityGroupFirewallManager manager = manager();
        manager.register(endpoint(0), helper(0), Map.of());
        manager.register(endpoint(1), helper(1), Map.of());
        SecurityGroupNftCompiler.Endpoint old = endpoint(0);
        SecurityGroup group = old.groups().getFirst();
        group.setOwnerId("222222222222");
        SecurityGroupNftCompiler.Endpoint replacement = new SecurityGroupNftCompiler.Endpoint(
                "222222222222", old.region(), old.vpcId(), old.eniId(), old.logicalAddress(),
                old.transportAddress(), old.groupIds(), List.of(group));
        manager.register(replacement, helper(0), Map.of());
        // Another account's VPC never matches the group reference that admitted the old identity.
        // Address rules still apply across VPCs, so only the group-referenced ingress is checked.
        assertNoPeerIngressAccept(helper(0), endpoint(1).transportAddress());
        assertNoPeerIngressAccept(helper(1), replacement.transportAddress());
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void reusedTransportAddressDoesNotInheritRetiredGroupAccess() {
        SecurityGroupFirewallManager manager = manager();
        manager.register(endpoint(0), helper(0), Map.of());
        manager.register(endpoint(1), helper(1), Map.of());
        manager.unregister("eni-0");
        SecurityGroupNftCompiler.Endpoint old = endpoint(0);
        SecurityGroup group = old.groups().getFirst();
        group.setGroupId("sg-replacement");
        group.setIpPermissions(List.of());
        group.setIpPermissionsEgress(List.of());
        SecurityGroupNftCompiler.Endpoint replacement = new SecurityGroupNftCompiler.Endpoint(
                old.accountId(), old.region(), old.vpcId(), "eni-replacement", old.logicalAddress(),
                old.transportAddress(), Set.of(group.getGroupId()), List.of(group));
        // The retired helper is gone; a new one is given the same Docker transport address.
        String replacementHelper = replacementHelper("helper-replacement", old.transportAddress());
        manager.register(replacement, replacementHelper, Map.of());
        assertNoPeerAccept(replacementHelper, endpoint(1).transportAddress());
        assertFalse(installed.get(helper(1)).lines().anyMatch(line ->
                line.startsWith("add rule inet floci_sg ingress ip saddr " + replacement.transportAddress() + " ")
                        && line.endsWith(" accept")));
        assertTrue(installed.get(helper(1)).contains(" " + replacement.transportAddress() + " drop"));
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void groupRevocationReachesEveryStableEndpoint() {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < 6; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        SecurityGroup group = endpoint(0).groups().getFirst();
        group.setIpPermissions(List.of());
        group.setIpPermissionsEgress(List.of());
        manager.refreshPolicies("111111111111", "us-east-1", Map.of(group.getGroupId(), group), Map.of());
        for (int index = 0; index < 6; index++) {
            assertFalse(PEER_ACCEPT.matcher(installed.get(helper(index))).find());
        }
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void changedIpv6IdentityWithdrawsPeerAccessBeforeItIsReadmitted() {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < 2; index++) {
            SecurityGroupNftCompiler.Endpoint old = endpoint(index);
            SecurityGroupNftCompiler.Endpoint dualStack = new SecurityGroupNftCompiler.Endpoint(
                    old.accountId(), old.region(), old.vpcId(), old.eniId(), old.logicalAddress(),
                    List.of("fd01::" + (index + 1)), old.transportAddress(), "fd02::" + (index + 1),
                    old.groupIds(), old.groups());
            manager.register(dualStack, helper(index), Map.of());
        }
        installs.clear();

        manager.updateIpv6Addresses("eni-0", List.of("fd01::99"));

        assertTrue(installs.getFirst()[0].equals(helper(0)), "changed identity must enter serial admission first");
        assertFalse(installs.getFirst()[1].lines().anyMatch(line ->
                line.contains(" ip6 saddr fd02::2 ") && line.endsWith(" accept")),
                "changed identity cannot accept peers before they enforce its new identity");
        assertTrue(installed.get(helper(0)).lines().anyMatch(line ->
                line.contains(" ip6 saddr fd02::2 ") && line.endsWith(" accept")));
        assertTrue(installed.get(helper(1)).lines().anyMatch(line ->
                line.contains(" ip6 saddr fd02::1 ") && line.endsWith(" accept")));
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    private void assertNoPeerAccept(String helper, String address) {
        assertNoMatch(PEER_ACCEPT, helper, address);
    }

    private void assertNoPeerIngressAccept(String helper, String address) {
        assertNoMatch(PEER_INGRESS_ACCEPT, helper, address);
    }

    private void assertNoMatch(Pattern accept, String helper, String address) {
        Matcher matcher = accept.matcher(installed.get(helper));
        while (matcher.find()) {
            assertFalse(matcher.group(1).equals(address), helper + " retains access to " + address);
        }
    }
}
