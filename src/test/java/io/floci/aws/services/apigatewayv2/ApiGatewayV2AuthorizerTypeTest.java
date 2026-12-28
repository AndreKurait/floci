package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.apigatewayv2.RouteAuthorizerIdResponseTest.createJwtAuthorizer;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/** An HTTP API takes JWT and REQUEST authorizers and a WebSocket API REQUEST ones; every other type is refused. */
@QuarkusTest
class ApiGatewayV2AuthorizerTypeTest {

    private static final String MISSING = "Invalid request input. CreateAuthorizer input is missing authorizer type.";
    private static final String HTTP =
            "Invalid authorizer type. Only JWT authorizer type is supported on HTTP protocol Apis.";
    private static final String WEBSOCKET =
            "Invalid authorizer type. Only REQUEST authorizer type is supported on WEBSOCKET protocol Apis.";

    @ParameterizedTest
    @CsvSource({"HTTP,TOKEN", "HTTP,jwt", "HTTP,", "WEBSOCKET,TOKEN", "WEBSOCKET,JWT", "WEBSOCKET,request"})
    void anAuthorizerOfAnotherTypeIsNotMade(String protocol, String type) {
        String api = createApi(protocol);
        Map<String, Object> request = new HashMap<>(Map.of("name", "gate",
                "identitySource", List.of("$request.header.Authorization")));
        if (type != null) {
            request.put("authorizerType", type);
        }

        given().contentType(ContentType.JSON).body(request)
                .when().post("/v2/apis/" + api + "/authorizers")
                .then().statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo(!"TOKEN".equals(type) && !"JWT".equals(type) ? MISSING
                        : "HTTP".equals(protocol) ? HTTP : WEBSOCKET));

        given().when().get("/v2/apis/" + api + "/authorizers").then().statusCode(200).body("items", empty());
    }

    @Test
    void anUpdateToAnotherTypeLeavesTheAuthorizerAsItWas() {
        String api = createApi("HTTP");
        String authorizer = "/v2/apis/" + api + "/authorizers/" + createJwtAuthorizer(api);
        for (String type : List.of("TOKEN", "jwt")) {
            given().contentType(ContentType.JSON).body(Map.of("name", "changed", "authorizerType", type))
                    .when().patch(authorizer)
                    .then().statusCode(400).body("message", equalTo(HTTP));
        }

        given().when().get(authorizer).then().statusCode(200)
                .body("name", equalTo("jwt-authz")).body("authorizerType", equalTo("JWT"));
    }

    private static String createApi(String protocol) {
        return given().contentType(ContentType.JSON)
                .body(Map.of("name", "authorizer-type", "protocolType", protocol,
                        "routeSelectionExpression", "HTTP".equals(protocol) ? "$request.method $request.path"
                                : "$request.body.action"))
                .when().post("/v2/apis")
                .then().statusCode(201).extract().path("apiId");
    }
}
