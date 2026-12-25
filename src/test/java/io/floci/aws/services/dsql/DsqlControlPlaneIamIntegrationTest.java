package io.floci.aws.services.dsql;

import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Who may make Aurora DSQL's control plane calls, with IAM enforcement on: the caller's own policies
 * are read against the cluster a call names, and an explicit Deny in the cluster's resource-based
 * policy refuses the calls it names (measured, eu-west-1, 2026-10-22 and 23). No call here needs the
 * cluster's database, so the cluster has none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DsqlControlPlaneIamIntegrationTest {

    private static final String ACCOUNT = DsqlClusterFixture.ACCOUNT;

    @Inject
    DsqlEndpoint endpoint;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private DsqlClusterFixture cluster;

    @BeforeAll
    void createCluster() {
        cluster = new DsqlClusterFixture(httpPort, endpoint);
        cluster.createWithoutDatabase();
    }

    @AfterAll
    void deleteCluster() {
        cluster.delete();
    }

    @AfterEach
    void removePolicy() {
        cluster.removePolicy();
    }

    @Test
    void anExplicitDenyRefusesTheControlPlaneCallsOnTheClusterItNames() {
        String userName = "dsql-" + Long.toString(System.nanoTime(), 36);
        String authorization = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, httpPort, authorization,
                userName);
        EnforcementFixtures.putUserPolicy(httpPort, authorization, userName, "manage", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dsql:*","Resource":"*"}]}""");
        String clusterPath = "/cluster/" + cluster.identifier();
        String tagsPath = "/tags/" + URLEncoder.encode(cluster.arn(), StandardCharsets.UTF_8);
        String vpcEndpointPath = "/clusters/" + cluster.identifier() + "/vpc-endpoint-service-name";
        as(user).get(clusterPath).then().statusCode(200);

        cluster.putPolicy("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::" + ACCOUNT + ":root\"},\"Action\":[\"dsql:GetCluster\",\"dsql:UpdateCluster\","
                + "\"dsql:TagResource\",\"dsql:UntagResource\",\"dsql:ListTagsForResource\","
                + "\"dsql:GetVpcEndpointServiceName\"],\"Resource\":\"*\"}]}");
        as(user).get(clusterPath).then().statusCode(403).body("__type", equalTo("AccessDeniedException"));
        as(user).body(Map.of("deletionProtectionEnabled", false)).post(clusterPath).then().statusCode(403);
        as(user).urlEncodingEnabled(false).body(Map.of("tags", Map.of("team", "data"))).post(tagsPath)
                .then().statusCode(403);
        as(user).urlEncodingEnabled(false).get(tagsPath).then().statusCode(403);
        // The bare /tags is no route of DSQL's model, as AWS gives it none: it is refused as an ARN that path does
        // not serve, naming the ARN in the query or the body.
        as(user).body(Map.of("resourceArn", cluster.arn(), "tags", Map.of("team", "data"))).post("/tags")
                .then().statusCode(400).body("message", equalTo("Invalid resource ARN: " + cluster.arn()));
        as(user).queryParam("resourceArn", cluster.arn()).get("/tags").then().statusCode(400);
        as(user).queryParam("resourceArn", cluster.arn()).queryParam("tagKeys", "team").delete("/tags")
                .then().statusCode(400);
        as(user).get(vpcEndpointPath).then().statusCode(403);
        // The calls the policy does not name answer.
        as(user).get(clusterPath + "/policy").then().statusCode(200);
        as(user).get("/cluster").then().statusCode(200);

        cluster.removePolicy();
        as(user).get(clusterPath).then().statusCode(200);
    }

    /**
     * The control plane is checked against the resources DSQL names (Service Authorization Reference):
     * each cluster call against the cluster, and CreateCluster and ListClusters against
     * {@code cluster/*} (measured).
     */
    @Test
    void theControlPlaneIsCheckedAgainstTheClusterItNames() {
        String userName = "dsql-" + Long.toString(System.nanoTime(), 36);
        String authorization = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, httpPort, authorization,
                userName);
        EnforcementFixtures.putUserPolicy(httpPort, authorization, userName, "read", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dsql:GetCluster","Resource":"%s"},
                  {"Effect":"Allow","Action":"dsql:ListClusters","Resource":"arn:aws:dsql:%s:%s:cluster/*"}]}"""
                .formatted(cluster.arn(), DsqlClusterFixture.REGION, ACCOUNT));

        as(user).get("/cluster/" + cluster.identifier()).then().statusCode(200);
        as(user).get("/cluster").then().statusCode(200);
        as(user).get("/cluster/abcdefghijklmnopqrstuvwxyz").then().statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        as(user).get("/cluster/" + cluster.identifier() + "/policy").then().statusCode(403);
    }

    /** A control plane request signed with {@code user}'s key. */
    private RequestSpecification as(EnforcementFixtures.UserCredentials user) {
        return given().port(httpPort).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(user.accessKeyId(), DsqlClusterFixture.REGION, "dsql"));
    }
}
