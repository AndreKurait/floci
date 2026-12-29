package io.floci.aws.services.dms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Whether whoever has DMS encrypt with the AWS KMS key a request names may use it. The user guide
 * (https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.html#CHAP_Security.EncryptionKey) lists the
 * permissions the user of a custom KMS key needs beside those of DMS, so with IAM enforcement on the caller of an
 * operation is asked for them, by the generated table ({@link IamAuthorizedActions#forwarded}). The JSON handler and
 * the stack types ask here before they make or change anything.
 */
@ApplicationScoped
public class DmsKeyAccess {

    private static final String MEMBER = "KmsKeyId";
    /** The structures of a request that name a key of their own. */
    private static final List<String> STRUCTURES = List.of("ComputeConfig", "MongoDbSettings", "DocDbSettings");

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;
    private final RegionResolver regions;

    @Inject
    public DmsKeyAccess(EmulatorConfig config, CallerKeyRequests requests, RegionResolver regions) {
        this.config = config;
        this.requests = requests;
        this.regions = regions;
    }

    /**
     * Checks that {@code caller} may have what {@code request} makes or changes encrypted with each key it names, by
     * its ID, its ARN or an alias. DMS's own AWS managed key needs nothing of the caller. With enforcement off, a key
     * that AWS KMS does not hold or that is not enabled is taken: no AWS source gives the answer for one.
     *
     * @param operation the request's operation, {@code CreateEndpoint}; one that gives nothing a key is not checked
     * @throws AwsException {@code KMSKeyNotAccessibleFault}, "DMS cannot access the KMS key", with AWS KMS's reason
     */
    public void require(String operation, Caller caller, JsonNode request, String region) {
        requireNew(operation, caller, request, MissingNode.getInstance(), region);
    }

    /**
     * As {@link #require}, without the keys that {@code current}, the attributes of the resource the request changes,
     * names in the same place: nothing is given another key then.
     */
    public void requireNew(String operation, Caller caller, JsonNode request, JsonNode current, String region) {
        String action = "dms:" + operation;
        if (request == null || IamAuthorizedActions.forwarded(action).isEmpty()) {
            return;
        }
        for (String key : newKeys(request, current)) {
            require(action, caller, key, regions.buildArn("dms", region, "*"));
        }
    }

    private void require(String action, Caller caller, String key, String holderArn) {
        try {
            requests.requireKey(action, "dms", caller, key, holderArn);
        } catch (AwsException refusal) {
            if (!"NotFoundException".equals(refusal.getErrorCode())
                    || config.services().iam().enforcementEnabled()) {
                throw new AwsException("KMSKeyNotAccessibleFault", refusal.getMessage(), 400);
            }
        }
    }

    private static Set<String> newKeys(JsonNode request, JsonNode current) {
        Set<String> keys = new LinkedHashSet<>();
        addNew(keys, request, current);
        STRUCTURES.forEach(structure -> addNew(keys, request.path(structure), current.path(structure)));
        return keys;
    }

    private static void addNew(Set<String> keys, JsonNode request, JsonNode current) {
        JsonNode key = request.path(MEMBER);
        // The service refuses a member of any other type.
        if (key.isString() && !key.asString().isBlank() && !key.equals(current.path(MEMBER))) {
            keys.add(key.asString());
        }
    }
}
