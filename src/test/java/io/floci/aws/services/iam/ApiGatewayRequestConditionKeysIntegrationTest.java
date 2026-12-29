package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ApiGatewayException;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.ApiGatewayV2Exception;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * API Gateway's own keys on what a management request carries ({@code apigateway:Request/...}), which the Service
 * Reference lists on the resource types the HTTP-method actions act on, read from the member that holds each in the
 * operations the Service Authorization Reference says it is available during: v1's CreateRestApi and v2's CreateApi
 * {@code disableExecuteApiEndpoint}, v1's PutMethod and v2's CreateRoute {@code apiKeyRequired}, and both APIs'
 * CreateDeployment {@code stageName}. On an operation both APIs serve, a member only one API's request carries is read
 * in a request of that API alone (v2's CreateAuthorizer {@code authorizerType} and v1's {@code type}), as the
 * request's route tells the API, or its {@code X-Amz-Target}, which only v2 is served by. A v1 update gives the values
 * its patch operations leave, and an import those of what its definition makes. And those on what an updated or
 * deleted resource is before the call ({@code apigateway:Resource/...}). The request condition key table gives each
 * from the vendored tables and botocore.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayRequestConditionKeysIntegrationTest {

    private static final String ADMIN = "test";
    private static final String AUTHORIZER_URI = "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
            + "arn:aws:lambda:us-east-1:000000000000:function:authorizer/invocations";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each user's access key, by user name. */
    private final Map<String, UserCredentials> keys = new HashMap<>();

    @Test
    void aRestApiCreatedWithoutItsDefaultEndpointIsCheckedWithDisableExecuteApiEndpoint() {
        String user = user("apigw-keys-disable");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "Bool",
                "apigateway:Request/DisableExecuteApiEndpoint", "true"));

        refused(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\",\"disableExecuteApiEndpoint\":true}"));
        created(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\",\"disableExecuteApiEndpoint\":false}"),
                "/restapis/");
        // A request leaving the member out gives the key as false.
        created(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\"}"), "/restapis/");

        refused(send(user, "POST", "/v2/apis", "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\","
                + "\"disableExecuteApiEndpoint\":true}"));
        created(send(user, "POST", "/v2/apis", "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\","
                + "\"disableExecuteApiEndpoint\":false}"), "/v2/apis/", "apiId");
    }

    /**
     * The policy AWS's guide has for HTTP APIs, on REST APIs too: "When a user attempts to create or import an API, the
     * DisableExecuteApiEndpoint condition key is always populated", so one that says nothing of its default endpoint is
     * refused as well.
     */
    @Test
    void anApiIsMadeOnlyWithItsDefaultEndpointDisabled() {
        String user = user("apigw-keys-default-endpoint");
        policy(user, """
                {"Effect":"Allow","Action":["apigateway:PATCH","apigateway:POST","apigateway:PUT"],
                 "Resource":["arn:aws:apigateway:us-east-1::/restapis","arn:aws:apigateway:us-east-1::/restapis/*",
                  "arn:aws:apigateway:us-east-1::/apis","arn:aws:apigateway:us-east-1::/apis/*"],
                 "Condition":{"BoolIfExists":{"apigateway:Request/DisableExecuteApiEndpoint":true}}},
                {"Effect":"Deny","Action":["apigateway:PATCH","apigateway:POST","apigateway:PUT"],
                 "Resource":["arn:aws:apigateway:us-east-1::/apis/*/*"]}""");
        String rest = "{\"name\":\"" + name() + "\"%s}";
        String http = "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\"%s}";
        String disabled = ",\"disableExecuteApiEndpoint\":%s";

        refused(send(user, "POST", "/restapis", rest.formatted("")));
        refused(send(user, "POST", "/restapis", rest.formatted(disabled.formatted(false))));
        created(send(user, "POST", "/restapis", rest.formatted(disabled.formatted(true))), "/restapis/");
        refused(send(user, "POST", "/v2/apis", http.formatted("")));
        refused(send(user, "POST", "/v2/apis", http.formatted(disabled.formatted(false))));
        created(send(user, "POST", "/v2/apis", http.formatted(disabled.formatted(true))), "/v2/apis/", "apiId");

        // An import that says nothing makes one with its endpoint, and a reimport leaves the one there is.
        String silent = definition("");
        String closing = silent.replaceFirst("\\{", "{\"servers\":[{\"url\":\"/\","
                + "\"x-amazon-apigateway-endpoint-configuration\":{\"disableExecuteApiEndpoint\":true}}],");
        String opening = closing.replace("Endpoint\":true", "Endpoint\":false");
        refused(send(user, "POST", "/restapis?mode=import", silent));
        refused(send(user, "POST", "/restapis?mode=import", opening));
        String restApi = "/restapis/" + created(send(user, "POST", "/restapis?mode=import", closing), "/restapis/");
        refused(send(user, "PUT", restApi, opening));
        send(user, "PUT", restApi, silent).statusCode(200).body("disableExecuteApiEndpoint", equalTo(true));
        refused(send(user, "PUT", "/v2/apis", silent));
        refused(send(user, "PUT", "/v2/apis", opening));
        String httpApi = "/v2/apis/" + created(send(user, "PUT", "/v2/apis", closing), "/v2/apis/", "apiId");
        refused(send(user, "PUT", httpApi, opening));
        send(user, "PUT", httpApi, silent).statusCode(201).body("disableExecuteApiEndpoint", equalTo(true));
    }

    @Test
    void aMethodOrRouteIsCheckedWithWhetherItRequiresAnApiKey() {
        String restApiId = createRestApi();
        String rootId = given().header("Authorization", auth(ADMIN, "apigateway"))
                .get("/restapis/" + restApiId + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String apiId = createWebSocketApi();
        String user = user("apigw-keys-apikey");
        policy(user, allowWhen("apigateway:PUT", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired", "true")
                + "," + allowWhen("apigateway:POST", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired",
                "true"));

        String method = "/restapis/" + restApiId + "/resources/" + rootId + "/methods/";
        refused(send(user, "PUT", method + "GET", "{\"authorizationType\":\"NONE\",\"apiKeyRequired\":false}"));
        send(user, "PUT", method + "POST", "{\"authorizationType\":\"NONE\",\"apiKeyRequired\":true}")
                .statusCode(201);

        refused(send(user, "POST", "/v2/apis/" + apiId + "/routes",
                "{\"routeKey\":\"open\",\"apiKeyRequired\":false}"));
        send(user, "POST", "/v2/apis/" + apiId + "/routes", "{\"routeKey\":\"keyed\",\"apiKeyRequired\":true}")
                .statusCode(201);
    }

    /**
     * The calls each API's SDK client sends carry the members as its model names them on the wire, v2's
     * {@code ApiKeyRequired} and {@code DisableExecuteApiEndpoint} as {@code apiKeyRequired} and
     * {@code disableExecuteApiEndpoint}, and are checked with the keys they give.
     */
    @Test
    void anSdkClientsCallsAreCheckedWithTheKeysTheyCarry() {
        String restApiId = createRestApi();
        String rootId = given().header("Authorization", auth(ADMIN, "apigateway"))
                .get("/restapis/" + restApiId + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String apiId = createWebSocketApi();
        String user = user("apigw-keys-sdk");
        policy(user, allowWhen("apigateway:PUT", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired", "true")
                + "," + allowWhen("apigateway:POST", "ForAllValues:Bool", "apigateway:Request/ApiKeyRequired",
                "true") + "," + denyWhen("apigateway:POST", "Bool", "apigateway:Request/DisableExecuteApiEndpoint",
                "true"));
        UserCredentials credentials = keys.get(user);

        try (ApiGatewayClient v1 = AwsTestClients.create(ApiGatewayClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            assertEquals(403, assertThrows(ApiGatewayException.class, () -> v1.putMethod(request -> request
                    .restApiId(restApiId).resourceId(rootId).httpMethod("GET").authorizationType("NONE")
                    .apiKeyRequired(false))).statusCode());
            v1.putMethod(request -> request.restApiId(restApiId).resourceId(rootId).httpMethod("POST")
                    .authorizationType("NONE").apiKeyRequired(true));
        }
        try (ApiGatewayV2Client v2 = AwsTestClients.create(ApiGatewayV2Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            assertEquals(403, assertThrows(ApiGatewayV2Exception.class, () -> v2.createRoute(request -> request
                    .apiId(apiId).routeKey("open").apiKeyRequired(false))).statusCode());
            v2.createRoute(request -> request.apiId(apiId).routeKey("keyed").apiKeyRequired(true));

            assertEquals(403, assertThrows(ApiGatewayV2Exception.class, () -> v2.createApi(request -> request
                    .name(name()).protocolType("HTTP").disableExecuteApiEndpoint(true))).statusCode());
            String created = v2.createApi(request -> request.name(name()).protocolType("HTTP")
                    .disableExecuteApiEndpoint(false)).apiId();
            cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                    .delete("/v2/apis/" + created));
        }
    }

    @Test
    void aDeploymentIsCheckedWithTheStageItCreatesInEitherApi() {
        String restApiId = createRestApi();
        String apiId = createHttpApi();
        String user = user("apigw-keys-stage");
        policy(user, allowWhen("apigateway:POST", "StringEquals", "apigateway:Request/StageName", "dev"));

        refused(send(user, "POST", "/restapis/" + restApiId + "/deployments", "{\"stageName\":\"prod\"}"));
        send(user, "POST", "/restapis/" + restApiId + "/deployments", "{\"stageName\":\"dev\"}")
                .statusCode(not(403));

        refused(send(user, "POST", "/v2/apis/" + apiId + "/deployments", "{\"stageName\":\"prod\"}"));
        send(user, "POST", "/v2/apis/" + apiId + "/deployments", "{\"stageName\":\"dev\"}").statusCode(not(403));
    }

    /**
     * v2's CreateAuthorizer carries the authorizer's type as {@code authorizerType} and v1's as {@code type}, so a v1
     * request adding an {@code authorizerType} is checked with its {@code type} alone.
     */
    @Test
    void anAuthorizerIsCheckedWithItsTypeInARequestOfTheApiCarryingIt() {
        String restApiId = createRestApi();
        String apiId = createHttpApi();
        String user = user("apigw-keys-authorizer");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "ForAnyValue:StringEquals",
                "apigateway:Request/AuthorizerType", "REQUEST"));

        refused(send(user, "POST", "/v2/apis/" + apiId + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"authorizerType\":\"REQUEST\",\"authorizerUri\":\"" + AUTHORIZER_URI + "\","
                + "\"authorizerPayloadFormatVersion\":\"2.0\","
                + "\"identitySource\":[\"$request.header.Authorization\"]}"));
        send(user, "POST", "/v2/apis/" + apiId + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"authorizerType\":\"JWT\",\"identitySource\":[\"$request.header.Authorization\"],"
                + "\"jwtConfiguration\":{\"audience\":[\"app\"],\"issuer\":\"https://issuer.example.com\"}}")
                .statusCode(not(403));

        String authorizer = "{\"name\":\"" + name() + "\",\"type\":\"%s\",\"authorizerUri\":\"" + AUTHORIZER_URI + "\","
                + "\"identitySource\":\"method.request.header.Authorization\",\"authorizerType\":\"%s\"}";
        refused(send(user, "POST", "/restapis/" + restApiId + "/authorizers",
                authorizer.formatted("REQUEST", "TOKEN")));
        String id = send(user, "POST", "/restapis/" + restApiId + "/authorizers",
                authorizer.formatted("TOKEN", "REQUEST")).statusCode(201).extract().path("id");

        policy(user, allow("apigateway:PATCH") + "," + denyWhen("apigateway:PATCH", "ForAnyValue:StringEquals",
                "apigateway:Request/AuthorizerType", "REQUEST"));
        String authorizers = "/restapis/" + restApiId + "/authorizers/" + id;
        refused(send(user, "PATCH", authorizers, patch(replace("/type", "REQUEST"))));
        send(user, "PATCH", authorizers, patch(replace("/type", "TOKEN"))).statusCode(200);
    }

    @Test
    void aRestApiIsCheckedWithTheNameItGets() {
        String user = user("apigw-keys-name");
        String name = name();
        policy(user, allowWhen("apigateway:POST", "StringEquals", "apigateway:Request/ApiName", name) + ","
                + allowWhen("apigateway:PATCH", "StringEquals", "apigateway:Request/ApiName", name));

        refused(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\"}"));
        String id = created(send(user, "POST", "/restapis", "{\"name\":\"" + name + "\"}"), "/restapis/");
        String api = "/restapis/" + id;
        refused(send(user, "PATCH", api, patch(replace("/name", name()))));
        refused(send(user, "PATCH", api, patch(replace("/name", name), replace("/name", name()))));
        refused(send(user, "PATCH", api, patch(replace("/description", "d"))));
        send(user, "PATCH", api, patch(replace("/name", name))).statusCode(200);

        refused(send(user, "POST", "/v2/apis", "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\"}"));
        created(send(user, "POST", "/v2/apis", "{\"name\":\"" + name + "\",\"protocolType\":\"HTTP\"}"),
                "/v2/apis/", "apiId");
    }

    /** API Gateway's guide has a policy allow private APIs alone by this key, with {@code ForAllValues}. */
    @Test
    void aRestApiIsCheckedWithItsEndpointTypeAndSecurityPolicy() {
        String user = user("apigw-keys-type");
        String api = "/restapis/" + createRestApi();
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEquals",
                "apigateway:Request/EndpointType", "REGIONAL") + "," + denyWhen("apigateway:*",
                "ForAnyValue:StringEquals", "apigateway:Request/SecurityPolicy", "TLS_1_0"));
        String create = "{\"name\":\"" + name() + "\",\"endpointConfiguration\":{\"types\":[\"%s\"]}}";

        refused(send(user, "POST", "/restapis", create.formatted("REGIONAL")));
        created(send(user, "POST", "/restapis", create.formatted("PRIVATE")), "/restapis/");
        send(user, "POST", "/restapis", create.formatted("regional")).statusCode(400);
        refused(send(user, "POST", "/restapis", "{\"name\":\"" + name() + "\",\"securityPolicy\":\"TLS_1_0\"}"));

        refused(send(user, "PATCH", api, patch(replace("/endpointConfiguration/types/REGIONAL", "REGIONAL"))));
        send(user, "PATCH", api, patch(replace("/endpointConfiguration/types/REGIONAL", "PRIVATE"))).statusCode(200);
        refused(send(user, "PATCH", api, patch(replace("/securityPolicy", "TLS_1_0"))));
        send(user, "PATCH", api, patch(replace("/securityPolicy", "TLS_1_2"))).statusCode(200);
    }

    /**
     * An HTTP API's default endpoint is on or off as the key said it would be: a text is read as the key reads it, and
     * a value the key holds nothing for, which passes a Deny on {@code false}, is refused.
     */
    @Test
    void anHttpApiHasItsDefaultEndpointOnlyAsTheKeySaidIt() {
        String user = user("apigw-keys-v2-endpoint");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "Bool",
                "apigateway:Request/DisableExecuteApiEndpoint", "false"));
        String api = "{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\"%s}";

        refused(send(user, "POST", "/v2/apis", api.formatted("")));
        refused(send(user, "POST", "/v2/apis", api.formatted(",\"disableExecuteApiEndpoint\":\"\"")));
        refused(send(user, "POST", "/v2/apis", api.formatted(",\"disableExecuteApiEndpoint\":\"no\"")));
        for (String value : List.of("0", "1", "\"maybe\"")) {
            send(user, "POST", "/v2/apis", api.formatted(",\"disableExecuteApiEndpoint\":" + value))
                    .statusCode(400).body(containsString("disableExecuteApiEndpoint: expected true or false"));
        }
        created(send(user, "POST", "/v2/apis", api.formatted(",\"disableExecuteApiEndpoint\":\"yes\""))
                .body("disableExecuteApiEndpoint", equalTo(true)), "/v2/apis/", "apiId");
    }

    /**
     * An update has no value of its own for the key, so a blank member gives it none and passes the Deny. It is
     * refused, as for a REST API, and does not turn the default endpoint on.
     */
    @Test
    void anUpdateOfAnHttpApiWithABlankOrUnknownDisableExecuteApiEndpointIsRefusedAndChangesNothing() {
        String user = user("apigw-keys-v2-blank");
        policy(user, allow("apigateway:PATCH") + "," + denyWhen("apigateway:PATCH", "Bool",
                "apigateway:Request/DisableExecuteApiEndpoint", "false"));
        String api = "/v2/apis/" + createHttpApi();
        admin("PATCH", api, "{\"description\":\"before\",\"disableExecuteApiEndpoint\":true}").statusCode(200);

        refused(send(user, "PATCH", api, "{\"disableExecuteApiEndpoint\":false}"));
        for (String value : List.of("\"\"", "\" \"", "0", "\"maybe\"")) {
            send(user, "PATCH", api, "{\"description\":\"after\",\"disableExecuteApiEndpoint\":" + value + "}")
                    .statusCode(400).body(containsString("disableExecuteApiEndpoint: expected true or false"));
        }
        send(user, "PATCH", api, "{\"description\":\"after\",\"disableSchemaValidation\":5}").statusCode(400)
                .body(containsString("disableSchemaValidation: expected true or false"));
        admin("GET", api, "").statusCode(200).body("description", equalTo("before"))
                .body("disableExecuteApiEndpoint", equalTo(true));
        send(user, "PATCH", api, "{\"description\":\"after\"}").statusCode(200)
                .body("description", equalTo("after")).body("disableExecuteApiEndpoint", equalTo(true));
    }

    @Test
    void anUpdateOfARouteRefusedForItsApiKeyRequiredLeavesItsAuthorization() {
        String routes = "/v2/apis/" + createHttpApi() + "/routes";
        String route = routes + "/" + admin("POST", routes,
                "{\"routeKey\":\"GET /a\",\"authorizationType\":\"AWS_IAM\"}").statusCode(201)
                .extract().path("routeId");

        for (String value : List.of("5", "\"\"")) {
            admin("PATCH", route, "{\"routeKey\":\"GET /b\",\"authorizationType\":\"NONE\",\"apiKeyRequired\":" + value
                    + "}").statusCode(400).body(containsString("apiKeyRequired: expected true or false"));
        }
        admin("GET", route, "").statusCode(200).body("authorizationType", equalTo("AWS_IAM"))
                .body("routeKey", equalTo("GET /a"));
    }

    @Test
    void aRestApiIsUpdatedToHaveItsDefaultEndpointOnlyByWhoMayGiveItThat() {
        String user = user("apigw-keys-update");
        String api = "/restapis/" + createRestApi();
        policy(user, allow("apigateway:PATCH") + "," + denyWhen("apigateway:PATCH", "Bool",
                "apigateway:Request/DisableExecuteApiEndpoint", "false"));

        refused(send(user, "PATCH", api, patch(replace("/disableExecuteApiEndpoint", "false"))));
        send(user, "PATCH", api, patch(replace("/disableExecuteApiEndpoint", "true"))).statusCode(200);
    }

    @Test
    void aMethodOrRouteIsCheckedWithItsAuthorizationType() {
        String restApiId = createRestApi();
        String rootId = given().header("Authorization", auth(ADMIN, "apigateway"))
                .get("/restapis/" + restApiId + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String routes = "/v2/apis/" + createHttpApi() + "/routes";
        String user = user("apigw-keys-authorization");
        // The guide's policy, which refuses a route that "has no authorization".
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEqualsIgnoreCase",
                "apigateway:Request/RouteAuthorizationType", "NONE"));

        String method = "/restapis/" + restApiId + "/resources/" + rootId + "/methods/GET";
        refused(send(user, "PUT", method, "{\"authorizationType\":\"NONE\"}"));
        refused(send(user, "PUT", method, "{}"));
        // A blank type makes the open method that none makes, so the key is NONE for it too.
        refused(send(user, "PUT", method, "{\"authorizationType\":\"\"}"));
        send(user, "PUT", method, "{\"authorizationType\":\"AWS_IAM\"}").statusCode(201);
        refused(send(user, "POST", routes, "{\"routeKey\":\"GET /a\",\"authorizationType\":\"NONE\"}"));
        refused(send(user, "POST", routes, "{\"routeKey\":\"GET /a\"}"));
        refused(send(user, "POST", routes, "{\"routeKey\":\"GET /a\",\"authorizationType\":\"\"}"));
        send(user, "POST", routes, "{\"routeKey\":\"GET /a\",\"authorizationType\":\"AWS_IAM\"}").statusCode(201);
    }

    /** A definition makes several methods or routes at once, and the key holds a value for each of them. */
    @Test
    void anImportMakesAMethodOrRouteWithoutAuthorizationOnlyForWhoMayMakeOne() {
        String user = user("apigw-keys-import-routes");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEqualsIgnoreCase",
                "apigateway:Request/RouteAuthorizationType", "NONE"));
        String closed = definition("'/a':{'get':{'security':[{'iam':[]}]}}");
        String open = definition("'/a':{'get':{'security':[{'iam':[]}]},'post':{}}");
        String any = definition("'/a':{'x-amazon-apigateway-any-method':{}}");

        refused(send(user, "POST", "/restapis?mode=import", open));
        refused(send(user, "POST", "/restapis?mode=import", any));
        String restApi = "/restapis/" + created(send(user, "POST", "/restapis?mode=import", closed), "/restapis/");
        refused(send(user, "PUT", restApi, open));
        refused(send(user, "PUT", restApi + "?mode=overwrite", any));
        send(user, "PUT", restApi, closed).statusCode(200);

        refused(send(user, "PUT", "/v2/apis", open));
        refused(send(user, "PUT", "/v2/apis", any));
        refused(send(user, "PUT", "/v2/apis", enveloped(open)));
        String httpApi = "/v2/apis/" + created(send(user, "PUT", "/v2/apis", enveloped(closed)), "/v2/apis/", "apiId");
        refused(send(user, "PUT", httpApi, open));
        send(user, "PUT", httpApi, closed).statusCode(201);
    }

    /** A definition merged into a REST API may use the authorizers the API has, one that overwrites it may not. */
    @Test
    void aMergedMethodIsAuthorizedByTheAuthorizerItsApiHas() {
        String restApi = "/restapis/" + created(given().header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json").body(definition("")).post("/restapis?mode=import").then(),
                "/restapis/");
        String user = user("apigw-keys-merge");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEqualsIgnoreCase",
                "apigateway:Request/RouteAuthorizationType", "NONE"));
        String merged = "{'openapi':'3.0.1','info':{'title':'a','version':'1'},'paths':{'/a':{'get':{'security':"
                + "[{'lambda':[]}]}}}}";

        refused(send(user, "PUT", restApi + "?mode=overwrite", merged.replace('\'', '"')));
        send(user, "PUT", restApi, merged.replace('\'', '"')).statusCode(200);
    }

    /** "users can create multiple authorizers at once by importing an API", so the guide's policy uses ForAllValues. */
    @Test
    void anImportMakesOnlyAuthorizersItsCallerMayMake() {
        String user = user("apigw-keys-import-authorizers");
        policy(user, """
                {"Effect":"Allow","Action":["apigateway:PUT","apigateway:POST"],"Resource":"*",
                 "Condition":{"ForAllValues:StringEqualsIfExists":{
                  "apigateway:Request/AuthorizerType":["REQUEST","JWT"]}}}""");
        String request = definition("");
        String token = request.replace("\"type\":\"request\"", "\"type\":\"token\"");

        refused(send(user, "POST", "/restapis?mode=import", token));
        String restApi = "/restapis/" + created(send(user, "POST", "/restapis?mode=import", request), "/restapis/");
        refused(send(user, "PUT", restApi, token));
        send(user, "PUT", restApi, request).statusCode(200);

        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:PUT", "ForAnyValue:StringEquals",
                "apigateway:Request/AuthorizerUri", AUTHORIZER_URI));
        refused(send(user, "PUT", "/v2/apis", request));
        created(send(user, "PUT", "/v2/apis", request.replace(":authorizer/", ":other/")), "/v2/apis/", "apiId");
    }

    @Test
    void anImportMakesAMethodThatRequiresNoApiKeyOnlyForWhoMayMakeOne() {
        String user = user("apigw-keys-import-apikey");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:Bool",
                "apigateway:Request/ApiKeyRequired", "false"));
        String keyed = "'get':{'security':[{'key':[]}]}";

        refused(send(user, "POST", "/restapis?mode=import", definition("'/a':{" + keyed + ",'put':{}}")));
        String restApi = "/restapis/" + created(send(user, "POST", "/restapis?mode=import",
                definition("'/a':{" + keyed + "}")), "/restapis/");
        refused(send(user, "PUT", restApi, definition("'/a':{'get':{}}")));
        send(user, "PUT", restApi, definition("'/b':{" + keyed + "}")).statusCode(200);
    }

    /** A definition with {@code paths}, whose methods may name the schemes iam, key and lambda, an authorizer. */
    private static String definition(String paths) {
        return """
                {'openapi':'3.0.1','info':{'title':'%s','version':'1'},'paths':{%s},'components':{'securitySchemes':{
                 'iam':{'type':'apiKey','name':'Authorization','in':'header','x-amazon-apigateway-authtype':'awsSigv4'},
                 'key':{'type':'apiKey','name':'x-api-key','in':'header'},
                 'lambda':{'type':'apiKey','name':'Authorization','in':'header',
                  'x-amazon-apigateway-authtype':'custom','x-amazon-apigateway-authorizer':{'type':'request',
                  'authorizerUri':'%s','authorizerPayloadFormatVersion':'2.0','authorizerResultTtlInSeconds':0,
                  'identitySource':'$request.header.Authorization'}}}}}""".formatted(name(), paths, AUTHORIZER_URI)
                .replace('\'', '"');
    }

    /** {@code definition} as the SDKs send it to an HTTP API's import. */
    private static String enveloped(String definition) {
        return JacksonConfig.jsonMapper().createObjectNode().put("body", definition).toString();
    }

    /** v1's CreateStage takes no access log settings, so its update alone is checked with them. */
    @Test
    void aStageIsCheckedWithWhereItsAccessLogsGo() {
        String restApiId = createRestApi();
        String deployment = given().header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json").body("{}").post("/restapis/" + restApiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        String stages = "/restapis/" + restApiId + "/stages";
        String v2Stages = "/v2/apis/" + createHttpApi() + "/stages";
        String logs = "arn:aws:logs:us-east-1:000000000000:log-group:";
        String user = user("apigw-keys-logs");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Request/AccessLoggingDestination", "*:other") + "," + denyWhen("apigateway:*",
                "StringLike", "apigateway:Request/AccessLoggingFormat", "*status*"));

        send(user, "POST", stages, "{\"stageName\":\"dev\",\"deploymentId\":\"" + deployment + "\","
                + "\"accessLogSettings\":{\"destinationArn\":\"" + logs + "other\"}}").statusCode(201)
                .body("accessLogSettings", nullValue());
        refused(send(user, "PATCH", stages + "/dev", patch(
                replace("/accessLogSettings/destinationArn", logs + "other"),
                replace("/accessLogSettings/format", "$context.requestId"))));
        refused(send(user, "PATCH", stages + "/dev", patch(
                replace("/accessLogSettings/destinationArn", logs + "mine"),
                replace("/accessLogSettings/format", "$context.status"))));
        send(user, "PATCH", stages + "/dev", patch(
                replace("/accessLogSettings/destinationArn", logs + "mine"),
                replace("/accessLogSettings/format", "$context.requestId"))).statusCode(not(403));

        String create = "{\"stageName\":\"%s\",\"accessLogSettings\":{\"destinationArn\":\"" + logs + "%s\","
                + "\"format\":\"$context.requestId\"}}";
        refused(send(user, "POST", v2Stages, create.formatted("a", "other")));
        send(user, "POST", v2Stages, create.formatted("b", "mine")).statusCode(not(403));
    }

    @Test
    void aDomainNameIsCheckedWithItsTruststoreAndSecurityPolicy() {
        String user = user("apigw-keys-mtls");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Request/MtlsTrustStoreUri", "s3://other/*") + "," + denyWhen("apigateway:*",
                "ForAnyValue:StringEquals", "apigateway:Request/SecurityPolicy", "TLS_1_0"));
        String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/apigw-keys";
        String domain = name() + ".example.com";
        String create = "{\"domainName\":\"" + domain + "\",\"regionalCertificateArn\":\"" + certificate + "\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},\"securityPolicy\":\"%s\","
                + "\"mutualTlsAuthentication\":{\"truststoreUri\":\"s3://%s/ca.pem\"}}";

        refused(send(user, "POST", "/domainnames", create.formatted("TLS_1_2", "other")));
        refused(send(user, "POST", "/domainnames", create.formatted("TLS_1_0", "mine")));
        send(user, "POST", "/domainnames", create.formatted("TLS_1_2", "mine")).statusCode(201);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/domainnames/" + domain));
        refused(send(user, "PATCH", "/domainnames/" + domain,
                patch(replace("/mutualTlsAuthentication/truststoreUri", "s3://other/ca.pem"))));
        send(user, "PATCH", "/domainnames/" + domain,
                patch(replace("/mutualTlsAuthentication/truststoreUri", "s3://mine/new.pem"))).statusCode(200);
        // What the configuration as a whole may be given is nothing: it is taken away, or its members are given.
        given().header("Authorization", auth(ADMIN, "apigateway")).contentType("application/json")
                .body(patch(replace("/mutualTlsAuthentication", ""))).patch("/domainnames/" + domain)
                .then().statusCode(400);
        refused(send(user, "POST", "/v2/domainnames", "{\"domainName\":\"" + name() + ".example.com\","
                + "\"domainNameConfigurations\":[{\"certificateArn\":\"" + certificate + "\","
                + "\"endpointType\":\"REGIONAL\",\"securityPolicy\":\"TLS_1_0\"}]}"));
    }

    /**
     * v2's CreateDomainName carries each endpoint's type in {@code domainNameConfigurations} and v1's its types in
     * {@code endpointConfiguration}, so a v1 request adding a {@code domainNameConfigurations} is checked with its
     * {@code endpointConfiguration} alone.
     */
    @Test
    void aDomainNameIsCheckedWithItsEndpointTypeInARequestOfTheApiCarryingIt() {
        String user = user("apigw-keys-endpoint");
        policy(user, allow("apigateway:POST") + "," + denyWhen("apigateway:POST", "ForAnyValue:StringEquals",
                "apigateway:Request/EndpointType", "REGIONAL"));
        String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/apigw-keys";

        refused(send(user, "POST", "/v2/domainnames", "{\"domainName\":\"" + name() + ".example.com\","
                + "\"domainNameConfigurations\":[{\"certificateArn\":\"" + certificate + "\","
                + "\"endpointType\":\"REGIONAL\"}]}"));

        String domain = name() + ".example.com";
        refused(send(user, "POST", "/domainnames", "{\"domainName\":\"" + domain + "\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},\"regionalCertificateArn\":\""
                + certificate + "\"}"));
        send(user, "POST", "/domainnames", "{\"domainName\":\"" + domain + "\",\"endpointType\":\"REGIONAL\","
                + "\"endpointConfiguration\":{\"types\":[\"EDGE\"]},\"certificateArn\":\""
                + certificate + "\",\"domainNameConfigurations\":[{\"endpointType\":\"REGIONAL\"}]}")
                .statusCode(201).body("endpointConfiguration.types", equalTo(List.of("EDGE")));
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/domainnames/" + domain));
    }

    /** v1's update names the type the domain name has in the patch path, and the one it is to get in the value. */
    @Test
    void aDomainNameIsMovedToAnEndpointTypeOnlyByWhoMayGiveItThat() {
        String domain = name() + ".example.com";
        admin("POST", "/domainnames", "{\"domainName\":\"" + domain + "\",\"certificateArn\":"
                + "\"arn:aws:acm:us-east-1:000000000000:certificate/apigw-keys\","
                + "\"endpointConfiguration\":{\"types\":[\"EDGE\"]}}").statusCode(201);
        cleanup.register(() -> admin("DELETE", "/domainnames/" + domain, ""));
        String user = user("apigw-keys-endpoint-move");
        String toRegional = patch(replace("/endpointConfiguration/types/EDGE", "REGIONAL"));

        policy(user, allow("apigateway:PATCH") + "," + denyWhen("apigateway:PATCH", "ForAnyValue:StringEquals",
                "apigateway:Request/EndpointType", "REGIONAL"));
        refused(send(user, "PATCH", "/domainnames/" + domain, toRegional));
        policy(user, allow("apigateway:PATCH") + "," + denyWhen("apigateway:PATCH", "ForAnyValue:StringEquals",
                "apigateway:Request/EndpointType", "EDGE"));
        send(user, "PATCH", "/domainnames/" + domain, toRegional).statusCode(200)
                .body("endpointConfiguration.types", equalTo(List.of("REGIONAL")));
    }

    /** v2's operations are served as JSON 1.1 too, whose members are spelled as botocore names them. */
    @Test
    void aV2RouteSentAsJsonIsCheckedWithItsAuthorizationTypeAndApiKeyRequired() {
        String apiId = createHttpApi();
        String user = user("apigw-keys-json-route");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEqualsIgnoreCase",
                "apigateway:Request/RouteAuthorizationType", "NONE") + "," + denyWhen("apigateway:*",
                "ForAnyValue:Bool", "apigateway:Request/ApiKeyRequired", "true"));

        String create = "{\"ApiId\":\"" + apiId + "\",\"RouteKey\":\"GET /%s\"%s}";
        refusedJson(json(user, "CreateRoute", create.formatted("a", ",\"AuthorizationType\":\"NONE\"")));
        refusedJson(json(user, "CreateRoute", create.formatted("a", "")));
        refusedJson(json(user, "CreateRoute", create.formatted("a",
                ",\"AuthorizationType\":\"AWS_IAM\",\"ApiKeyRequired\":true")));
        String routeId = json(user, "CreateRoute", create.formatted("a", ",\"AuthorizationType\":\"AWS_IAM\""))
                .statusCode(201).body("AuthorizationType", equalTo("AWS_IAM")).extract().path("RouteId");

        String update = "{\"ApiId\":\"" + apiId + "\",\"RouteId\":\"" + routeId + "\",%s}";
        refusedJson(json(user, "UpdateRoute", update.formatted("\"AuthorizationType\":\"NONE\"")));
        refusedJson(json(user, "UpdateRoute", update.formatted("\"ApiKeyRequired\":true")));
        json(user, "UpdateRoute", update.formatted("\"RouteKey\":\"GET /b\"")).statusCode(200)
                .body("AuthorizationType", equalTo("AWS_IAM"));
    }

    /** What is checked is what is run: the last value a member is given in either spelling, a null being none. */
    @Test
    void aV2MemberSentAsJsonInBothSpellingsIsCheckedWithTheValueItGets() {
        String apiId = createHttpApi();
        String user = user("apigw-keys-json-twice");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEqualsIgnoreCase",
                "apigateway:Request/RouteAuthorizationType", "NONE"));

        String create = "{\"ApiId\":\"" + apiId + "\",\"RouteKey\":\"GET /%s\",%s}";
        refusedJson(json(user, "CreateRoute", create.formatted("a",
                "\"AuthorizationType\":\"AWS_IAM\",\"authorizationType\":\"NONE\"")));
        json(user, "CreateRoute", create.formatted("a",
                "\"AuthorizationType\":\"NONE\",\"authorizationType\":\"AWS_IAM\""))
                .statusCode(201).body("AuthorizationType", equalTo("AWS_IAM"));
        json(user, "CreateRoute", create.formatted("b",
                "\"AuthorizationType\":\"AWS_IAM\",\"authorizationType\":null"))
                .statusCode(201).body("AuthorizationType", equalTo("AWS_IAM"));
        json(user, "CreateRoute", create.formatted("c",
                "\"authorizationType\":null,\"AuthorizationType\":\"AWS_IAM\""))
                .statusCode(201).body("AuthorizationType", equalTo("AWS_IAM"));
    }

    @Test
    void aV2ApiSentAsJsonIsCheckedWithItsNameAndDefaultEndpoint() {
        String user = user("apigw-keys-json-api");
        policy(user, allowWhen("apigateway:*", "Bool", "apigateway:Request/DisableExecuteApiEndpoint", "true") + ","
                + denyWhen("apigateway:*", "StringLike", "apigateway:Request/ApiName", "other-*"));

        String create = "{\"Name\":\"%s\",\"ProtocolType\":\"HTTP\"%s}";
        refusedJson(json(user, "CreateApi", create.formatted(name(), "")));
        refusedJson(json(user, "CreateApi", create.formatted(name(), ",\"DisableExecuteApiEndpoint\":false")));
        refusedJson(json(user, "CreateApi", create.formatted("other-" + name(),
                ",\"DisableExecuteApiEndpoint\":true")));
        String apiId = created(json(user, "CreateApi", create.formatted(name(),
                ",\"DisableExecuteApiEndpoint\":true")), "/v2/apis/", "ApiId");

        String update = "{\"ApiId\":\"" + apiId + "\",\"DisableExecuteApiEndpoint\":%s,\"Name\":\"%s\"}";
        refusedJson(json(user, "UpdateApi", update.formatted("false", name())));
        refusedJson(json(user, "UpdateApi", update.formatted("true", "other-" + name())));
        json(user, "UpdateApi", update.formatted("true", name())).statusCode(200);
    }

    @Test
    void aV2AuthorizerStageOrDeploymentSentAsJsonIsCheckedWithWhatItCarries() {
        String apiId = createHttpApi();
        String user = user("apigw-keys-json-parts");
        String logs = "arn:aws:logs:us-east-1:000000000000:log-group:";
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEquals",
                "apigateway:Request/AuthorizerType", "JWT") + "," + denyWhen("apigateway:*", "ForAnyValue:StringLike",
                "apigateway:Request/AuthorizerUri", "*:other/*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Request/AccessLoggingDestination", "*:other") + "," + denyWhen("apigateway:*",
                "StringEquals", "apigateway:Request/StageName", "live"));

        String authorizer = "{\"ApiId\":\"" + apiId + "\",\"Name\":\"a\",\"AuthorizerType\":\"%s\","
                + "\"AuthorizerUri\":\"%s\",\"AuthorizerPayloadFormatVersion\":\"2.0\","
                + "\"IdentitySource\":[\"$request.header.Authorization\"]}";
        refusedJson(json(user, "CreateAuthorizer", authorizer.formatted("JWT", AUTHORIZER_URI)));
        refusedJson(json(user, "CreateAuthorizer", authorizer.formatted("REQUEST",
                AUTHORIZER_URI.replace(":authorizer/", ":other/"))));
        // A type under v1's name for it is no member of a v2 call.
        String authorizerId = json(user, "CreateAuthorizer", authorizer.formatted("REQUEST", AUTHORIZER_URI)
                .replace("\"Name\"", "\"Type\":\"JWT\",\"Name\"")).statusCode(201).extract().path("AuthorizerId");
        refusedJson(json(user, "UpdateAuthorizer", "{\"ApiId\":\"" + apiId + "\",\"AuthorizerId\":\""
                + authorizerId + "\",\"AuthorizerType\":\"JWT\"}"));

        String stage = "{\"ApiId\":\"" + apiId + "\",\"StageName\":\"dev\",\"AccessLogSettings\":{"
                + "\"DestinationArn\":\"" + logs + "%s\",\"Format\":\"$context.requestId\"}}";
        refusedJson(json(user, "CreateStage", stage.formatted("other")));
        json(user, "CreateStage", stage.formatted("mine")).statusCode(201);
        refusedJson(json(user, "UpdateStage", stage.formatted("other")));
        json(user, "UpdateStage", stage.formatted("mine")).statusCode(200);

        String deployment = "{\"ApiId\":\"" + apiId + "\",\"StageName\":\"%s\"}";
        refusedJson(json(user, "CreateDeployment", deployment.formatted("live")));
    }

    /** The keys on what a resource is before the call are its own, however the call names it. */
    @Test
    void aV2ResourceIsChangedByAJsonCallOnlyByWhoMayActOnTheOneItIs() {
        String apiId = createHttpApi();
        String api = "/v2/apis/" + apiId;
        String signed = admin("POST", api + "/routes", "{\"routeKey\":\"GET /a\",\"authorizationType\":\"AWS_IAM\"}")
                .statusCode(201).extract().path("routeId");
        String open = admin("POST", api + "/routes", "{\"routeKey\":\"GET /b\"}").statusCode(201).extract()
                .path("routeId");
        String user = user("apigw-held-json");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEquals",
                "apigateway:Resource/RouteAuthorizationType", "AWS_IAM"));

        String route = "{\"ApiId\":\"" + apiId + "\",\"RouteId\":\"%s\"%s}";
        refusedJson(json(user, "UpdateRoute", route.formatted(signed, ",\"AuthorizationType\":\"NONE\"")));
        refusedJson(json(user, "DeleteRoute", route.formatted(signed, "")));
        json(user, "DeleteRoute", route.formatted(open, "")).statusCode(204);
    }

    /** A name is the API's own: what is below it, whose record has a name too, is not checked with it. */
    @Test
    void anApiIsChangedOrDeletedOnlyByWhoMayActOnTheOneOfItsName() {
        String user = user("apigw-held-name");
        String kept = "kept-" + name();
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Resource/ApiName", "kept-*") + "," + denyWhen("apigateway:*", "Bool",
                "apigateway:Resource/DisableExecuteApiEndpoint", "true"));
        String api = "/restapis/" + created(admin("POST", "/restapis", "{\"name\":\"" + kept + "\"}"), "/restapis/");
        String other = "/restapis/" + createRestApi();

        refused(send(user, "PATCH", api, patch(replace("/name", name()))));
        refused(send(user, "DELETE", api, ""));
        send(user, "GET", api, "").statusCode(200).body("name", equalTo(kept));
        String authorizer = admin("POST", api + "/authorizers", "{\"name\":\"kept-authorizer\",\"type\":\"TOKEN\","
                + "\"authorizerUri\":\"" + AUTHORIZER_URI + "\","
                + "\"identitySource\":\"method.request.header.Authorization\"}").statusCode(201).extract().path("id");
        send(user, "DELETE", api + "/authorizers/" + authorizer, "").statusCode(202);

        send(user, "PATCH", other, patch(replace("/disableExecuteApiEndpoint", "true"))).statusCode(200);
        refused(send(user, "PATCH", other, patch(replace("/disableExecuteApiEndpoint", "false"))));

        String v2Create = "{\"name\":\"%s\",\"protocolType\":\"HTTP\"}";
        String v2Api = "/v2/apis/" + created(admin("POST", "/v2/apis", v2Create.formatted(kept)), "/v2/apis/", "apiId");
        refused(send(user, "PATCH", v2Api, "{\"description\":\"d\"}"));
        refused(send(user, "DELETE", v2Api, ""));
        send(user, "PATCH", "/v2/apis/" + createHttpApi(), "{\"description\":\"d\"}").statusCode(200);
    }

    /** The guide's policy for private REST APIs allows an update, a replacement and a deletion of one by this key. */
    @Test
    void aPrivateRestApiAloneIsChangedByWhoMayActOnPrivateOnes() {
        String user = user("apigw-held-type");
        policy(user, Stream.of("PUT", "PATCH", "DELETE").map(method -> allowWhen("apigateway:" + method,
                "ForAllValues:StringEquals", "apigateway:Resource/EndpointType", "PRIVATE"))
                .collect(Collectors.joining(",")));
        String regional = "/restapis/" + createRestApi();
        String apart = "/restapis/" + created(admin("POST", "/restapis", "{\"name\":\"" + name() + "\","
                + "\"endpointConfiguration\":{\"types\":[\"PRIVATE\"]}}"), "/restapis/");
        String definition = "{\"openapi\":\"3.0.1\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{}}";

        refused(send(user, "PATCH", regional, patch(replace("/description", "d"))));
        refused(send(user, "PUT", regional, definition));
        refused(send(user, "DELETE", regional, ""));
        send(user, "PATCH", apart, patch(replace("/description", "d"))).statusCode(200);
        send(user, "PUT", apart, definition).statusCode(200);
        send(user, "DELETE", apart, "").statusCode(202);
    }

    @Test
    void aMethodRouteOrAuthorizerIsChangedOnlyByWhoMayActOnTheOneItIs() {
        String api = "/restapis/" + createRestApi();
        String rootId = admin("GET", api + "/resources", "").statusCode(200).extract().path("item[0].id");
        String v2Api = "/v2/apis/" + createHttpApi();
        String user = user("apigw-held-route");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringEquals",
                "apigateway:Resource/RouteAuthorizationType", "AWS_IAM") + "," + denyWhen("apigateway:*",
                "ForAnyValue:Bool", "apigateway:Resource/ApiKeyRequired", "true") + "," + denyWhen("apigateway:*",
                "ForAnyValue:StringEquals", "apigateway:Resource/AuthorizerType", "REQUEST"));

        String methods = api + "/resources/" + rootId + "/methods/";
        String none = "{\"authorizationType\":\"NONE\"}";
        admin("PUT", methods + "GET", "{\"authorizationType\":\"AWS_IAM\"}").statusCode(201);
        admin("PUT", methods + "POST", "{\"authorizationType\":\"NONE\",\"apiKeyRequired\":true}").statusCode(201);
        refused(send(user, "PUT", methods + "GET", none));
        refused(send(user, "DELETE", methods + "GET", ""));
        refused(send(user, "DELETE", methods + "POST", ""));
        send(user, "PUT", methods + "PUT", none).statusCode(201);
        send(user, "DELETE", methods + "PUT", "").statusCode(202);

        String route = admin("POST", v2Api + "/routes", "{\"routeKey\":\"GET /a\",\"authorizationType\":\"AWS_IAM\"}")
                .statusCode(201).extract().path("routeId");
        String open = admin("POST", v2Api + "/routes", "{\"routeKey\":\"GET /b\"}").statusCode(201).extract()
                .path("routeId");
        refused(send(user, "PATCH", v2Api + "/routes/" + route, none));
        refused(send(user, "DELETE", v2Api + "/routes/" + route, ""));
        send(user, "DELETE", v2Api + "/routes/" + open, "").statusCode(204);

        String authorizer = admin("POST", api + "/authorizers", "{\"name\":\"" + name() + "\",\"type\":\"REQUEST\","
                + "\"authorizerUri\":\"" + AUTHORIZER_URI + "\","
                + "\"identitySource\":\"method.request.header.Authorization\"}").statusCode(201).extract().path("id");
        refused(send(user, "PATCH", api + "/authorizers/" + authorizer, patch(replace("/type", "TOKEN"))));
        refused(send(user, "DELETE", api + "/authorizers/" + authorizer, ""));
        String v2Authorizer = admin("POST", v2Api + "/authorizers", "{\"name\":\"" + name() + "\","
                + "\"authorizerType\":\"REQUEST\",\"authorizerUri\":\"" + AUTHORIZER_URI + "\","
                + "\"authorizerPayloadFormatVersion\":\"2.0\","
                + "\"identitySource\":[\"$request.header.Authorization\"]}").statusCode(201).extract()
                .path("authorizerId");
        refused(send(user, "DELETE", v2Api + "/authorizers/" + v2Authorizer, ""));
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Resource/AuthorizerUri", "*:other/*"));
        send(user, "DELETE", v2Api + "/authorizers/" + v2Authorizer, "").statusCode(204);
    }

    @Test
    void aStageThatLogsIsChangedOnlyByWhoMayActOnWhereItsLogsGo() {
        String api = "/restapis/" + createRestApi();
        String deployment = admin("POST", api + "/deployments", "{}").statusCode(201).extract().path("id");
        String v2Api = "/v2/apis/" + createHttpApi();
        String logs = "arn:aws:logs:us-east-1:000000000000:log-group:";
        for (String stage : List.of("audit", "dev")) {
            admin("POST", api + "/stages", "{\"stageName\":\"" + stage + "\",\"deploymentId\":\"" + deployment + "\"}")
                    .statusCode(201);
            admin("PATCH", api + "/stages/" + stage, patch(
                    replace("/accessLogSettings/destinationArn", logs + stage),
                    replace("/accessLogSettings/format", "$context.requestId"))).statusCode(200);
            admin("POST", v2Api + "/stages", "{\"stageName\":\"" + stage + "\",\"accessLogSettings\":{"
                    + "\"destinationArn\":\"" + logs + stage + "\",\"format\":\"$context.requestId\"}}")
                    .statusCode(201);
        }
        String user = user("apigw-held-logs");
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Resource/AccessLoggingDestination", "*:audit"));

        for (String stages : List.of(api + "/stages/", v2Api + "/stages/")) {
            String update = stages.startsWith("/v2/") ? "{\"description\":\"d\"}"
                    : patch(replace("/description", "d"));
            refused(send(user, "PATCH", stages + "audit", update));
            refused(send(user, "DELETE", stages + "audit", ""));
            send(user, "PATCH", stages + "dev", update).statusCode(200);
        }
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "StringLike",
                "apigateway:Resource/AccessLoggingFormat", "*requestId*"));
        refused(send(user, "DELETE", api + "/stages/dev", ""));
        refused(send(user, "DELETE", v2Api + "/stages/dev", ""));
    }

    /** One domain name is what both APIs act on, whichever made it. */
    @Test
    void aDomainNameIsChangedOnlyByWhoMayActOnWhatItAsksOfItsClients() {
        String domain = name() + ".example.com";
        admin("POST", "/domainnames", "{\"domainName\":\"" + domain + "\",\"regionalCertificateArn\":"
                + "\"arn:aws:acm:us-east-1:000000000000:certificate/apigw-keys\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},\"securityPolicy\":\"TLS_1_2\","
                + "\"mutualTlsAuthentication\":{\"truststoreUri\":\"s3://mine/ca.pem\"}}").statusCode(201);
        cleanup.register(() -> admin("DELETE", "/domainnames/" + domain, ""));
        String user = user("apigw-held-domain");

        Map.of("MtlsTrustStoreUri", "s3://mine/*", "SecurityPolicy", "TLS_1_2", "EndpointType", "REGIONAL")
                .forEach((key, value) -> {
                    policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringLike",
                            "apigateway:Resource/" + key, value));
                    refused(send(user, "PATCH", "/domainnames/" + domain, patch(
                            replace("/mutualTlsAuthentication/truststoreUri", "s3://mine/new.pem"))));
                    refused(send(user, "DELETE", "/domainnames/" + domain, ""));
                    refused(send(user, "DELETE", "/v2/domainnames/" + domain, ""));
                });
        policy(user, allow("apigateway:*") + "," + denyWhen("apigateway:*", "ForAnyValue:StringLike",
                "apigateway:Resource/MtlsTrustStoreUri", "s3://other/*"));
        send(user, "PATCH", "/domainnames/" + domain, patch(
                replace("/mutualTlsAuthentication/truststoreUri", "s3://mine/new.pem"))).statusCode(200);
        send(user, "DELETE", "/v2/domainnames/" + domain, "").statusCode(204);
    }

    private static ValidatableResponse admin(String method, String path, String body) {
        return given().urlEncodingEnabled(false).header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json").body(body).request(method, path).then();
    }

    /** Its routes can ask for an API key, which those of an HTTP API can't. */
    private String createWebSocketApi() {
        return created(given().header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"" + name() + "\",\"protocolType\":\"WEBSOCKET\","
                        + "\"routeSelectionExpression\":\"$request.body.action\"}")
                .when().post("/v2/apis").then(), "/v2/apis/", "apiId");
    }

    private String createHttpApi() {
        return created(given().header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"" + name() + "\",\"protocolType\":\"HTTP\"}")
                .when().post("/v2/apis").then(), "/v2/apis/", "apiId");
    }

    private String createRestApi() {
        return created(given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"" + name() + "\"}")
                .when().post("/restapis")
                .then(), "/restapis/");
    }

    private String created(ValidatableResponse response, String path) {
        return created(response, path, "id");
    }

    /** The id of what a request created, deleted by the admin once the test ends. */
    private String created(ValidatableResponse response, String path, String idField) {
        String id = response.statusCode(201).extract().path(idField);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway")).delete(path + id));
        return id;
    }

    private ValidatableResponse send(String user, String method, String path, String body) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(keys.get(user).accessKeyId(), "apigateway"))
                .contentType("application/json").body(body)
                .request(method, path).then();
    }

    /** A v2 operation the user sends as JSON 1.1, as Floci also serves v2. */
    private ValidatableResponse json(String user, String operation, String body) {
        return given().header("Authorization", auth(keys.get(user).accessKeyId(), "apigateway"))
                .header("X-Amz-Target", "AmazonApiGatewayV2." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body.getBytes(StandardCharsets.UTF_8))
                .post("/").then();
    }

    private static String replace(String path, String value) {
        return "{\"op\":\"replace\",\"path\":\"" + path + "\",\"value\":\"" + value + "\"}";
    }

    private static String patch(String... operations) {
        return "{\"patchOperations\":[" + String.join(",", operations) + "]}";
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(403).body(containsString("AccessDeniedException"));
    }

    /** A refusal sent as JSON 1.1, whose protocol answers an {@code AccessDeniedException} with a 400. */
    private static void refusedJson(ValidatableResponse response) {
        response.statusCode(400).body(containsString("AccessDeniedException"));
    }

    private static String allow(String action) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\"}";
    }

    private static String allowWhen(String action, String operator, String key, String value) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\"" + operator
                + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private static String denyWhen(String action, String operator, String key, String value) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\"" + operator
                + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    /** Replaces the user's one inline policy. */
    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private String user(String prefix) {
        String userName = prefix + "-" + suffix();
        keys.put(userName, EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), userName));
        return userName;
    }

    private static String name() {
        return "apigw-keys-" + suffix();
    }
}
