package io.floci.aws.services.iam;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The unique ids of whom a resource's policy names ({@link PolicyPrincipalIds}), for a service that stores the policy
 * as its text alone. They are kept in a store of their own, so the service's store stays as an earlier version reads
 * it, by the resource and with a digest of the policy they were taken from: a policy they don't belong to, as one an
 * earlier version put since, names its principals by their ARNs.
 */
@ApplicationScoped
public class StoredPolicyPrincipals {

    /** Keeps nothing and shows each policy as it is stored, for a service made outside the application. */
    public static final StoredPolicyPrincipals NONE = new StoredPolicyPrincipals(
            (StorageBackend<String, Kept>) null, null);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StorageBackend<String, Kept> store;
    private final IamService iam;

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Kept(String policyDigest, Map<String, String> principalIds) {
    }

    @Inject
    public StoredPolicyPrincipals(StorageFactory storageFactory, IamService iam) {
        this(storageFactory.create("iam", "iam-resource-policy-principals.json",
                new TypeReference<Map<String, Kept>>() {}), iam);
    }

    StoredPolicyPrincipals(StorageBackend<String, Kept> store, IamService iam) {
        this.store = store;
        this.iam = iam;
    }

    /**
     * Keeps whom {@code policy} names, once the resource {@code arn} names has been stored with it; null when the
     * resource has a policy no more. A policy that is read before that names its principals by their ARNs, which are
     * those of whom IAM holds now.
     */
    public void keep(String arn, String policy) {
        if (store != null) {
            AwsArnUtils.Arn resource = AwsArnUtils.parse(arn);
            keep(resource.accountId(), keyOf(resource), policy);
        }
    }

    /**
     * As {@link #keep(String, String)}, for the policy a service stores under {@code key} in {@code account}, or for
     * null in the request's.
     */
    public void keep(String account, String key, String policy) {
        if (store == null) {
            return;
        }
        Map<String, String> ids = PolicyPrincipalIds.keptBy(iam, policy);
        if (ids == null) {
            AccountAwareStorageBackend.deleteInAccount(store, account, key);
        } else {
            AccountAwareStorageBackend.putInAccount(store, account, key, new Kept(Digests.sha256Hex(policy), ids));
        }
    }

    /** As {@link #keep(String, String, String)}, for a grant to one {@code principal} that is no policy document. */
    public void keepPrincipal(String account, String key, String principal) {
        keep(account, key, grantTo(principal));
    }

    /** The principal {@link #keepPrincipal} kept under {@code key}, as it is shown and evaluated. */
    public String shownPrincipal(String account, String key, String principal) {
        String grant = grantTo(principal);
        String shown = shown(account, key, grant);
        return shown.equals(grant) ? principal
                : MAPPER.readTree(shown).path("Statement").path("Principal").path("AWS").stringValue();
    }

    private static String grantTo(String principal) {
        ObjectNode grant = MAPPER.createObjectNode();
        grant.putObject("Statement").putObject("Principal").put("AWS", principal);
        return grant.toString();
    }

    /** {@code policy}, which the resource {@code arn} names has, as it is shown and evaluated; null for null. */
    public String shown(String arn, String policy) {
        if (store == null || policy == null) {
            return policy;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(arn);
        return shown(resource.accountId(), keyOf(resource), policy);
    }

    /**
     * As {@link #shown(String, String)}, for the policy a service stores under {@code key} in {@code account}, or for
     * null in the request's.
     */
    public String shown(String account, String key, String policy) {
        if (store == null || policy == null) {
            return policy;
        }
        Map<String, String> ids = AccountAwareStorageBackend.readInAccount(store, account, key)
                .filter(kept -> Digests.sha256Hex(policy).equals(kept.policyDigest()))
                .map(Kept::principalIds)
                .orElse(null);
        return PolicyPrincipalIds.shownBy(iam, policy, ids);
    }

    private static String keyOf(AwsArnUtils.Arn resource) {
        return resource.service() + ":" + resource.region() + ":" + resource.resource();
    }
}
