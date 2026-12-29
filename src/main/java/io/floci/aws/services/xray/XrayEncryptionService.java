package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.xray.model.XrayEncryption;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** The key an account has X-Ray encrypt its traces with in each Region. Floci's own store is not encrypted with it. */
@ApplicationScoped
public class XrayEncryptionService {

    private static final String KMS = "KMS";
    private static final XrayEncryption DEFAULT = new XrayEncryption("NONE", null);
    private static final String PUT_ENCRYPTION_CONFIG = "PutEncryptionConfig";

    private final AccountAwareStorageBackend<XrayEncryption> settings;
    private final CallerKeyRequests keyRequests;
    private final RegionResolver regionResolver;

    @Inject
    public XrayEncryptionService(StorageFactory storageFactory, CallerKeyRequests keyRequests,
                                 RegionResolver regionResolver) {
        this.settings = storageFactory.create(XrayService.SERVICE, "xray-encryption.json",
                new TypeReference<Map<String, XrayEncryption>>() {});
        this.keyRequests = keyRequests;
        this.regionResolver = regionResolver;
    }

    XrayEncryption get(String region) {
        return settings.get(region).orElse(DEFAULT);
    }

    /**
     * Stores the setting {@code request} gives for {@code region}, once {@code caller} may use the key it names.
     *
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse what X-Ray asks AWS KMS for as the caller, with the setting unchanged
     */
    XrayEncryption put(JsonNode request, String region, Caller caller) {
        XrayRequestShapes.check(PUT_ENCRYPTION_CONFIG, request);
        String keyId = JsonNodes.asText(request.path("KeyId"), null);
        boolean kms = KMS.equals(JsonNodes.asText(request.path("Type")));
        if (kms != (keyId != null)) {
            throw XrayService.validation(kms ? "Key ID is required for type KMS"
                    : "KeyId must be omitted when Type is NONE");
        }
        XrayEncryption changed = kms ? new XrayEncryption(KMS, use(keyId, region, caller)) : DEFAULT;
        settings.put(region, changed);
        return changed;
    }

    /**
     * Has {@code caller} use the key {@code keyId} names, by its ID, its ARN or an alias, for the setting: checks what
     * the X-Ray developer guide says the "User who configures the key in X-Ray" calls, then the key itself. No page
     * gives X-Ray's error for a caller the key refuses, so it is the one AWS KMS's own refusal carries. The key of
     * {@code aws/xray} is decided as any other, by its key policy, which lets the account's principals use it through
     * X-Ray. A caller the key refuses doesn't learn of its state.
     *
     * <p>X-Ray creates a grant on the key, and AWS KMS creates none on a key that is disabled or pending deletion
     * (<a href="https://docs.aws.amazon.com/kms/latest/developerguide/key-state.html">key states</a>).
     *
     * @return the ARN of the key itself
     */
    private String use(String keyId, String region, Caller caller) {
        // The setting has no ARN. This one gives the account and Region a key named by its ID or alias is read in.
        String setting = AwsArnUtils.Arn.of(XrayService.SERVICE, region, regionResolver.getAccountId(), "*").toString();
        try {
            return keyRequests.requireDataKey(XrayService.SERVICE + ":" + PUT_ENCRYPTION_CONFIG, caller, keyId, setting);
        } catch (AwsException refusal) {
            throw switch (refusal.getErrorCode()) {
                case "AccessDeniedException" -> refusal;
                // Recorded by AWS's evaluation suite for the ARN of a key that does not exist.
                case "NotFoundException" -> XrayService.validation(
                        "Failed to create grant for customer master key. KMSKeyNotFound");
                default -> XrayService.validation(
                        "The KMS key " + keyId + " cannot be used: " + refusal.getMessage());
            };
        }
    }
}
