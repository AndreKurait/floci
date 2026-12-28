package io.floci.aws.services.dsql;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * What a request that makes or changes an Aurora DSQL cluster needs beside its own action, by what it gives the
 * cluster, as the permissions that the API reference lists for CreateCluster and UpdateCluster say.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DsqlRequestActionsIamIntegrationTest {

    private static final String ACCOUNT = DsqlClusterFixture.ACCOUNT;
    private static final String PEER = "arn:aws:dsql:us-east-2:" + ACCOUNT + ":cluster/peerpeerpeerpeerpeerpeer01";
    private static final String OTHER = "arn:aws:dsql:us-west-2:" + ACCOUNT + ":cluster/peerpeerpeerpeerpeerpeer02";
    private static final String BARE = "{\"deletionProtectionEnabled\": false}";

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            dsql:UpdateClusterRecoveryConfiguration | "recoveryPeriodInDays": 7
            dsql:PutMultiRegionProperties | "multiRegionProperties": {"witnessRegion": "us-west-2"}
            dsql:PutMultiRegionProperties | "multiRegionProperties": {"clusters": ["PEER"]}
            dsql:PutWitnessRegion | "multiRegionProperties": {"witnessRegion": "us-west-2"}
            dsql:AddPeerCluster | "multiRegionProperties": {"clusters": ["PEER"]}
            """)
    void aRequestNeedsTheActionOfWhatItGivesTheCluster(String needed, String members) {
        String body = "{\"deletionProtectionEnabled\": false, " + members.replace("PEER", PEER) + "}";
        String without = caller(statement("Allow", "dsql:*", "*") + "," + statement("Deny", needed, "*"));
        String made = post(without, "/cluster", BARE).statusCode(200).extract().path("identifier");
        cleanup.register(() -> delete(made));

        post(without, "/cluster", body).statusCode(403).body(containsString(needed));
        post(without, "/cluster/" + made, body).statusCode(403).body(containsString(needed));
        post(without, "/cluster/" + made, BARE).statusCode(200);

        String with = caller(statement("Allow", "dsql:*", "*"));
        String another = post(with, "/cluster", body).statusCode(200).extract().path("identifier");
        cleanup.register(() -> delete(another));
        post(with, "/cluster/" + made, body).statusCode(200);
    }

    @Test
    void anUpdateNeedsToBeAllowedToRemoveEachPeerThatItNoLongerLists() {
        String mayNotRemoveOther = caller(statement("Allow", "dsql:*", "*") + ","
                + statement("Deny", "dsql:RemovePeerCluster", OTHER));
        String made = post(mayNotRemoveOther, "/cluster", "{\"deletionProtectionEnabled\": false, "
                + clusters(PEER, OTHER) + "}").statusCode(200).extract().path("identifier");
        cleanup.register(() -> delete(made));
        String path = "/cluster/" + made;

        for (String without : List.of(clusters(PEER), clusters())) {
            post(mayNotRemoveOther, path, "{" + without + "}").statusCode(403)
                    .body(containsString("dsql:RemovePeerCluster")).body(containsString(OTHER));
        }
        post(mayNotRemoveOther, path, "{" + clusters(OTHER, PEER) + "}").statusCode(200);
        post(mayNotRemoveOther, path, "{\"multiRegionProperties\": {\"witnessRegion\": \"us-west-2\"}}")
                .statusCode(200);
        post(mayNotRemoveOther, path, "{" + clusters(OTHER) + "}").statusCode(200);

        String linked = given().port(httpPort)
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, DsqlClusterFixture.REGION, "dsql"))
                .get(path).then().statusCode(200).extract().asString();
        assertThat(linked, allOf(containsString(OTHER), not(containsString(PEER))));
    }

    private static String clusters(String... arns) {
        return "\"multiRegionProperties\": {\"clusters\": ["
                + Arrays.stream(arns).map(arn -> "\"" + arn + "\"").collect(Collectors.joining(",")) + "]}";
    }

    /** The access key of a user who may what {@code statements} say. */
    private String caller(String statements) {
        String name = "dsql-" + Long.toString(System.nanoTime(), 36);
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, httpPort, iam, name);
        EnforcementFixtures.putUserPolicy(httpPort, iam, name, "clusters",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return user.accessKeyId();
    }

    private ValidatableResponse post(String accessKeyId, String path, String body) {
        return given().port(httpPort).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, DsqlClusterFixture.REGION, "dsql"))
                .body(body).post(path).then();
    }

    private void delete(String identifier) {
        given().port(httpPort)
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, DsqlClusterFixture.REGION, "dsql"))
                .delete("/cluster/" + identifier).then().statusCode(200);
    }
}
