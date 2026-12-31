package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the static helper that reads the bucket and key of a denied S3 request's resource
 * for its CloudTrail event. Full HTTP-level coverage (filter → emit → log file) lives in
 * the SDK compatibility suite where SigV4 signing is available.
 */
class IamEnforcementFilterUnitTest {

    private static final String MTLS_DOMAIN = "arn:aws:apigateway:us-east-1::/domainnames/mtls.example.com";
    private static final String PLAIN_DOMAIN = "arn:aws:apigateway:us-east-1::/domainnames/plain.example.com";
    private static final String PORTAL = "arn:aws:apigateway:us-east-1:123456789012:/portals/p1";
    private static final String PRODUCT = "arn:aws:apigateway:us-east-1:123456789012:/portalproducts/pp1";
    private static final String CLUSTER = "arn:aws:rds:eu-west-1:123456789012:cluster:c1";
    private static final String DEPLOYMENT = "arn:aws:rds:eu-west-1:123456789012:deployment:bgd-1";
    private static final String CLUSTER_DEPLOYMENT = "arn:aws:rds:eu-west-1:123456789012:deployment:bgd-2";
    private static final String DB = "arn:aws:rds:eu-west-1:123456789012:db:blue";

    /** API Gateway as it would keep a domain holding mutual TLS settings and a portal including a product. */
    private static final StoredResourceArns RECORDS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "apigateway";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
            if (MTLS_DOMAIN.equals(arn)) {
                return Map.of("mutualTlsAuthentication", List.of("{\"truststoreUri\":\"s3://b/k\"}"));
            }
            return PORTAL.equals(arn) ? Map.of("includedPortalProductArns", List.of(PRODUCT, PLAIN_DOMAIN)) : Map.of();
        }
    };
    /**
     * RDS as it would keep a cluster holding two DB instances, named by their identifiers, and the blue/green
     * deployments of a DB instance and of that cluster.
     */
    private static final StoredResourceArns CLUSTERS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "rds";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
            if (DEPLOYMENT.equals(arn)) {
                return Map.of("Source", List.of(DB));
            }
            if (CLUSTER_DEPLOYMENT.equals(arn)) {
                return Map.of("Source", List.of(CLUSTER));
            }
            return CLUSTER.equals(arn) ? Map.of("DBClusterMembers.DBInstanceIdentifier", List.of("i1", "i2"))
                    : Map.of();
        }
    };
    private static final Function<String, StoredResourceArns> SERVICES =
            namespace -> "apigateway".equals(namespace) ? RECORDS : "rds".equals(namespace) ? CLUSTERS : null;

    // --- heldBy ---

    @Test
    void aCompanionARecordCallsForIsCheckedOnTheResourcesWhoseRecordHoldsTheMember() {
        IamAuthorizedActions.Companion removal = companion("apigateway:DeleteDomainName",
                "apigateway:RemoveCertificateFromDomain");
        assertEquals(List.of(MTLS_DOMAIN),
                IamEnforcementFilter.heldBy(removal, List.of(MTLS_DOMAIN, PLAIN_DOMAIN, "*"), SERVICES));
        assertEquals(List.of(), IamEnforcementFilter.heldBy(removal, List.of(MTLS_DOMAIN), namespace -> null));
    }

    @Test
    void aCompanionARecordCallsForWithTypesIsCheckedOnWhatTheRecordHoldsOfThem() {
        IamAuthorizedActions.Companion products = companion("apigateway:PublishPortal",
                "apigateway:GetPortalProduct");
        assertEquals(List.of(PRODUCT), IamEnforcementFilter.heldBy(products, List.of(PORTAL), SERVICES));
        assertEquals(List.of(), IamEnforcementFilter.heldBy(products, List.of(MTLS_DOMAIN), SERVICES));
    }

    @Test
    void aCompanionARecordCallsForByIdentifiersIsCheckedOnTheResourcesTheyNameInTheHoldersRegionAndAccount() {
        IamAuthorizedActions.Companion instances = companion("rds:DeleteDBCluster", "rds:DeleteDBInstance");
        assertEquals("DeleteDBInstances", instances.member());
        assertEquals(List.of("arn:aws:rds:eu-west-1:123456789012:db:i1", "arn:aws:rds:eu-west-1:123456789012:db:i2"),
                IamEnforcementFilter.heldBy(instances, List.of(CLUSTER), SERVICES));
    }

    /** The record names the cluster itself beside its peers, and a request that gives no list takes none away. */
    @Test
    void aListThatTakesThePlaceOfTheRecordsNeedsTheActionOnWhatItLeavesOut() {
        String cluster = "arn:aws:dsql:us-east-1:123456789012:cluster/own";
        String kept = "arn:aws:dsql:us-east-2:123456789012:cluster/kept";
        String gone = "arn:aws:dsql:us-west-2:123456789012:cluster/gone";
        StoredResourceArns clusters = mock(StoredResourceArns.class);
        when(clusters.recordedValues(cluster, List.of("multiRegionProperties.clusters")))
                .thenReturn(Map.of("multiRegionProperties.clusters", List.of(kept, gone, cluster)));
        IamAuthorizedActions.Companion removal = companion("dsql:UpdateCluster", "dsql:RemovePeerCluster");
        Map<String, List<String>> leftOut = Map.of(
                "{\"multiRegionProperties\":{\"clusters\":[\"" + kept + "\"]}}", List.of(gone),
                "{\"multiRegionProperties\":{\"clusters\":[\"" + gone + "\",\"" + kept + "\"]}}", List.of(),
                "{\"multiRegionProperties\":{\"clusters\":[]}}", List.of(kept, gone),
                "{\"multiRegionProperties\":{\"witnessRegion\":\"us-west-2\"}}", List.of(),
                "{\"multiRegionProperties\":{\"clusters\":null}}", List.of());
        for (Map.Entry<String, List<String>> each : leftOut.entrySet()) {
            assertEquals(each.getValue(), IamEnforcementFilter.leftOut(removal, List.of(cluster), service -> clusters,
                    new ObjectMapper().readTree(each.getKey())), each.getKey());
        }
        assertEquals(List.of(), IamEnforcementFilter.leftOut(removal, List.of(cluster), service -> clusters, null));
    }

    /** Each Region the record names is checked, the resource's own only for another action than the request's. */
    @Test
    void aCompanionInTheRegionsARecordNamesIsCheckedOnTheResourceInEach() {
        IamAuthorizedActions.Companion ttl = companion("dynamodb:UpdateTimeToLive", "dynamodb:UpdateTimeToLive");
        String table = "arn:aws:dynamodb:eu-west-1:123456789012:table/t";
        StoredResourceArns tables = mock(StoredResourceArns.class);
        when(tables.recordedValues(table, List.of("Replicas.RegionName")))
                .thenReturn(Map.of("Replicas.RegionName", List.of("cn-north-1", "eu-west-1")));
        List<String> checkedOn = List.of(table, table + "2", "*");

        Map<String, List<String>> replica =
                Map.of("cn-north-1", List.of("arn:aws-cn:dynamodb:cn-north-1:123456789012:table/t"));
        assertEquals(replica, IamEnforcementFilter.heldIn(ttl, ttl.action(), checkedOn, each -> tables, "aws"));
        assertEquals(Map.of("cn-north-1", replica.get("cn-north-1"), "eu-west-1", List.of(table)),
                IamEnforcementFilter.heldIn(ttl, "dynamodb:Other", checkedOn, each -> tables, "aws"));
        assertEquals(Map.of(), IamEnforcementFilter.heldIn(ttl, ttl.action(), checkedOn, each -> null, "aws"));
    }

    @Test
    void aCompanionNeededOnAnyResourceIsCalledForWhereTheRecordHoldsAResourceOfItsTypes() {
        IamAuthorizedActions.Companion cluster = companion("rds:SwitchoverBlueGreenDeployment",
                "rds:ModifyDBCluster");
        assertTrue(cluster.anyResource());
        assertEquals("Source", cluster.held());
        assertEquals(List.of(CLUSTER), IamEnforcementFilter.heldBy(cluster, List.of(CLUSTER_DEPLOYMENT), SERVICES));
        // A deployment made from a DB instance calls for no action on a cluster, and for one on the instances it names.
        assertEquals(List.of(), IamEnforcementFilter.heldBy(cluster, List.of(DEPLOYMENT), SERVICES));
        assertFalse(companion("rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance").anyResource());
    }

    private static IamAuthorizedActions.Companion companion(String operation, String action) {
        return IamAuthorizedActions.companions(operation).stream()
                .filter(companion -> companion.action().equals(action)).findFirst().orElseThrow();
    }

    // --- parseS3Resource ---

    @Test
    void parseObjectArn_splitsBucketAndKey() {
        assertArrayEquals(new String[] { "audit-source", "documents/hello.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source/documents/hello.txt"));
    }

    @Test
    void parseBucketArn_returnsBucketWithNullKey() {
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source"));
    }

    @Test
    void parseBucketArnWithTrailingSlash_returnsBucketWithNullKey() {
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source/"));
    }

    @Test
    void parseKeyWithSlashes_keepsFullPath() {
        assertArrayEquals(new String[] { "b", "a/b/c.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::b/a/b/c.txt"));
    }

    @Test
    void parseObjectArn_acceptsEveryPartition() {
        assertArrayEquals(new String[] { "audit-source", "documents/hello.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws-cn:s3:::audit-source/documents/hello.txt"));
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws-us-gov:s3:::audit-source"));
        assertArrayEquals(new String[] { "b", "k" },
                IamEnforcementFilter.parseS3Resource("arn:aws-iso-b:s3:::b/k"));
    }

    @Test
    void parseStarArn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::*"));
    }

    @Test
    void parseEmptyArn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::"));
    }

    @Test
    void parseNonS3Arn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:lambda:us-east-1:000000000000:function:foo"));
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource(null));
    }
}
