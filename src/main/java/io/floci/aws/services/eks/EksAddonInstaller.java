package io.floci.aws.services.eks;

import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Creates, describes and deletes add-ons as the EKS operations and a stack do: what {@link EksAddonService} stores, and
 * for an add-on the cluster's node takes part in, the change to the node, made after the store and outside its lock.
 */
@ApplicationScoped
public class EksAddonInstaller {

    private final EksAddonService addons;
    private final EksClusterManager clusterManager;

    @Inject
    public EksAddonInstaller(EksAddonService addons, EksClusterManager clusterManager) {
        this.addons = addons;
        this.clusterManager = clusterManager;
    }

    public Addon create(Cluster cluster, CreateAddonRequest request) {
        Addon addon = addons.create(cluster, request);
        if (isPodIdentityAgent(addon)) {
            clusterManager.podIdentityAgentChanged(cluster);
        }
        if (isVpcCni(addon) && clusterManager.vpcCniChanged(cluster)) {
            // As on AWS: CREATING until the node serves the ENIConfig kind; describe, which clients poll, moves it on.
            return addons.transition(cluster, addon.addonName(), "ACTIVE", "CREATING").orElse(addon);
        }
        return addon;
    }

    public Addon describe(Cluster cluster, String addonName) {
        Addon addon = addons.describe(cluster, addonName);
        if (isVpcCni(addon) && "CREATING".equals(addon.status()) && clusterManager.vpcCniKindServed(cluster)) {
            return addons.transition(cluster, addon.addonName(), "CREATING", "ACTIVE").orElse(addon);
        }
        return addon;
    }

    /** With {@code preserve}, EKS leaves the add-on's software running on the cluster, and so its answers. */
    public Addon delete(Cluster cluster, String addonName, boolean preserve) {
        Addon addon = addons.delete(cluster, addonName, preserve);
        if (isPodIdentityAgent(addon) && !preserve) {
            clusterManager.podIdentityAgentChanged(cluster);
        }
        if (isVpcCni(addon) && !preserve) {
            clusterManager.vpcCniChanged(cluster);
        }
        return addon;
    }

    private static boolean isVpcCni(Addon addon) {
        return EksClusterManager.VPC_CNI_ADDON.equalsIgnoreCase(addon.addonName());
    }

    private static boolean isPodIdentityAgent(Addon addon) {
        return EksPodIdentityWebhook.POD_IDENTITY_ADDON.equalsIgnoreCase(addon.addonName());
    }
}
