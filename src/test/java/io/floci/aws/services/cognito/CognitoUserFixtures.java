package io.floci.aws.services.cognito;

import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.core.storage.StorageBackend;

import java.util.List;
import java.util.function.Consumer;

/** Users and pools in a state no request to the service brings them to. */
final class CognitoUserFixtures {

    private CognitoUserFixtures() {
    }

    /**
     * Gives the pool a stored schema that declares {@code identities}, so that a request may name them for a new
     * user: in any other pool they are refused as an attribute the schema does not declare.
     */
    static UserPool declareIdentities(UserPool pool) {
        pool.setSchemaAttributes(List.of(CognitoReportedSettings.IDENTITIES));
        return pool;
    }

    /** Changes a user the service has and writes them back to its store, past the service's own checks. */
    static void changeStoredUser(CognitoService service, StorageBackend<String, CognitoUser> users, String poolId,
                                 String username, Consumer<CognitoUser> change) {
        CognitoUser user = service.adminGetUser(poolId, username);
        change.accept(user);
        users.put(poolId + "::" + user.getUsername(), user);
    }
}
