package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterOidcKey;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EKS clusters saved before stores kept accounts apart go to the account their ARN names, and the key that signs a
 * cluster's service account tokens stays with the cluster on the way to its Regional key.
 */
class EksLegacyOwnerTest extends LegacyOwnerContract {

    private static final String CLUSTERS = "eks-clusters.json";
    private static final String OIDC_KEYS = "eks-oidc-keys.json";
    private static final String ISSUER = "https://oidc.eks." + REGION + ".amazonaws.com/id/ABC";
    private static final ClusterOidcKey KEY = new ClusterOidcKey(ISSUER, "kid", "public", "private");

    private EksService eks;

    @AfterEach
    void stopPoller() {
        if (eks != null) {
            eks.shutdown();
        }
    }

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byArn(CLUSTERS, REGION + "::web", "eks", "cluster/web", EksLegacyOwnerTest::cluster));
    }

    @Override
    protected Set<String> createdWithAnAccount() {
        return Set.of("eks-nodegroups.json", "eks-fargate-profiles.json", "eks-deleted-fargate-arns.json",
                "eks-addons.json", "eks-updates.json", "eks-addon-deleted-arns.json", "eks-access-entries.json",
                "eks-pod-identity-associations.json", OIDC_KEYS);
    }

    @Override
    protected void start(StorageFactory stores) {
        stopPoller();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().eks().mock()).thenReturn(true);
        when(config.defaultRegion()).thenReturn(REGION);
        when(config.defaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        IamService iam = mock(IamService.class);
        EksPodIdentityAssociationService associations =
                new EksPodIdentityAssociationService(stores, iam, regions, config);
        eks = new EksService(stores, config, regions, null, null,
                new EksOidcService(stores, JacksonConfig.jsonMapper()),
                new EksAccessEntryService(stores, iam, mock(RequestCallerResolver.class)),
                associations, new EksAddonService(stores, mock(EksAddonCatalog.class), iam, associations));
        eks.init();
    }

    /** Saved before keys had a Region as well: the cluster and its signing key stay together on the way to both. */
    @Test
    void aClusterKeyedByItsNameKeepsItsSigningKeyInTheAccountAndRegionItsArnNames() {
        raw(CLUSTERS).put("web", cluster("arn:aws:eks:eu-west-1:" + OWNER + ":cluster/web"));
        raw(OIDC_KEYS).put(OWNER + "/web", KEY);

        start();

        assertEquals(Set.of(OWNER + "/eu-west-1::web"), raw(CLUSTERS).keys());
        assertEquals(Set.of(OWNER + "/eu-west-1::web"), raw(OIDC_KEYS).keys());
    }

    private static Cluster cluster(String arn) {
        Cluster cluster = new Cluster();
        cluster.setName("web");
        cluster.setArn(arn);
        cluster.setCreatedAt(Instant.parse("2026-11-01T00:00:00Z"));
        cluster.setIdentity(new ClusterIdentity(new OidcIdentity(ISSUER)));
        return cluster;
    }
}
