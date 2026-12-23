package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A policy pass reads VPC routing's public instance addresses once per round, not once per endpoint.
 * VPC routing answers under the monitor it holds across its own Docker I/O, so a read per endpoint made
 * one security-group pass wait behind each routing reconciliation in turn, with the firewall monitor held.
 */
class SecurityGroupFirewallPublicAddressReadTest extends SecurityGroupFirewallPeerFixture {

    @Test
    @SuppressWarnings("unchecked")
    void aPolicyPassReadsPublicInstanceAddressesOncePerRound() {
        SecurityGroupFirewallManager manager = manager();
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        AtomicInteger reads = new AtomicInteger();
        when(routing.publicInstanceAddresses()).thenAnswer(ignored -> {
            reads.incrementAndGet();
            return Set.of();
        });
        Instance<VpcRoutingManager> reference = mock(Instance.class);
        when(reference.get()).thenReturn(routing);
        when(reference.isUnsatisfied()).thenReturn(false);
        manager.vpcRouting = reference;
        int count = 12;
        for (int index = 0; index < count; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        assertFinal(count);
        SecurityGroup revoked = endpoint(0).groups().getFirst();
        revoked.setIpPermissions(List.of());
        reads.set(0);
        installs.clear();

        manager.refreshPolicies("111111111111", "us-east-1", Map.of("sg-a", revoked), Map.of());

        assertEquals(count, installs.size(), "the rule change rewrites every member's policy");
        assertTrue(reads.get() <= 3, "public instance addresses are read once per round, not per endpoint: "
                + reads.get() + " reads for " + count + " endpoints");
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }
}
