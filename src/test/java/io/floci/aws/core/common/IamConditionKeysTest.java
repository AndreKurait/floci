package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamConditionKeysTest {

    @Test
    void currentAndPreviouslySupportedActionsKeepTheirStoredOwnerContext() {
        for (String action : new String[]{"AcceptDelegationRequest", "AssociateDelegationRequest",
                "CreateDelegationRequest", "GetDelegationRequest", "GetHumanReadableSummary",
                "RejectDelegationRequest", "SendDelegationToken", "UpdateDelegationRequest"}) {
            IamConditionKeys.Resource owner = IamConditionKeys.resources("iam:" + action)
                    .get("iam:DelegationRequestOwner");
            assertEquals("delegation-request", owner.type(), action);
            assertEquals("OwnerId", owner.member(), action);
            assertTrue(owner.arn().matcher("arn:aws:iam::222233334444:delegation-request/example").matches());
            assertTrue(owner.arn().matcher("arn:aws-us-gov:iam::222233334444:delegation-request/example").matches());
            assertFalse(owner.arn().matcher("arn:aws:iam::222233334444:role/example").matches());
        }
    }

    @Test
    void listStillReadsTheRequestOwnerAndUnrelatedActionsGetNoStoredOwner() {
        assertEquals("OwnerId", IamConditionKeys.members("iam:ListDelegationRequests")
                .get("iam:DelegationRequestOwner"));
        assertTrue(IamConditionKeys.resources("iam:ListDelegationRequests").isEmpty());
        assertTrue(IamConditionKeys.resources("iam:GetRole").isEmpty());
    }
}
