package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.core.common.AuthorizedRequestSnapshot;
import io.floci.aws.services.verifiedpermissions.model.PolicyStore;

import java.util.HashMap;
import java.util.Map;

/** Pins each alias lookup, including an absent target, from authorization through dispatch. */
final class VerifiedPermissionsRequestSnapshot implements AuthorizedRequestSnapshot {
    private final Map<Key, Resolution> resolutions = new HashMap<>();

    Resolution find(String account, String region, String alias) {
        return resolutions.get(new Key(account, region, alias));
    }

    void remember(String account, String region, String alias, PolicyStore store) {
        resolutions.putIfAbsent(new Key(account, region, alias), store == null
                ? new Resolution(null, null) : new Resolution(store.policyStoreId(), store.arn()));
    }

    private record Key(String account, String region, String alias) {
    }

    record Resolution(String storeId, String storeArn) {
    }
}
