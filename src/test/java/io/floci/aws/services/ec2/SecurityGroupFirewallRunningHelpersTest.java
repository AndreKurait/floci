package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

/**
 * A pass learns which namespaces run without waiting for any of them: Docker locks a container while it waits for its
 * turn to join or leave a network, and an inspection waits for that lock.
 */
class SecurityGroupFirewallRunningHelpersTest extends SecurityGroupFirewallPeerFixture {

    @Test
    void aPassAsksForAllHelpersInOneCallAndInspectsNone() {
        SecurityGroupFirewallManager manager = readyPeers(6);
        List<Set<String>> asked = new ArrayList<>();
        beforeList = helpers -> asked.add(Set.copyOf(helpers));
        beforeInspect = helper -> {
            throw new AssertionError(helper + " waits for its turn at Docker, and the pass with it");
        };

        manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of());

        assertEquals(List.of(Set.of(helper(0), helper(1), helper(2), helper(3), helper(4), helper(5))), asked);
    }

    @Test
    void anUnrelatedRefreshRetiresAStoppedPeer() {
        SecurityGroupFirewallManager manager = readyPeers(6);
        stoppedHelpers.add(helper(5));

        manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of());

        assertFinal(5);
        assertTrue(violations.isEmpty(), () -> String.join("\n", violations));
    }

    @Test
    void withoutAnAnswerNothingIsRetired() {
        SecurityGroupFirewallManager manager = readyPeers(2);
        Map<String, String> original = new LinkedHashMap<>(installed);
        stoppedHelpers.add(helper(0));
        beforeList = helpers -> {
            throw new IllegalStateException("Docker did not answer");
        };

        assertThrows(IllegalStateException.class,
                () -> manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of()));

        assertEquals(original, installed);
        beforeList = helpers -> {};
        stoppedHelpers.remove(helper(0));
        manager.reconcileAll();
        assertFinal(2);
    }

    @Test
    void aSharedHelperIsAskedForOnceAndRetiresEveryOwnedOrigin() {
        SecurityGroupFirewallManager manager = spy(manager());
        doNothing().when(manager).admit(anyString(), anyBoolean());
        SecurityGroupNftCompiler.Endpoint first = endpoint(0);
        SecurityGroupNftCompiler.Endpoint second = endpoint(1);
        manager.register(first, helper(0), Map.of());
        manager.register(second, helper(0), Map.of());
        assertTrue(manager.vpcForClient(first.transportAddress()).isPresent());
        assertTrue(manager.vpcForClient(second.transportAddress()).isPresent());
        List<Collection<String>> asked = new ArrayList<>();
        beforeList = asked::add;
        stoppedHelpers.add(helper(0));

        manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of());

        assertEquals(List.of(List.of(helper(0))), asked);
        assertTrue(manager.vpcForClient(first.transportAddress()).isEmpty());
        assertTrue(manager.vpcForClient(second.transportAddress()).isEmpty());
        manager.refreshPolicies("222222222222", "us-east-1", Map.of(), Map.of());
        assertEquals(1, asked.size(), "neither retired endpoint remains to be asked for");
    }

    private SecurityGroupFirewallManager readyPeers(int count) {
        SecurityGroupFirewallManager manager = manager();
        for (int index = 0; index < count; index++) {
            manager.register(endpoint(index), helper(index), Map.of());
        }
        assertFinal(count);
        return manager;
    }
}
