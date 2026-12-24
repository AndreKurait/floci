package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.VendoredResources;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.InputStream;
import java.util.EnumMap;
import java.util.Map;

/**
 * The request for the temporary credentials the Data API signs in to a database with, for a request that names no
 * secret. Its caller needs what that request needs. Which operation each way of connecting needs is the vendored
 * {@code aws/redshift-data-credentials.json}, which {@code tools/aws/fetch_redshift_data_credentials.py} reads from the
 * Data API's reference and nothing else writes: "When connecting to a cluster as an IAM identity, specify the cluster
 * identifier and the database name. [...] Also, permission to call the {@code redshift:GetClusterCredentialsWithIAM}
 * operation is required." A missing or malformed file is a build defect, so loading fails.
 *
 * @param operation the operation, as {@code <namespace>:<Operation>}
 * @param request   what it is sent
 */
record RedshiftDataCredentials(String operation, SentRequest request) {

    private static final String RESOURCE_NAME = "aws/redshift-data-credentials.json";

    private enum Way {
        WORKGROUP("workgroup"), CLUSTER_AS_IDENTITY("clusterAsIdentity"), CLUSTER_AS_USER("clusterAsUser");

        private final String member;

        Way(String member) {
            this.member = member;
        }
    }

    private static final Map<Way, String> OPERATIONS = VendoredResources.read(RESOURCE_NAME,
            "Redshift Data API credentials", RedshiftDataCredentials::operations);

    static RedshiftDataCredentials ofWorkgroup(String workgroup, String database) {
        return new RedshiftDataCredentials(OPERATIONS.get(Way.WORKGROUP), SentRequest.json(
                JsonNodeFactory.instance.objectNode().put("workgroupName", workgroup).put("dbName", database)));
    }

    /** Those of the database user AWS derives from the caller's IAM identity. */
    static RedshiftDataCredentials ofCluster(String cluster, String database) {
        return new RedshiftDataCredentials(OPERATIONS.get(Way.CLUSTER_AS_IDENTITY),
                SentRequest.form(form(cluster, database)));
    }

    static RedshiftDataCredentials ofClusterUser(String cluster, String database, String user) {
        MultivaluedMap<String, String> form = form(cluster, database);
        form.putSingle("DbUser", user);
        return new RedshiftDataCredentials(OPERATIONS.get(Way.CLUSTER_AS_USER), SentRequest.form(form));
    }

    private static MultivaluedMap<String, String> form(String cluster, String database) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("ClusterIdentifier", cluster);
        form.putSingle("DbName", database);
        return form;
    }

    private static Map<Way, String> operations(InputStream input) {
        JsonNode credentials = JacksonConfig.jsonMapper().readTree(input).path("credentials");
        Map<Way, String> operations = new EnumMap<>(Way.class);
        for (Way way : Way.values()) {
            String operation = JsonNodes.asText(credentials.path(way.member), "");
            if (operation.indexOf(':') < 1) {
                throw new IllegalStateException(RESOURCE_NAME + " gives no operation for " + way.member);
            }
            operations.put(way, operation);
        }
        if (credentials.size() != operations.size()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives a way of connecting nothing reads: " + credentials);
        }
        return operations;
    }
}
