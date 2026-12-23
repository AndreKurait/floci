package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.RequestScopes;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * The event bus an {@code EventBusName} names, in the account and Region its ARN gives, or the request's for a name.
 * The Amazon EventBridge User Guide ("Permissions for event buses in Amazon EventBridge") says the operations that take
 * a bus's name "also accept the event bus ARN. Use these parameters to reference cross-account or cross-Region event
 * buses through the APIs."
 *
 * @param callerAccountId the account the request is made from
 * @param requestRegion   the Region the request is made in
 */
record EventBusReference(String accountId, String region, String name, String callerAccountId, String requestRegion) {

    boolean inAnotherAccount() {
        return !accountId.equals(callerAccountId);
    }

    /** Whether the bus is not of the account and Region the request is made in. */
    boolean elsewhere() {
        return inAnotherAccount() || !Objects.equals(region, requestRegion);
    }

    /**
     * Runs {@code body} in the bus's account and Region, for a request already allowed there: what runs inside acts as
     * that account does. {@link EventBridgeService} refuses an ARN of another account or Region than those it is
     * called in, so a caller that decides nothing and does not enter the bus's account this way reaches no bus.
     */
    <T> T call(Supplier<T> body) {
        return elsewhere() ? RequestScopes.callAs(accountId, region, body) : body.get();
    }
}
