package io.floci.aws.services.ram;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ram.model.ResourceShare;
import io.floci.aws.services.ram.model.ResourceShareInvitation;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resource shares and invitations saved before stores kept accounts apart sit under bare keys. A share goes to the
 * account its ARN names, which owns it, and an invitation to the account it was sent to, which holds it, not to the
 * sender whose account its ARN names. The setting of sharing with the organization names no account and is the
 * default account's.
 */
class RamLegacyOwnerTest extends LegacyOwnerContract {

    private static final String SETTINGS = "ram-settings.json";
    private static final String SHARE_ARN = arn(OWNER, "resource-share/legacy");
    private static final String INVITATION_ARN = arn(OTHER, "resource-share-invitation/legacy");

    private RamService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("ram-resource-shares.json", SHARE_ARN, "ram", "resource-share/legacy",
                        RamLegacyOwnerTest::share),
                Saved.byAccountId("ram-resource-share-invitations.json", INVITATION_ARN,
                        RamLegacyOwnerTest::invitation));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of(SETTINGS);
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new RamService(stores);
        service.initializeStorage();
    }

    @Test
    void theOwnerOfALegacyShareAndTheReceiverOfALegacyInvitationReachThemAfterTheStart() {
        saveFor(OWNER);

        start();

        assertAll(
                () -> assertTrue(service.reachedInItsAccount(SHARE_ARN, OWNER)),
                () -> assertTrue(service.reachedInItsAccount(INVITATION_ARN, OWNER)),
                () -> assertFalse(service.reachedInItsAccount(INVITATION_ARN, OTHER),
                        "the sender whose account the invitation's ARN names does not hold it"));
    }

    @Test
    void aLegacyInvitationIsHeldByItsReceiverAndNotByTheSenderItsArnNames() {
        saveFor(OWNER);

        start();

        boolean[] held = new boolean[2];
        as(OWNER, () -> held[0] = service.heldRecord(INVITATION_ARN).isPresent());
        as(OTHER, () -> held[1] = service.heldRecord(INVITATION_ARN).isPresent());
        assertAll(
                () -> assertTrue(held[0]),
                () -> assertFalse(held[1]));
    }

    @Test
    void theSettingOfSharingWithTheOrganizationSavedBeforeAccountsIsTheDefaultAccountsAlone() {
        raw(SETTINGS).put("sharing-with-organization-enabled", true);

        start();

        assertAll(
                () -> assertTrue(service.isSharingWithOrganizationEnabled(DEFAULT_ACCOUNT)),
                () -> assertFalse(service.isSharingWithOrganizationEnabled(OTHER)),
                () -> assertFalse(service.isSharingWithOrganizationEnabled(OWNER)));
    }

    private static String arn(String account, String resource) {
        return "arn:aws:ram:" + REGION + ":" + account + ":" + resource;
    }

    private static ResourceShare share(String arn) {
        return new ResourceShare(arn, "legacy", OWNER, List.of(), List.of(), false);
    }

    private static ResourceShareInvitation invitation(String receiver) {
        return new ResourceShareInvitation(INVITATION_ARN, arn(OTHER, "resource-share/sent"), "sent", OTHER, receiver,
                Instant.EPOCH, "PENDING");
    }
}
