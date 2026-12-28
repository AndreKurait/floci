package io.floci.aws.services.dsql;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.dsql.model.DsqlCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** IAM's lookup of what Aurora DSQL holds of a cluster, its tags and its peers, for the {@code dsql} namespace. */
@ApplicationScoped
public class DsqlStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "dsql";
    private static final String CLUSTER = DsqlResourceType.CLUSTER.prefix();
    /** The member of GetCluster's answer that lists the clusters of a multi-Region cluster, itself among them. */
    private static final String LINKED_CLUSTERS = "multiRegionProperties.clusters";

    private final DsqlService dsql;

    @Inject
    public DsqlStoredResourceArns(DsqlService dsql) {
        this.dsql = dsql;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a cluster by the identifier in its path, or by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the cluster whose ARN is {@code arn}, in the account the ARN names, whichever account the request is
     * made in, so a Deny on the cluster's tags holds for a request of another account too. A stream's ARN names no
     * tags, Floci holding no stream of its own. The cluster is read in place by its identifier, in the ARN's Region,
     * and matched on the whole ARN it records. A tag without a value reads as an empty one. Tag calls give the cluster
     * a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(cluster(arn).map(DsqlCluster::getTags).orElse(Map.of()));
    }

    /** What the cluster whose ARN is {@code arn} holds, read as its tags are: the ARNs of the clusters it is linked to. */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        List<String> linked = members.contains(LINKED_CLUSTERS)
                ? cluster(arn).map(DsqlCluster::getLinkedClusterArns).orElse(null) : null;
        return linked == null ? Map.of() : Map.of(LINKED_CLUSTERS, linked);
    }

    private Optional<DsqlCluster> cluster(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String resource = parsed.resource();
        if (account.isBlank() || !resource.startsWith(CLUSTER)
                || resource.indexOf('/', CLUSTER.length()) >= 0) {
            return Optional.empty();
        }
        return dsql.clusterInAccount(account, arn, resource.substring(CLUSTER.length()));
    }
}
