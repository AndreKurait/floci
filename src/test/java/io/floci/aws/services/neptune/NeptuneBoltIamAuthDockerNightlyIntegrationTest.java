package io.floci.aws.services.neptune;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.neptune.proxy.NeptuneTestSigner;
import io.floci.aws.testing.BoundedClose;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A Neo4j cluster with IAM database authentication on lets in only a Bolt sign-in signed as Neptune's are, its
 * credentials the headers of a signed {@code GET /opencypher}; {@code AuthTokens.none()} is refused. Before the proxy
 * read the sign-in, an unsigned driver ran queries on it.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class NeptuneBoltIamAuthDockerNightlyIntegrationTest {

    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=test/20260516/us-east-1/neptune/aws4_request, "
            + "SignedHeaders=content-type;host, Signature=test";
    private static final Pattern PORT = Pattern.compile("<Port>(\\d+)</Port>");
    private static final String CLUSTER = "it-neptune-bolt-iam";

    @Test
    void anUnsignedDriverIsRefusedAndASignedOneRunsQueries() {
        String created = given().header("Authorization", AUTH).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateDBCluster").formParam("DBClusterIdentifier", CLUSTER)
                .formParam("Engine", "neptune").formParam("EnableIAMDatabaseAuthentication", "true")
                .when().post("/").then().statusCode(200).extract().asString();
        Matcher port = PORT.matcher(created);
        port.find();
        int boltPort = Integer.parseInt(port.group(1));
        try {
            try (Driver unsigned = BoundedClose.driver("bolt://localhost:" + boltPort, AuthTokens.none())) {
                assertThrows(Exception.class, unsigned::verifyConnectivity, "AuthTokens.none() is refused");
            }
            try (Driver signed = BoundedClose.driver("bolt://localhost:" + boltPort, signedToken(boltPort));
                 Session session = signed.session()) {
                assertEquals(1L, session.run("RETURN 1 AS n").single().get("n").asLong());
            }
        } finally {
            given().header("Authorization", AUTH).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteDBCluster").formParam("DBClusterIdentifier", CLUSTER)
                    .formParam("SkipFinalSnapshot", "true").when().post("/");
        }
    }

    /** A basic token whose credentials are the headers of a signed {@code GET /opencypher}, as Neptune's guide makes. */
    private static AuthToken signedToken(int port) {
        Map<String, String> credentials = new LinkedHashMap<>(new NeptuneTestSigner().sign("GET",
                "localhost:" + port, "/opencypher", null));
        credentials.put("HttpMethod", "GET");
        return AuthTokens.basic("username", JacksonConfig.jsonMapper().writeValueAsString(credentials), "realm");
    }
}
