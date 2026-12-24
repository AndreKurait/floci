package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.concurrent.ExecutionException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A client connects through a {@code $connect} route that requires an API key only with a key of the stage's usage plan. */
@QuarkusTest
class WebSocketConnectApiKeyIntegrationTest {

    @TestHTTPResource("/")
    URI baseUri;

    @Test
    void onlyAClientWithAKeyOfTheStagesUsagePlanConnects() throws Exception {
        String apiId = create("/v2/apis", "apiId", """
                {"name":"ws-api-key","protocolType":"WEBSOCKET","routeSelectionExpression":"$request.body.action"}""");
        create("/v2/apis/" + apiId + "/stages", "stageName", "{\"stageName\":\"test\"}");
        String routeId = create("/v2/apis/" + apiId + "/routes", "routeId",
                "{\"routeKey\":\"$connect\",\"apiKeyRequired\":true}");
        given().when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200).body("apiKeyRequired", equalTo(true));
        String keyValue = "ws-api-key-value-0123456789";
        String keyId = create("/apikeys", "id",
                "{\"name\":\"ws-api-key\",\"enabled\":true,\"value\":\"" + keyValue + "\"}");
        String planId = create("/usageplans", "id",
                "{\"name\":\"ws-api-key\",\"apiStages\":[{\"apiId\":\"" + apiId + "\",\"stage\":\"test\"}]}");
        assertRefused(apiId, keyValue);

        create("/usageplans/" + planId + "/keys", "id", "{\"keyId\":\"" + keyId + "\",\"keyType\":\"API_KEY\"}");

        assertRefused(apiId, "ws-api-key-another-0123456789");
        WebSocket connected = connect(apiId, keyValue);
        assertFalse(connected.isOutputClosed());
        WebSocketTestSupport.closeAndAwait(connected);
    }

    private void assertRefused(String apiId, String keyValue) {
        ExecutionException refused = assertThrows(ExecutionException.class, () -> connect(apiId, keyValue));
        HttpResponse<?> response =
                assertInstanceOf(WebSocketHandshakeException.class, refused.getCause()).getResponse();
        assertEquals(403, response.statusCode());
        assertEquals("Forbidden", JsonPath.from(String.valueOf(response.body())).getString("message"));
    }

    private WebSocket connect(String apiId, String keyValue) throws Exception {
        return WebSocketTestSupport.connectWebSocketWithHeader(baseUri, apiId, "test", "x-api-key", keyValue,
                new WebSocket.Listener() { });
    }

    private static String create(String path, String id, String body) {
        return given().contentType(ContentType.JSON).body(body).when().post(path)
                .then().statusCode(201).extract().path(id);
    }
}
