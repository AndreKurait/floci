package io.floci.aws.services.codeartifact;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * A Maven, NuGet or Cargo client reaches a repository only with a live token of the repository's
 * domain. The repository is never created: a request whose token is taken ends in 404, and no
 * format's server is started.
 */
@QuarkusTest
class CodeArtifactEndpointTokenIntegrationTest {

    private static final String AUTH = auth("731000000293", "codeartifact");
    private static final String BASIC = "Basic realm=\"floci-codeartifact\"";

    private final String domain = uniqueName("tokens");
    private final String otherDomain = uniqueName("other-tokens");

    @BeforeEach
    void createDomains() {
        for (String name : new String[] {domain, otherDomain}) {
            given().contentType("application/json").header("Authorization", AUTH).body("{}")
                    .post("/v1/domain?domain=" + name).then().statusCode(200);
        }
    }

    @AfterEach
    void deleteDomains() {
        for (String name : new String[] {domain, otherDomain}) {
            given().header("Authorization", AUTH).delete("/v1/domain?domain=" + name).then().statusCode(200);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "GET, maven, com/example/app/1.0/app-1.0.jar",
        "HEAD, maven, com/example/app/1.0/app-1.0.jar",
        "PUT, maven, com/example/app/1.0/app-1.0.jar",
        "GET, nuget, v3/index.json",
        "GET, nuget, v3/package/app/index.json",
        "GET, nuget, v3/package/app/1.0.0/app.1.0.0.nupkg",
        "PUT, nuget, api/v2/package",
        "GET, cargo, config.json",
        "GET, cargo, ap/p1/app1",
        "PUT, cargo, api/v1/crates/new",
    })
    void aRequestWithoutALiveTokenOfTheDomainIsRefused(Method method, String format, String path) {
        String url = "/codeartifact/" + format + "/" + domain + "/packages/" + path;

        assertRefused(request(method, url, null), format);
        assertRefused(request(method, url, "not-a-real-token"), format);
        assertRefused(request(method, url, tokenOf(otherDomain)), format);

        request(method, url, tokenOf(domain)).statusCode(404);
    }

    /** A real cargo client's token has no HTTP scheme, so its endpoint names none to answer with. */
    private static void assertRefused(ValidatableResponse response, String format) {
        response.statusCode(401)
                .header("WWW-Authenticate", format.equals("cargo") ? nullValue() : equalTo(BASIC));
    }

    private static ValidatableResponse request(Method method, String url, String token) {
        RequestSpecification request = given();
        if (token != null) {
            request.header("Authorization", token);
        }
        if (method == Method.PUT) {
            request.contentType("application/octet-stream").body("package".getBytes(StandardCharsets.UTF_8));
        }
        return request.when().request(method, url).then();
    }

    private static String tokenOf(String domain) {
        return given().header("Authorization", AUTH).post("/v1/authorization-token?domain=" + domain)
                .then().statusCode(200).extract().path("authorizationToken");
    }
}
