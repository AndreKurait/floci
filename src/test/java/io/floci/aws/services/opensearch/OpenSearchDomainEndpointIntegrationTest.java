package io.floci.aws.services.opensearch;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/**
 * A domain that reports itself no longer processing also reports an endpoint.
 *
 * <p>Covers the two cases with no container behind the domain: the service is mocked, and no Docker
 * daemon is reachable. Both once reported {@code Processing false} alongside {@code Endpoint ""},
 * which AWS never returns, leaving a client that reads the endpoint with an empty string to address.
 */
// One of its tests stands in for a node on an ephemeral port, which it dials while it is bound.
@QuarkusTest
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class OpenSearchDomainEndpointIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/es/aws4_request";
    private static final String DOMAIN = "endpoint-probe";

    @Inject
    OpenSearchService service;

    @AfterEach
    void cleanup() {
        given().header("Authorization", AUTH_HEADER)
            .when().delete("/2021-01-01/opensearch/domain/" + DOMAIN);
    }

    /** The DNS suffix comes from the region's partition, so a China region must not report .com. */
    @Test
    void theEndpointTakesItsDnsSuffixFromThePartition() {
        String domain = "endpoint-cn-probe";
        try {
            given()
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=AKID/20260101/cn-north-1/es/aws4_request")
                .contentType("application/json")
                .body("{\"DomainName\":\"" + domain + "\",\"EngineVersion\":\"OpenSearch_2.11\"}")
            .when()
                .post("/2021-01-01/opensearch/domain")
            .then()
                .statusCode(200)
                .body("DomainStatus.Endpoint", endsWith(".cn-north-1.es.amazonaws.com.cn"));
        } finally {
            given().header("Authorization",
                            "AWS4-HMAC-SHA256 Credential=AKID/20260101/cn-north-1/es/aws4_request")
                .when().delete("/2021-01-01/opensearch/domain/" + domain);
        }
    }

    /** The host a domain has on AWS leads to its node on Floci's own port, whatever the reported endpoint is. */
    @Test
    void aDomainAnswersAtItsAwsHostOnFlocisOwnPort() throws Exception {
        String host = given()
            .header("Authorization", AUTH_HEADER)
            .contentType("application/json")
            .body("{\"DomainName\":\"" + DOMAIN + "\",\"EngineVersion\":\"OpenSearch_2.11\"}")
        .when()
            .post("/2021-01-01/opensearch/domain")
        .then()
            .statusCode(200)
            .extract().path("DomainStatus.Endpoint");
        given().header("Host", host).when().get("/_cluster/health").then().statusCode(503);

        HttpServer node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/", exchange -> {
            byte[] seen = (exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, seen.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(seen);
            }
        });
        node.start();
        try {
            // The simulated domain gets a node.
            service.describeDomain(DOMAIN, "us-east-1").setEndpoint("http://127.0.0.1:" + node.getAddress().getPort());
            given().header("Host", host).body("{\"a\":1}").when().put("/logs/_doc/1?refresh=true")
                .then().statusCode(201).body(equalTo("PUT /logs/_doc/1?refresh=true {\"a\":1}"));
            given().header("Host", host).when().get("/_cluster/health")
                .then().statusCode(201).body(equalTo("GET /_cluster/health "));
        } finally {
            node.stop(0);
        }
    }

    @Test
    void createAndDescribeReportAnEndpointBesideProcessingFalse() {
        given()
            .header("Authorization", AUTH_HEADER)
            .contentType("application/json")
            .body("{\"DomainName\":\"" + DOMAIN + "\",\"EngineVersion\":\"OpenSearch_2.11\"}")
        .when()
            .post("/2021-01-01/opensearch/domain")
        .then()
            .statusCode(200)
            .body("DomainStatus.Processing", is(false))
            .body("DomainStatus.Endpoint", not(emptyString()))
            .body("DomainStatus.Endpoint", startsWith("search-" + DOMAIN + "-"))
            .body("DomainStatus.Endpoint", endsWith(".us-east-1.es.amazonaws.com"));

        String first = given()
            .header("Authorization", AUTH_HEADER)
        .when()
            .get("/2021-01-01/opensearch/domain/" + DOMAIN)
        .then()
            .statusCode(200)
            .body("DomainStatus.Processing", is(false))
            .body("DomainStatus.Endpoint", not(emptyString()))
            .extract().path("DomainStatus.Endpoint");

        // The waiter polls, so the value has to be the same every time.
        given()
            .header("Authorization", AUTH_HEADER)
        .when()
            .get("/2021-01-01/opensearch/domain/" + DOMAIN)
        .then()
            .statusCode(200)
            .body("DomainStatus.Endpoint", is(first));
    }
}
