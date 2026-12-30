package io.floci.aws.services.s3;

import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class S3WebsiteRoutingRulesIntegrationTest {

    private static final String INDEX = "<IndexDocument><Suffix>index.html</Suffix></IndexDocument>";
    private static final String MISSING_TO_FALLBACK = "<RoutingRules><RoutingRule><Condition>"
            + "<HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals></Condition><Redirect>"
            + "<ReplaceKeyWith>fallback.html</ReplaceKeyWith><HttpRedirectCode>302</HttpRedirectCode></Redirect>"
            + "</RoutingRule></RoutingRules>";
    private static final String DOCS_TO_DOCUMENTS = "<RoutingRules><RoutingRule><Condition>"
            + "<KeyPrefixEquals>docs/</KeyPrefixEquals></Condition><Redirect>"
            + "<ReplaceKeyPrefixWith>documents/</ReplaceKeyPrefixWith></Redirect></RoutingRule></RoutingRules>";

    @Inject
    S3Service s3Service;

    @Test
    void aRuleForA404RedirectsOnlyMissingKeys() {
        String bucket = websiteBucket("routing-rules-missing", INDEX
                + "<ErrorDocument><Key>error.html</Key></ErrorDocument>" + MISSING_TO_FALLBACK);
        put(bucket, "page.html");
        put(bucket, "error.html");

        String fallback = "http://" + websiteHost(bucket) + "/fallback.html";
        website(bucket).get("/missing.html").then().statusCode(302).header("Location", equalTo(fallback));
        website(bucket).head("/missing.html").then().statusCode(302).header("Location", equalTo(fallback));
        website(bucket).get("/missing/").then().statusCode(302).header("Location", equalTo(fallback));
        website(bucket).get("/page.html").then().statusCode(200).body(equalTo("page.html"));
    }

    @Test
    void aRuleForAPrefixRedirectsBeforeTheKeyIsLookedUp() {
        String bucket = websiteBucket("routing-rules-prefix", INDEX + DOCS_TO_DOCUMENTS);
        put(bucket, "docs/a.html");

        String moved = "http://" + websiteHost(bucket) + "/documents/";
        website(bucket).get("/docs/a.html").then().statusCode(301).header("Location", equalTo(moved + "a.html"));
        website(bucket).head("/docs/a.html").then().statusCode(301).header("Location", equalTo(moved + "a.html"));
        website(bucket).get("/docs/").then().statusCode(301).header("Location", equalTo(moved));
        website(bucket).get("/other.html").then().statusCode(404);
    }

    @Test
    void aRuleCanNameAnotherHostAndProtocol() {
        String bucket = websiteBucket("routing-rules-host", INDEX + "<RoutingRules><RoutingRule><Redirect>"
                + "<Protocol>https</Protocol><HostName>example.com</HostName></Redirect></RoutingRule></RoutingRules>");

        website(bucket).get("/a/b.html").then()
                .statusCode(301).header("Location", equalTo("https://example.com/a/b.html"));
        website(bucket).get("/").then().statusCode(301).header("Location", equalTo("https://example.com/"));
    }

    @Test
    void theRulesDoNotApplyToTheRestEndpoint() {
        String bucket = websiteBucket("routing-rules-rest", INDEX + DOCS_TO_DOCUMENTS);
        put(bucket, "docs/a.html");

        given().redirects().follow(false).get("/" + bucket + "/docs/a.html").then()
                .statusCode(200).body(equalTo("docs/a.html"));
    }

    @Test
    void theConfigurationIsAnsweredWithItsRules() {
        String bucket = websiteBucket("routing-rules-get", INDEX + DOCS_TO_DOCUMENTS);

        given().queryParam("website", "").get("/" + bucket).then()
                .statusCode(200).body(containsString(INDEX + DOCS_TO_DOCUMENTS));
    }

    @Test
    void aRefusedConfigurationLeavesTheStoredOne() {
        String bucket = websiteBucket("routing-rules-refused", INDEX + DOCS_TO_DOCUMENTS);

        putWebsite(bucket, INDEX + "<RoutingRules><RoutingRule><Redirect><Protocol>ftp</Protocol></Redirect>"
                + "</RoutingRule></RoutingRules>").statusCode(400)
                .body("Error.Code", equalTo("InvalidRequest"))
                .body("Error.Message", equalTo("Invalid protocol, protocol can be http or https. If not defined the "
                        + "protocol will be selected automatically."));
        putWebsite(bucket, DOCS_TO_DOCUMENTS).statusCode(400)
                .body("Error.Code", equalTo("InvalidArgument"))
                .body("Error.Message", equalTo("A value for IndexDocument Suffix must be provided if "
                        + "RedirectAllRequestsTo is empty"))
                .body("Error.ArgumentName", equalTo("IndexDocument"))
                .body("Error.ArgumentValue", equalTo("null"));

        given().queryParam("website", "").get("/" + bucket).then()
                .statusCode(200).body(containsString(DOCS_TO_DOCUMENTS));
    }

    @Test
    void aMissingBucketIsAnsweredBeforeItsConfiguration() {
        putWebsite("routing-rules-absent", DOCS_TO_DOCUMENTS).statusCode(404)
                .body("Error.Code", equalTo("NoSuchBucket"));
    }

    /** An earlier version stored a stack's rules without their conditions, so they must not redirect every request. */
    @Test
    void theRulesAnEarlierVersionStoredAreAnsweredButNotApplied() {
        String bucket = websiteBucket("routing-rules-earlier", INDEX);
        put(bucket, "page.html");
        WebsiteConfiguration earlier = new WebsiteConfiguration("index.html", null);
        earlier.setRoutingRulesXml(DOCS_TO_DOCUMENTS);
        s3Service.putBucketWebsite(bucket, earlier);

        website(bucket).get("/docs/a.html").then().statusCode(404);
        website(bucket).get("/page.html").then().statusCode(200).body(equalTo("page.html"));
        given().queryParam("website", "").get("/" + bucket).then()
                .statusCode(200).body(containsString(INDEX + DOCS_TO_DOCUMENTS));
    }

    private static String websiteBucket(String bucket, String configuration) {
        given().put("/" + bucket).then().statusCode(200);
        putWebsite(bucket, configuration).statusCode(200);
        return bucket;
    }

    private static ValidatableResponse putWebsite(String bucket, String configuration) {
        return given().queryParam("website", "").contentType("application/xml")
                .body("<WebsiteConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" + configuration
                        + "</WebsiteConfiguration>")
                .put("/" + bucket).then();
    }

    private static void put(String bucket, String key) {
        given().contentType("text/html").body(key).put("/" + bucket + "/" + key).then().statusCode(200);
    }

    private static RequestSpecification website(String bucket) {
        return given().header("Host", websiteHost(bucket)).redirects().follow(false);
    }

    private static String websiteHost(String bucket) {
        return bucket + ".s3-website-us-east-1.localhost:" + RestAssured.port;
    }
}
