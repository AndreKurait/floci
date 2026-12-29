package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.AuthorizationType;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.net.URI;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a stack gives a REST API a resource policy only for whoever may
 * {@code apigateway:UpdateRestApiPolicy} on it, as {@code CreateRestApi} and {@code UpdateRestApi} ask of their
 * caller: when the stack adds, changes or drops the Policy, and not when an update leaves it as it was.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationApiGatewayRestApiPolicyIamIntegrationTest {

    private static final String ACCOUNT = "741681410047";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ACTION = "apigateway:UpdateRestApiPolicy";
    private static final String STACKS = Stream.of("cloudformation:*", "apigateway:POST", "apigateway:PATCH",
            "apigateway:DELETE").map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","));
    private static final String POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "execute-api:Invoke",
             "Principal": "*", "Resource": "execute-api:/*"}]}""";

    /** An API and a method or a route of it, each with the properties a test gives it. */
    private static final String ROUTES = """
            {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "%s"}} \
            | {"Type": "AWS::ApiGateway::Method", "Properties": {"RestApiId": {"Ref": "Api"}, "HttpMethod": "GET", \
               "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]}%s}}
            {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "%s", "ProtocolType": "HTTP"}} \
            | {"Type": "AWS::ApiGatewayV2::Route", "Properties": {"ApiId": {"Ref": "Api"}, "RouteKey": "GET /"%s}}
            """;

    private static final String PUT = "," + statement("Allow", "apigateway:PUT", "*");
    private static final String OPENS_NOTHING = """
            ,{"Effect": "Deny", "Action": "apigateway:*", "Resource": "*",
             "Condition": {"StringEquals": {"apigateway:Request/RouteAuthorizationType": "NONE"}}}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "cfn-api-policy-" + suffix();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private ApiGatewayClient gateway;
    private String user;

    @BeforeEach
    void setUp() throws Exception {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        gateway = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, REGION, endpoint);
        user = "cfn-" + suffix();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, REGION.id(), "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
        gateway.close();
    }

    @Test
    void aRestApiPolicyNeedsThePermissionOfTheCallerOfTheStackOperation() {
        allow(STACKS);
        caller.createStack(request -> request.stackName(name).templateBody(template("v1", true)));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        assertRefused();
        assertTrue(gateway.getRestApis().items().stream().noneMatch(api -> name.equals(api.name())));
        CfnStackWaits.deleteStack(root, name);

        caller.createStack(request -> request.stackName(name).templateBody(template("v1", false)));
        String apiId = CfnStackWaits.output(CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE"), "ApiId");
        assertNull(policy(apiId));

        CfnStackWaits.updateStack(caller, name, template("v2", true), "UPDATE_ROLLBACK_COMPLETE");
        assertRefused();
        assertNull(policy(apiId));
        assertEquals("v1", description(apiId));

        allow(STACKS + "," + statement("Allow", ACTION, "*"));
        CfnStackWaits.updateStack(caller, name, template("v2", true), "UPDATE_COMPLETE");
        assertNotNull(policy(apiId));

        // Dropping the policy needs it too.
        allow(STACKS);
        CfnStackWaits.updateStack(caller, name, template("v3", false), "UPDATE_ROLLBACK_COMPLETE");
        assertRefused();
        assertNotNull(policy(apiId));
        assertEquals("v2", description(apiId));

        // An update that leaves the policy as it is needs no permission for it.
        CfnStackWaits.updateStack(caller, name, template("v3", true), "UPDATE_COMPLETE");
        assertEquals("v3", description(apiId));
        assertNotNull(policy(apiId));
    }

    /** A stack's update is checked with the name the API has, as UpdateRestApi is. */
    @Test
    void aRestApiIsUpdatedOnlyByWhoMayChangeTheOneItIs() {
        allow(STACKS + """
                ,{"Effect": "Deny", "Action": "apigateway:PATCH", "Resource": "*",
                 "Condition": {"StringEquals": {"apigateway:Resource/ApiName": "%s"}}}""".formatted(name));
        caller.createStack(request -> request.stackName(name).templateBody(template("v1", false)));
        String apiId = CfnStackWaits.output(CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE"), "ApiId");

        CfnStackWaits.updateStack(caller, name, template("v2", false), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("v1", description(apiId));

        allow(STACKS);
        CfnStackWaits.updateStack(caller, name, template("v2", false), "UPDATE_COMPLETE");
        assertEquals("v2", description(apiId));
    }

    /** The endpoint type of an imported API is asked for wherever the template gives it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Parameters | {"endpointConfigurationTypes": "EDGE"}
            EndpointConfiguration | {"Types": ["EDGE"]}
            """)
    void anImportedApiHasOnlyAnEndpointTypeItsCallerMayGive(String property, String value) {
        String template = """
                {"Resources": {"Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "%s", "%s": %s,
                  "Body": {"openapi": "3.0.1", "info": {"title": "typed", "version": "1"}, "paths": {}}}}}}"""
                .formatted(name, property, value);
        String allowed = STACKS + PUT;
        allow(allowed + """
                ,{"Effect": "Deny", "Action": "apigateway:POST", "Resource": "*",
                 "Condition": {"StringEquals": {"apigateway:Request/EndpointType": "EDGE"}}}""");
        caller.createStack(request -> request.stackName(name).templateBody(template));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        assertTrue(gateway.getRestApis().items().stream().noneMatch(api -> name.equals(api.name())));
        CfnStackWaits.deleteStack(root, name);

        allow(allowed);
        caller.createStack(request -> request.stackName(name).templateBody(template));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
    }

    /** Without its AuthorizationType a method, and a route of an HTTP API, is open to anyone. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = ROUTES)
    void anAuthorizationTypeIsTakenAwayOnlyByWhoMayMakeOneOpen(String api, String route) {
        String signed = openOrSigned(api, route, ", \"AuthorizationType\": \"AWS_IAM\"");
        String allowed = STACKS + "," + statement("Allow", "apigateway:PUT", "*");
        String denied = allowed + """
                ,{"Effect": "Deny", "Action": "apigateway:*", "Resource": "*",
                 "Condition": {"StringEquals": {"apigateway:Request/RouteAuthorizationType": "NONE"}}}""";
        allow(denied);
        caller.createStack(request -> request.stackName(name).templateBody(signed));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");

        CfnStackWaits.updateStack(caller, name, openOrSigned(api, route, ""), "UPDATE_ROLLBACK_COMPLETE");

        allow(allowed);
        CfnStackWaits.updateStack(caller, name, openOrSigned(api, route, ""), "UPDATE_COMPLETE");
        // One that is open and stays so may be changed, and one made open may be signed again.
        allow(denied);
        CfnStackWaits.updateStack(caller, name, openOrSigned(api, route, ", \"OperationName\": \"get\""),
                "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(caller, name, signed, "UPDATE_COMPLETE");
    }

    /** A blank AuthorizationType, as of a parameter without a value, is none, so it makes a method or a route open. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = ROUTES)
    void aBlankAuthorizationTypeIsCheckedAsTheNoneItMakes(String api, String route) {
        String signed = openOrSigned(api, route, ", \"AuthorizationType\": \"AWS_IAM\"");
        String blank = openOrSigned(api, route, ", \"AuthorizationType\": \"\"");
        String allowed = STACKS + "," + statement("Allow", "apigateway:PUT", "*");
        String denied = allowed + """
                ,{"Effect": "Deny", "Action": "apigateway:*", "Resource": "*",
                 "Condition": {"StringEquals": {"apigateway:Request/RouteAuthorizationType": "NONE"}}}""";
        allow(denied);
        caller.createStack(request -> request.stackName(name).templateBody(blank));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(root, name);
        caller.createStack(request -> request.stackName(name).templateBody(signed));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");

        CfnStackWaits.updateStack(caller, name, blank, "UPDATE_ROLLBACK_COMPLETE");

        allow(allowed);
        CfnStackWaits.updateStack(caller, name, blank, "UPDATE_COMPLETE");
        allow(denied);
        // PutMethod requires the type, so a method that stays open is asked for as NONE again; UpdateRoute does not.
        String stillOpen = route.contains("AWS::ApiGateway::Method") ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE";
        CfnStackWaits.updateStack(caller, name, openOrSigned(api, route,
                ", \"AuthorizationType\": \"\", \"OperationName\": \"get\""), stillOpen);
        CfnStackWaits.updateStack(caller, name, signed, "UPDATE_COMPLETE");
    }

    /** UpdateRoute is given NONE for a template without a type, also where the route was signed outside the stack. */
    @Test
    void aRouteSignedOutsideTheStackIsOpenedOnlyByWhoMayMakeOneOpen() {
        String api = """
                {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "%s", "ProtocolType": "HTTP"}}""";
        String route = """
                {"Type": "AWS::ApiGatewayV2::Route", "Properties": {"ApiId": {"Ref": "Api"}, "RouteKey": "GET /"%s}}""";
        String named = openOrSigned(api, route, ", \"OperationName\": \"get\"");
        root.createStack(request -> request.stackName(name).templateBody(openOrSigned(api, route, "")));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        try (ApiGatewayV2Client http = AwsTestClients.create(
                ApiGatewayV2Client.builder(), ACCOUNT, REGION, Apache5HttpClient.builder())) {
            String apiId = physicalId("Api");
            String routeId = physicalId("Route");
            http.updateRoute(request -> request.apiId(apiId).routeId(routeId)
                    .authorizationType(AuthorizationType.AWS_IAM));

            allow(STACKS + """
                    ,{"Effect": "Deny", "Action": "apigateway:*", "Resource": "*",
                     "Condition": {"StringEquals": {"apigateway:Request/RouteAuthorizationType": "NONE"}}}""");
            CfnStackWaits.updateStack(caller, name, named, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(AuthorizationType.AWS_IAM, http.getRoute(request -> request.apiId(apiId).routeId(routeId))
                    .authorizationType());

            allow(STACKS);
            CfnStackWaits.updateStack(caller, name, named, "UPDATE_COMPLETE");
            assertEquals(AuthorizationType.NONE, http.getRoute(request -> request.apiId(apiId).routeId(routeId))
                    .authorizationType());
        }
    }

    /** PutMethod writes a method whole, so it is asked for with what it changes of one changed or deleted outside. */
    @ParameterizedTest
    @CsvSource({"AWS_IAM, false", "AWS_IAM, true", ", false"})
    void aMethodChangedOutsideTheStackIsOpenedOnlyByWhoMayMakeOneOpen(String outside, boolean blank) {
        String type = blank ? ", \"AuthorizationType\": \"\"" : "";
        String named = method(type + ", \"OperationName\": \"get\"");
        root.createStack(request -> request.stackName(name).templateBody(method(type)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        putOutside(apiId, outside);

        allow(STACKS + PUT + OPENS_NOTHING);
        CfnStackWaits.updateStack(caller, name, named, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(outside, type(apiId));

        allow(STACKS + PUT);
        CfnStackWaits.updateStack(caller, name, named, "UPDATE_COMPLETE");
        assertEquals("NONE", type(apiId));
    }

    /** A rollback puts back what the method had, which is not what the template before said. */
    @Test
    void aMethodOpenedOutsideTheStackIsPutBackOnlyByWhoMayMakeOneOpen() {
        String signed = ", \"AuthorizationType\": \"AWS_IAM\"";
        root.createStack(request -> request.stackName(name).templateBody(method(signed)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        putOutside(apiId, "NONE");
        String failing = method(signed + ", \"OperationName\": \"get\"").replace("{\"Resources\": {", """
                {"Resources": {"Late": {"Type": "AWS::ApiGateway::Method", "DependsOn": "Route", "Properties": {
                 "RestApiId": {"Ref": "Api"}, "HttpMethod": "POST", "ResourceId": "missing",
                 "AuthorizationType": "AWS_IAM"}}, """);

        allow(STACKS + PUT);
        CfnStackWaits.updateStack(caller, name, failing, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("NONE", type(apiId));

        allow(STACKS + PUT + OPENS_NOTHING);
        CfnStackWaits.updateStack(caller, name, failing, "UPDATE_ROLLBACK_FAILED");
        assertEquals("AWS_IAM", type(apiId));
    }

    private String method(String properties) {
        String[] resources = ROUTES.lines().findFirst().orElseThrow().split("\\|");
        return openOrSigned(resources[0], resources[1], properties);
    }

    /** Deletes the API's method and makes it again with {@code type}, or not at all for null. */
    private void putOutside(String apiId, String type) {
        String resourceId = rootResource(apiId);
        gateway.deleteMethod(request -> request.restApiId(apiId).resourceId(resourceId).httpMethod("GET"));
        if (type != null) {
            gateway.putMethod(request -> request.restApiId(apiId).resourceId(resourceId).httpMethod("GET")
                    .authorizationType(type));
        }
    }

    private String type(String apiId) {
        try {
            return gateway.getMethod(request -> request.restApiId(apiId).resourceId(rootResource(apiId))
                    .httpMethod("GET")).authorizationType();
        } catch (NotFoundException e) {
            return null;
        }
    }

    private String rootResource(String apiId) {
        return gateway.getResources(request -> request.restApiId(apiId)).items().getFirst().id();
    }

    private String physicalId(String logicalId) {
        return root.describeStackResource(request -> request.stackName(name).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private String openOrSigned(String api, String route, String properties) {
        return "{\"Resources\": {\"Api\": %s, \"Route\": %s}}".formatted(api.formatted(name),
                route.formatted(properties));
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION.id(), "iam"), user, "stacks",
                policyOf(statements));
    }

    private void assertRefused() {
        assertThat(CfnStackWaits.failedResourceReason(name, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(ACTION));
    }

    private String policy(String apiId) {
        String policy = gateway.getRestApi(request -> request.restApiId(apiId)).policy();
        return policy == null || policy.isBlank() ? null : policy;
    }

    private String description(String apiId) {
        return gateway.getRestApi(request -> request.restApiId(apiId)).description();
    }

    private String template(String description, boolean withPolicy) {
        return """
                {"Resources": {"Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {
                  "Name": "%s", "Description": "%s"%s}}},
                 "Outputs": {"ApiId": {"Value": {"Ref": "Api"}}}}
                """.formatted(name, description, withPolicy ? ", \"Policy\": " + POLICY : "");
    }
}
