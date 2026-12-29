package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which resources of a stack may claim what a policy resource is about to take off. */
class CfnWrittenPolicyTest {

    @Test
    void aCopyOfTheResourceIsNotItsOwnPeer() {
        StackResource resource = claiming("Policy", "DELETE_IN_PROGRESS");
        StackResource copy = claiming("Policy", "UPDATE_COMPLETE");
        StackResource other = claiming("Other", "CREATE_COMPLETE");

        List<StackResource> peers = CfnWrittenPolicy.claimingPeers(resource, List.of(copy, other));

        // Catches: comparing with identity, so that the copy the stack hands out counted as a peer and its claim
        // kept the policy the resource itself had written.
        assertEquals(List.of(other), peers);
    }

    @Test
    void aResourceThatWasDeletedOrKeptNoClaimsIsNotAPeer() {
        StackResource resource = claiming("Policy", "DELETE_IN_PROGRESS");
        StackResource deleted = claiming("Deleted", "DELETE_COMPLETE");
        StackResource unclaiming = new StackResource();
        unclaiming.setLogicalId("Unclaiming");
        unclaiming.setStatus("CREATE_COMPLETE");
        unclaiming.setAttributes(new HashMap<>());
        StackResource withoutAttributes = new StackResource();
        withoutAttributes.setLogicalId("Bare");

        assertEquals(List.of(), CfnWrittenPolicy.claimingPeers(resource,
                List.of(deleted, unclaiming, withoutAttributes)));
    }

    @Test
    void anInlinePolicyHasOneKeyWhicheverResourceTypePutIt() {
        assertEquals("iam:Role:web:app", CfnWrittenPolicy.inlinePolicyKey("Role", "web", "app"));

        Map<String, String> attributes = new HashMap<>();
        CfnWrittenPolicy.claim(attributes, List.of(CfnWrittenPolicy.inlinePolicyKey("Group", "devs", "app")), "{}");

        assertEquals(CfnWrittenPolicy.digest("{}") + "\tiam:Group:devs:app",
                attributes.get(CfnWrittenPolicy.CLAIMS_ATTR));
    }

    // Catches: a stack's delete that ends well although a target keeps the policy, as a resource that stays with it has
    // another one for it, and one that fails although what is left on the targets goes with the other resources.
    @Test
    void aPolicyGoesWithThePeersOnlyWhereEachSharedTargetIsThatOfOneThatGoes() {
        StackResource resource = claiming("Policy", "UPDATE_COMPLETE", "queue:a", "queue:b", "queue:own");
        StackResource first = claiming("First", "UPDATE_COMPLETE", "queue:a");
        StackResource second = claiming("Second", "UPDATE_COMPLETE", "queue:b", "queue:c");

        assertTrue(CfnWrittenPolicy.goesWithPeers(resource, List.of(first, second), peer -> true));
        assertTrue(CfnWrittenPolicy.goesWithPeers(resource, List.of(first), peer -> true));
        assertFalse(CfnWrittenPolicy.goesWithPeers(resource, List.of(first, second), peer -> peer == first));
        assertFalse(CfnWrittenPolicy.goesWithPeers(resource,
                List.of(claiming("Elsewhere", "UPDATE_COMPLETE", "queue:c")), peer -> true));
    }

    private static StackResource claiming(String logicalId, String status) {
        return claiming(logicalId, status, "queue:q");
    }

    private static StackResource claiming(String logicalId, String status, String... keys) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setStatus(status);
        resource.setAttributes(new HashMap<>());
        CfnWrittenPolicy.claim(resource.getAttributes(), List.of(keys), "{}");
        return resource;
    }
}
