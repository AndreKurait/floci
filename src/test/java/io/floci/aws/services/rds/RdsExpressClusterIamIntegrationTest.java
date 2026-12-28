package io.floci.aws.services.rds;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RdsRequests.deleteDatabases;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;

/**
 * CreateDBCluster with {@code WithExpressConfiguration} also makes a DB instance and starts the cluster on its internet
 * access gateway, so its caller needs rds:CreateDBInstance and rds:EnableInternetAccessGateway where the request names
 * neither. Refused, it makes nothing.
 */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class RdsExpressClusterIamIntegrationTest {

    private static final String ADMIN = "000000000000";
    private static final String ARN = "arn:aws:rds:us-east-1:000000000000:";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String cluster = uniqueName("express-iam");
    private final String writer = cluster + "-instance-1";

    @AfterEach
    void deleteThem() {
        deleteDatabases(ADMIN, List.of(writer), List.of(cluster));
    }

    @ParameterizedTest
    @CsvSource({"rds:CreateDBCluster,", "rds:CreateDBInstance,", "rds:EnableInternetAccessGateway,",
            "rds:EnableInternetAccessGateway,true", "rds:EnableVpcNetworking,true",
            "rds:DisableInternetAccessGateway,true"})
    void anExpressConfigurationNeedsWhatItSetsUp(String missing, Boolean inVpc) {
        String user = caller(Stream.of("rds:CreateDBCluster", "rds:CreateDBInstance",
                        "rds:EnableInternetAccessGateway", "rds:EnableVpcNetworking",
                        "rds:DisableInternetAccessGateway")
                .filter(action -> !action.equals(missing)).map(action -> statement("Allow", action, "*")).toList());

        create(user, inVpc != null).statusCode(403).body(containsString("not authorized to perform: " + missing));

        rds("DescribeDBClusters", ADMIN).formParam("DBClusterIdentifier", cluster).post("/").then().statusCode(404);
        rds("DescribeDBInstances", ADMIN).formParam("DBInstanceIdentifier", writer).post("/").then().statusCode(404);
    }

    @Test
    void theRightsAreForTheClusterAndItsWriter() {
        create(caller(List.of(statement("Allow", "rds:CreateDBCluster", "*"),
                statement("Allow", "rds:EnableInternetAccessGateway", ARN + "cluster:" + cluster),
                statement("Allow", "rds:CreateDBInstance", ARN + "db:another"),
                statement("Allow", "rds:CreateDBInstance", ARN + "cluster:" + cluster)))).statusCode(403)
                .body(containsString(ARN + "db:" + writer));

        create(caller(List.of(statement("Allow", "rds:CreateDBCluster", "*"),
                statement("Allow", "rds:EnableInternetAccessGateway", ARN + "cluster:" + cluster),
                statement("Allow", "rds:CreateDBInstance", ARN + "db:" + writer),
                statement("Allow", "rds:CreateDBInstance", ARN + "cluster:" + cluster)))).statusCode(200);
    }

    /** What the request names is asked for as its keys say, so a condition on its tags still holds. */
    @Test
    void theRequestIsNotAskedForAgainWithoutItsTags() {
        String user = caller(List.of("""
                {"Effect":"Allow","Action":"rds:CreateDBCluster","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"red"}}}""",
                statement("Allow", "rds:AddTagsToResource", "*"), statement("Allow", "rds:CreateDBInstance", "*"),
                statement("Allow", "rds:EnableInternetAccessGateway", "*")));

        create(user).statusCode(403);
        rds("CreateDBCluster", user).formParam("DBClusterIdentifier", cluster).formParam("Engine", "aurora-postgresql")
                .formParam("WithExpressConfiguration", "true").formParam("Tags.Tag.1.Key", "team")
                .formParam("Tags.Tag.1.Value", "red").post("/").then().statusCode(200);
    }

    private ValidatableResponse create(String accessKey) {
        return create(accessKey, false);
    }

    private ValidatableResponse create(String accessKey, boolean inVpc) {
        RequestSpecification request = rds("CreateDBCluster", accessKey).formParam("DBClusterIdentifier", cluster)
                .formParam("Engine", "aurora-postgresql").formParam("WithExpressConfiguration", "true");
        if (inVpc) {
            request.formParam("EnableVPCNetworking", "true").formParam("EnableInternetAccessGateway", "false");
        }
        return request.post("/").then();
    }

    private String caller(List<String> statements) {
        String name = uniqueName("express-iam-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), name, "p",
                policyOf(String.join(",", statements)));
        return key;
    }
}
