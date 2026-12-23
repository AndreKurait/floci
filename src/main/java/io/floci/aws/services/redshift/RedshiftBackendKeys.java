package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsArnUtils;

/**
 * Reads the account out of the key a database backend is known by: the account id and the backend's own id
 * joined with a colon, or, for a target that has no backend id, its ARN.
 */
final class RedshiftBackendKeys {

    private RedshiftBackendKeys() {
    }

    static boolean belongsTo(String backendKey, String accountId) {
        return backendKey.startsWith(accountId + ":")
                || accountId.equals(AwsArnUtils.accountOrDefault(backendKey, null));
    }
}
