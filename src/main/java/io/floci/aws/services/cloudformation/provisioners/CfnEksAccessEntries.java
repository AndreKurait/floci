package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.eks.EksAccessEntryService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.UpdateAccessEntryRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The access entries of a stack. An access entry says who may use a cluster, so every write first asks whether the
 * stack's service role, or the caller of the operation, may make the same request of EKS itself
 * ({@link CfnResourceAccess}), as {@link CfnIam} does for IAM, the writes that undo a failed change among them. A write
 * that would leave the entry as it is is not made, and so needs no permission.
 */
@ApplicationScoped
public class CfnEksAccessEntries {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EksService eks;
    private final EksAccessEntryService entries;
    private final CfnResourceAccess access;

    @Inject
    public CfnEksAccessEntries(EksService eks, EksAccessEntryService entries, CfnResourceAccess access) {
        this.eks = eks;
        this.entries = entries;
        this.access = access;
    }

    /** The access entry {@code arn} names, or nothing when it, or its cluster, is gone. */
    Optional<AccessEntry> find(String arn) {
        return AwsArnUtils.isArnFor(arn, "eks")
                ? eks.accessEntryInAccount(AwsArnUtils.parse(arn).accountId(), arn) : Optional.empty();
    }

    AccessEntry create(Cluster cluster, CreateAccessEntryRequest request, String region) {
        ObjectNode body = body(cluster.getName(), request.principalArn());
        putText(body, "type", request.type());
        putIdentity(body, request.username(), request.kubernetesGroups());
        if (!request.tags().isEmpty()) {
            body.set("tags", MAPPER.valueToTree(request.tags()));
        }
        access.require("eks:CreateAccessEntry", body, region);
        return entries.create(cluster, request);
    }

    /** Sets the entry's username and groups; EKS gives one left out its default. */
    void update(String clusterName, String principal, String username, List<String> groups, String region) {
        ObjectNode body = body(clusterName, principal);
        putIdentity(body, username, groups);
        access.require("eks:UpdateAccessEntry", body, region);
        eks.updateAccessEntryInRequestRegion(clusterName, principal,
                new UpdateAccessEntryRequest(username, groups, null));
    }

    /** The access policies associated with the entry, each with its scope. */
    Map<String, AccessScope> policies(Cluster cluster, String principal) {
        Map<String, AccessScope> held = new HashMap<>();
        for (AssociatedAccessPolicy policy
                : entries.listAccessPolicies(cluster, principal, 100, null).associatedAccessPolicies()) {
            held.put(policy.policyArn(), policy.accessScope());
        }
        return held;
    }

    void associate(Cluster cluster, String principal, String policyArn, AccessScope scope, String region) {
        if (scope.equals(policies(cluster, principal).get(policyArn))) {
            return;
        }
        ObjectNode body = body(cluster.getName(), principal).put("policyArn", policyArn);
        body.set("accessScope", MAPPER.valueToTree(scope));
        access.require("eks:AssociateAccessPolicy", body, region);
        entries.associate(cluster, principal, new AssociateAccessPolicyRequest(policyArn, scope));
    }

    void disassociate(Cluster cluster, String principal, String policyArn, String region) {
        if (!policies(cluster, principal).containsKey(policyArn)) {
            return;
        }
        access.require("eks:DisassociateAccessPolicy",
                body(cluster.getName(), principal).put("policyArn", policyArn), region);
        entries.disassociate(cluster, principal, policyArn);
    }

    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode body = MAPPER.createObjectNode().put("resourceArn", arn);
        body.set("tags", MAPPER.valueToTree(tags));
        access.require("eks:TagResource", body, region);
        eks.tagResource(arn, tags);
    }

    void untag(String arn, List<String> keys, String region) {
        ObjectNode body = MAPPER.createObjectNode().put("resourceArn", arn);
        body.set("tagKeys", MAPPER.valueToTree(keys));
        access.require("eks:UntagResource", body, region);
        eks.untagResource(arn, keys);
    }

    void delete(Cluster cluster, String principal, String region) {
        access.require("eks:DeleteAccessEntry", body(cluster.getName(), principal), region);
        entries.delete(cluster, principal);
    }

    private static ObjectNode body(String clusterName, String principal) {
        return MAPPER.createObjectNode().put("clusterName", clusterName).put("principalArn", principal);
    }

    private static void putIdentity(ObjectNode body, String username, List<String> groups) {
        putText(body, "username", username);
        if (groups != null) {
            body.set("kubernetesGroups", MAPPER.valueToTree(groups));
        }
    }

    private static void putText(ObjectNode body, String member, String value) {
        if (value != null) {
            body.put(member, value);
        }
    }
}
