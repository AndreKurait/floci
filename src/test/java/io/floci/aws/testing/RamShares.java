package io.floci.aws.testing;

import software.amazon.awssdk.services.ram.RamClient;

import java.util.UUID;

/** AWS RAM shares between the accounts of a {@code @QuarkusTest}. */
public final class RamShares {

    private RamShares() {
    }

    /** Shares {@code arn} with the account {@code consumer}, which accepts. */
    public static void share(RamClient ownerRam, RamClient consumerRam, String consumer, String arn) {
        String shareArn = ownerRam.createResourceShare(request -> request
                .name("accepted-" + UUID.randomUUID())
                .principals(consumer)
                .resourceArns(arn)
                .allowExternalPrincipals(true)).resourceShare().resourceShareArn();
        String invitationArn = consumerRam.getResourceShareInvitations(
                request -> request.resourceShareArns(shareArn)).resourceShareInvitations().getFirst()
                .resourceShareInvitationArn();
        consumerRam.acceptResourceShareInvitation(request -> request
                .resourceShareInvitationArn(invitationArn)
                .clientToken(UUID.randomUUID().toString()));
    }
}
