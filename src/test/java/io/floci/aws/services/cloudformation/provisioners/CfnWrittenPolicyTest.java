package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static StackResource claiming(String logicalId, String status) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setStatus(status);
        resource.setAttributes(new HashMap<>());
        CfnWrittenPolicy.claim(resource.getAttributes(), List.of("queue:q"), "{}");
        return resource;
    }
}
