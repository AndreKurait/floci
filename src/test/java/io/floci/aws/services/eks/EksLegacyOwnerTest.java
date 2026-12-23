package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterOidcKey;
import io.floci.aws.services.eks.model.FargateProfile;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.iam.IamService;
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
 * EKS clusters and what belongs to them saved before stores kept accounts apart. What is kept under the cluster's ARN
 * goes to the account of that ARN, and the key that signs a cluster's service account tokens goes with the cluster.
 */
class EksLegacyOwnerTest extends LegacyOwnerContract {

    private static final String CLUSTERS = "eks-clusters.json";
    private static final String OIDC_KEYS = "eks-oidc-keys.json";
    private static final String ISSUER = "https://oidc.eks." + REGION + ".amazonaws.com/id/ABC";
    private static final String OF_CLUSTER = "/2026-11-01T00:00:00Z/";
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
        return List.of(
                Saved.byArn(CLUSTERS, REGION + "::web", "eks", "cluster/web", EksLegacyOwnerTest::cluster),
                Saved.byArn("eks-nodegroups.json", REGION + "::web/workers", "eks", "nodegroup/web/workers/1",
                        EksLegacyOwnerTest::nodegroup),
                Saved.byArn("eks-fargate-profiles.json", REGION + "::web/batch", "eks", "fargateprofile/web/batch/1",
                        EksLegacyOwnerTest::fargateProfile),
                ofCluster("eks-deleted-fargate-arns.json", "old", "arn of the deleted profile"),
                ofCluster("eks-addons.json", "coredns", new EksAddonService.StoredAddon(new Addon(null, "coredns", "v1",
                        "web", "ACTIVE", null, 0, 0, null, null, null, null, null, null), null)),
                ofCluster("eks-updates.json", "u-1",
                        new EksAddonService.StoredUpdate(new Update("u-1", "Successful", "VersionUpdate", List.of(), 0,
                                List.of()), null)),
                ofCluster("eks-addon-deleted-arns.json", "kube-proxy", "arn of the deleted add-on"),
                ofCluster("eks-access-entries.json", "arn:aws:iam::" + OTHER + ":role/admin",
                        new EksAccessEntryService.StoredEntry(null, null, null, List.of())),
                ofCluster("eks-pod-identity-associations.json", "a-1",
                        new EksPodIdentityAssociationService.StoredAssociation(null, null)));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower(OIDC_KEYS, REGION + "::web", KEY));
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
                new EksOidcService(stores, JacksonConfig.jsonMapper()), new EksAccessEntryService(stores, iam),
                associations, new EksAddonService(stores, mock(EksAddonCatalog.class), iam, associations));
        eks.init();
    }

    /** Saved before keys had a Region as well: the cluster and its signing key stay together on the way to both. */
    @Test
    void aClusterKeyedByItsNameKeepsItsSigningKeyInTheAccountAndRegionItsArnNames() {
        raw(CLUSTERS).put("web", cluster("arn:aws:eks:eu-west-1:" + OWNER + ":cluster/web"));
        raw(OIDC_KEYS).put("web", KEY);

        start();

        assertEquals(Set.of(OWNER + "/eu-west-1::web"), raw(CLUSTERS).keys());
        assertEquals(Set.of(OWNER + "/eu-west-1::web"), raw(OIDC_KEYS).keys());
    }

    private static Saved ofCluster(String file, String name, Object value) {
        return Saved.byArnInKey(file, "eks", "cluster/web", OF_CLUSTER + name, value);
    }

    private static Cluster cluster(String arn) {
        Cluster cluster = new Cluster();
        cluster.setName("web");
        cluster.setArn(arn);
        cluster.setCreatedAt(Instant.parse("2026-11-01T00:00:00Z"));
        cluster.setIdentity(new ClusterIdentity(new OidcIdentity(ISSUER)));
        return cluster;
    }

    private static Nodegroup nodegroup(String arn) {
        Nodegroup nodegroup = new Nodegroup();
        nodegroup.setClusterName("web");
        nodegroup.setNodegroupName("workers");
        nodegroup.setNodegroupArn(arn);
        return nodegroup;
    }

    private static FargateProfile fargateProfile(String arn) {
        FargateProfile profile = new FargateProfile();
        profile.setClusterName("web");
        profile.setFargateProfileName("batch");
        profile.setFargateProfileArn(arn);
        return profile;
    }
}
