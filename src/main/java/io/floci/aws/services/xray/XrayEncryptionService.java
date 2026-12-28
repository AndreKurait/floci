package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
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
    private final KmsService kmsService;
    private final CallerKeyRequests keyRequests;
    private final RegionResolver regionResolver;

    @Inject
    public XrayEncryptionService(StorageFactory storageFactory, KmsService kmsService, CallerKeyRequests keyRequests,
                                 RegionResolver regionResolver) {
        this.settings = storageFactory.create(XrayService.SERVICE, "xray-encryption.json",
                new TypeReference<Map<String, XrayEncryption>>() {});
        this.kmsService = kmsService;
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
        if (kms) {
            authorize(keyId, region, caller);
        }
        XrayEncryption changed = kms ? new XrayEncryption(KMS, usableKey(keyId, region)) : DEFAULT;
        settings.put(region, changed);
        return changed;
    }

    /**
     * Checks the caller for what the X-Ray developer guide says the "User who configures the key in X-Ray" calls. No
     * page gives X-Ray's error for a caller the key refuses, so it is the one AWS KMS's own refusal carries. The key of
     * {@code aws/xray} is decided as any other, by its key policy, which lets the account's principals use it through
     * X-Ray. This comes before the key is described, so a caller the key refuses doesn't learn of its state.
     */
    private void authorize(String keyId, String region, Caller caller) {
        // The setting has no ARN. This one gives the account and Region a key named by its ID or alias is read in.
        String setting = AwsArnUtils.Arn.of(XrayService.SERVICE, region, regionResolver.getAccountId(), "*").toString();
        keyRequests.authorize(XrayService.SERVICE + ":" + PUT_ENCRYPTION_CONFIG, caller, keyId, setting, Map.of(),
                error -> unusable(keyId, error.getMessage()));
    }

    private String usableKey(String keyId, String region) {
        // An ARN may name a key of another account.
        String account = AwsArnUtils.isArnFor(keyId, "kms") ? AwsArnUtils.parse(keyId).accountId()
                : regionResolver.getAccountId();
        KmsKey key;
        try {
            key = RequestScopes.callAs(account, region, () -> kmsService.describeKey(keyId, region));
        } catch (AwsException e) {
            throw unusable(keyId, e.getMessage());
        }
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT) {
            throw unusable(keyId, "it is not a symmetric encryption key");
        }
        if (!key.isEnabled()) {
            throw unusable(keyId, "it is not enabled");
        }
        return key.getArn();
    }

    private static AwsException unusable(String keyId, String reason) {
        return XrayService.validation("The KMS key " + keyId + " cannot be used: " + reason);
    }
}
