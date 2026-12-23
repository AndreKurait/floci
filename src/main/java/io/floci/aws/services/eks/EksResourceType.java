package io.floci.aws.services.eks;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum EksResourceType implements ArnResourcePrefix {
    ANYWHERE_SUBSCRIPTION("eks-anywhere-subscription/"),
    CLUSTER("cluster/"),
    ACCESS_ENTRY("access-entry/"),
    CLUSTER_ACCESS_POLICY("cluster-access-policy/"),
    NODEGROUP("nodegroup/"),
    FARGATE_PROFILE("fargateprofile/"),
    ADDON("addon/"),
    IDENTITY_PROVIDER_CONFIG("identityproviderconfig/"),
    POD_IDENTITY_ASSOCIATION("podidentityassociation/");

    private final String prefix;

    EksResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
