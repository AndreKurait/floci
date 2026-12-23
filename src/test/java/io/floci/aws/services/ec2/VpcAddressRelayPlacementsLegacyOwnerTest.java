package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Placements of address relays saved before stores kept accounts apart sit under bare keys. Each one goes to the
 * account its relay names, and a relay that names none, or a malformed one, goes to the default account.
 */
class VpcAddressRelayPlacementsLegacyOwnerTest extends LegacyOwnerContract {

    private static final String FILE = "relay-placements.json";

    private VpcAddressRelays.Placements placements;

    private static VpcAddressRelays.Placement placement(String id, String account) {
        return new VpcAddressRelays.Placement(new VpcAddressRelays.Relay(id, account, REGION, "vpc-1", "subnet-1",
                5432, "host.docker.internal", 7001, "endpoint " + id), "10.0.1.20");
    }

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byAccountId(FILE, "owned", account -> placement("owned", account)));
    }

    @Override
    protected void start(StorageFactory stores) {
        placements = VpcAddressRelays.Placements.stored(stores.create("ec2", FILE,
                new TypeReference<Map<String, VpcAddressRelays.Placement>>() {}));
    }

    @Test
    void everyPlacementIsStillFoundAfterTheMove() {
        VpcAddressRelays.Placement owned = placement("owned", OWNER);
        VpcAddressRelays.Placement other = placement("other", OTHER);
        raw(FILE).put("owned", owned);
        raw(FILE).put("other", other);

        start();

        assertEquals(Set.of(owned, other), Set.copyOf(placements.all()));
    }

    @Test
    void aMovedPlacementCanBeRemovedByItsRelay() {
        VpcAddressRelays.Placement owned = placement("owned", OWNER);
        raw(FILE).put("owned", owned);
        start();

        placements.remove(owned);

        assertEquals(List.of(), placements.all());
        assertEquals(Set.of(), raw(FILE).keys());
    }
}
