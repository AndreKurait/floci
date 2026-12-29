package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.Authorizer;
import software.amazon.awssdk.services.apigateway.model.CreateAuthorizerRequest;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.CreateIntegrationRequest;
import software.amazon.awssdk.services.apigatewayv2.model.Integration;
import software.amazon.awssdk.services.apigatewayv2.model.Route;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Signed management requests use the shared IAM check before changing stored credentials. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApiGatewayPassRoleIntegrationTest {
    private static final String NAME = "passes-role";
    private static final String API_GATEWAY = "apigateway.amazonaws.com";
    private static final String LOGGING_ROLE = "/cloudwatchRoleArn";
    private static final String ANY_METHOD = "x-amazon-apigateway-any-method";
    private static final String CALLER_CREDENTIALS = "arn:aws:iam::*:user/*";
    private static final String MANAGES_APIS = IamTestPolicies.allow("\"apigateway:*\"", "*");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final String role = account.role(IamTestPolicies.trustService(API_GATEWAY),
            IamTestPolicies.EMPTY_POLICY_DOCUMENT).arn();
    private final AccessKey user = account.user(MANAGES_APIS);
    private final ApiGatewayClient rest = account.client(ApiGatewayClient.builder(), user);
    private final ApiGatewayV2Client v2 = account.client(ApiGatewayV2Client.builder(), user);
    private final String function = "arn:aws:lambda:us-east-1:" + account.id() + ":function:management-only";
    private final String uri =
            "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/" + function + "/invocations";

    @Test
    void restIntegrationAssignmentAndReplacementNeedPassRoleButRemovalDoesNot() {
        String api = rest.createRestApi(b -> b.name(NAME)).id();
        String resource = methodOf(api);
        assertNeedsPassRole(() -> integrate(rest, api, resource));
        integrate(rest, api, resource);
        passRoleTo(null);
        assertRefused(() -> rest.updateIntegration(b -> b.restApiId(api).resourceId(resource).httpMethod("GET")
                .patchOperations(patch(Op.REPLACE, "/credentials", role + "other"))));
        assertEquals(role, rest.getIntegration(b -> b.restApiId(api).resourceId(resource).httpMethod("GET"))
                .credentials());
        assertInvalid(() -> rest.updateIntegration(b -> b.restApiId(api).resourceId(resource).httpMethod("GET")
                .patchOperations(patch(Op.REMOVE, "/credentials", null))));
    }

    @Test
    void restAuthorizerAssignmentNeedsPassRoleAndDeniedPatchPreservesName() {
        String api = rest.createRestApi(b -> b.name(NAME)).id();
        CreateAuthorizerRequest guard = CreateAuthorizerRequest.builder().restApiId(api).name("guard").type("TOKEN")
                .identitySource("method.request.header.Authorization").authorizerUri(uri)
                .authorizerCredentials(role).build();
        assertNeedsPassRole(() -> rest.createAuthorizer(guard));
        assertEquals(List.of(), rest.getAuthorizers(b -> b.restApiId(api)).items());
        String authorizer = rest.createAuthorizer(guard).id();
        passRoleTo(null);
        assertRefused(() -> rest.updateAuthorizer(b -> b.restApiId(api).authorizerId(authorizer).patchOperations(
                patch(Op.REPLACE, "/name", "changed"), patch(Op.REPLACE, "/authorizerCredentials", role))));
        assertEquals("guard", rest.getAuthorizer(b -> b.restApiId(api).authorizerId(authorizer)).name());
    }

    @Test
    void v2IntegrationCreationAndUpdateNeedPassRole() {
        String api = v2.createApi(b -> b.name(NAME).protocolType("HTTP")).apiId();
        CreateIntegrationRequest integration = CreateIntegrationRequest.builder().apiId(api)
                .integrationType("AWS_PROXY").integrationUri(uri).credentialsArn(role).build();
        assertNeedsPassRole(() -> v2.createIntegration(integration));
        assertEquals(List.of(), v2.getIntegrations(b -> b.apiId(api)).items());
        String id = v2.createIntegration(integration).integrationId();
        passRoleTo(null);
        assertRefused(() -> v2.updateIntegration(b -> b.apiId(api).integrationId(id).integrationUri(uri + "changed")
                .credentialsArn(role)));
        assertEquals(uri, v2.getIntegration(b -> b.apiId(api).integrationId(id)).integrationUri());
        v2.updateIntegration(b -> b.apiId(api).integrationId(id).integrationUri(uri));
    }

    @Test
    void v2AuthorizerCreationAndUpdateNeedPassRole() {
        String api = v2.createApi(b -> b.name(NAME).protocolType("WEBSOCKET")
                .routeSelectionExpression("$request.body.action")).apiId();
        Supplier<String> guard = () -> v2.createAuthorizer(b -> b.apiId(api).name("guard").authorizerType("REQUEST")
                .identitySource("route.request.header.Authorization").authorizerUri(uri)
                .authorizerCredentialsArn(role)).authorizerId();
        assertNeedsPassRole(guard::get);
        assertEquals(List.of(), v2.getAuthorizers(b -> b.apiId(api)).items());
        String id = guard.get();
        passRoleTo(null);
        assertRefused(() -> v2.updateAuthorizer(b -> b.apiId(api).authorizerId(id).name("changed")
                .authorizerCredentialsArn(role)));
        assertEquals("guard", v2.getAuthorizer(b -> b.apiId(api).authorizerId(id)).name());
    }

    @Test
    void issuedRoleSessionPolicyMustAllowPassingTheIntegrationRole() {
        String api = rest.createRestApi(b -> b.name(NAME)).id();
        String resource = methodOf(api);
        String all = IamTestPolicies.allow("[\"apigateway:*\",\"iam:PassRole\"]", "*");
        String caller = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""), all).arn();
        StsClient sts = account.client(StsClient.builder());
        for (String policy : List.of(MANAGES_APIS, all)) {
            ApiGatewayClient session = account.client(ApiGatewayClient.builder(), sts.assumeRole(b -> b
                    .roleArn(caller).roleSessionName("restricted").policy(policy)).credentials());
            if (all.equals(policy)) {
                integrate(session, api, resource);
            } else {
                assertRefused(() -> integrate(session, api, resource));
            }
        }
    }

    @Test
    void accountLoggingRoleRequiresPassRoleAndRevocationPreservesState() {
        PatchOperation assignment = patch(Op.REPLACE, LOGGING_ROLE, role);
        PatchOperation other = patch(Op.REPLACE, LOGGING_ROLE, role + "other");
        assertNeedsPassRole(() -> loggingRole(assignment));
        assertNull(rest.getAccount().cloudwatchRoleArn());
        assertEquals(role, loggingRole(assignment));
        assertRefused(() -> loggingRole(assignment, other));
        assertEquals(role, rest.getAccount().cloudwatchRoleArn());
        passRoleTo(null);
        assertRefused(() -> loggingRole(other, assignment));
        assertEquals(role, rest.getAccount().cloudwatchRoleArn());
        assertNull(loggingRole(patch(Op.REMOVE, LOGGING_ROLE, null)));
        PatchOperation addition = patch(Op.ADD, LOGGING_ROLE, role);
        assertRefused(() -> loggingRole(addition));
        assertNull(rest.getAccount().cloudwatchRoleArn());
        passRoleTo(API_GATEWAY);
        assertEquals(role, loggingRole(addition));
    }

    @Test
    void quickCreateLambdaRequiresPassRoleBeforeCreatingAnyApi() {
        assertRefused(() -> quickCreate("arn:incomplete"));
        assertNeedsPassRole(() -> quickCreate(function));
        assertEquals(List.of(), v2.getApis().items());
        String api = quickCreate(function);
        Integration integration = v2.getIntegrations(b -> b.apiId(api)).items().getFirst();
        assertEquals(function, integration.integrationUri());
        assertEquals(role, integration.credentialsArn());
        assertEquals(1, v2.getRoutes(b -> b.apiId(api)).items().size());
        assertEquals(1, v2.getStages(b -> b.apiId(api)).items().size());
        passRoleTo(null);
        assertRefused(() -> quickCreate(function));
        assertEquals(1, v2.getApis().items().size());
    }

    @Test
    void quickCreateUnusedCredentialsDoNotRequirePassRole() {
        String plain = quickCreate(null);
        assertEquals(List.of(), v2.getIntegrations(b -> b.apiId(plain)).items());
        String proxy = quickCreate("https://example.com");
        assertEquals("HTTP_PROXY",
                v2.getIntegrations(b -> b.apiId(proxy)).items().getFirst().integrationTypeAsString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"openapi", "swagger any method", "yaml with variables"})
    void importedRestIntegrationsRequirePassRoleBeforeCreation(String form) {
        String document = switch (form) {
            case "openapi" -> document("3.0.1", path("/imported", "get", role), "");
            case "swagger any method" -> document("2.0", path("/imported", ANY_METHOD, role), "");
            default -> yamlPath("get", withVariables(role));
        };
        assertNeedsPassRole(() -> importRest(document));
        assertEquals(List.of(), rest.getRestApis().items());
        assertEquals(role, importedRole(importRest(document), form.startsWith("swagger") ? "ANY" : "GET"));
    }

    @Test
    void deniedRestImportMergeAndOverwritePreserveExistingState() {
        passRoleTo(API_GATEWAY);
        String api = importRest(document("3.0.1", path("/imported", "get", role), ""));
        passRoleTo(null);
        for (String mode : List.of("merge", "overwrite")) {
            assertRefused(() -> putRest(api, mode, document("3.0.1", path("/replacement", "get", role), "")));
            assertEquals(2, rest.getResources(b -> b.restApiId(api)).items().size());
            assertEquals(role, importedRole(api, "GET"));
        }
        putRest(api, "overwrite", document("3.0.1", path("/imported", "get", role)
                .replace("\"credentials\":\"" + role + "\",", ""), ""));
        assertNull(importedRole(api, "GET"));
    }

    @Test
    void importIgnoresUnconsumedRoleLookalikesAndCallerCredentials() {
        importRest(document("3.0.1", path("/imported", "get", CALLER_CREDENTIALS), "")
                .replace("\"info\":", "\"x-unused\":{\"credentials\":\"" + role + "\"},\"info\":"));
        importRest(document("3.0.1", path("/imported", "get", role), "").replace("aws_proxy", "unknown"));
        assertInvalid(() -> importRest("invalid"));
    }

    @Test
    void everyImportedIntegrationRoleIsCheckedBeforeAnyResourceChanges() {
        passRoleTo(API_GATEWAY);
        String allowed = path("/imported", "get", role);
        String multiple = document("3.0.1", allowed + "," + path("/rejected", "get", role + "other"), "");
        assertRefused(() -> importRest(multiple));
        assertEquals(List.of(), rest.getRestApis().items());
        String api = importRest(document("3.0.1", allowed, ""));
        assertRefused(() -> putRest(api, "overwrite", multiple));
        assertEquals(2, rest.getResources(b -> b.restApiId(api)).items().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"token", "request", "swagger", "yaml with variables"})
    void importedLambdaAuthorizersRequirePassRoleBeforeCreation(String form) {
        String document = switch (form) {
            case "swagger" -> document("2.0", "", authorizer("guard", "token", role));
            case "yaml with variables" -> """
                    openapi: 3.0.1
                    info:
                      title: imported
                      version: '1'
                    paths: {}
                    components:
                      securitySchemes:
                        guard:
                          type: apiKey
                          name: Authorization
                          in: header
                          x-amazon-apigateway-authorizer:
                            type: token
                            authorizerUri: '%s'
                            authorizerCredentials: '%s'
                    """.formatted(uri, withVariables(role));
            default -> document("3.0.1", "", authorizer("guard", form, role));
        };
        assertNeedsPassRole(() -> importRest(document));
        assertEquals(List.of(), rest.getRestApis().items());
        assertEquals(role, authorizerOf(importRest(document)).authorizerCredentials());
    }

    @Test
    void deniedAuthorizerMergeAndOverwritePreserveCredentialsAndClearNeedsNoPassRole() {
        passRoleTo(API_GATEWAY);
        String document = document("3.0.1", "", authorizer("guard", "request", role));
        String api = importRest(document);
        String id = authorizerOf(api).id();
        passRoleTo(null);
        for (String mode : List.of("merge", "overwrite")) {
            assertRefused(() -> putRest(api, mode, document));
            assertEquals(id, authorizerOf(api).id());
            assertEquals(role, authorizerOf(api).authorizerCredentials());
        }
        putRest(api, "merge", document.replace("\"authorizerCredentials\":\"" + role + "\",", ""));
        assertEquals(role, authorizerOf(api).authorizerCredentials());
        putRest(api, "merge", document.replace("\"" + role + "\"", "null"));
        assertEquals(id, authorizerOf(api).id());
        assertNull(authorizerOf(api).authorizerCredentials());
    }

    @Test
    void everyImportedAuthorizerRoleIsCheckedBeforeAnyMutation() {
        passRoleTo(API_GATEWAY);
        String allowed = authorizer("guard", "token", role);
        String multiple = document("3.0.1", "", allowed + "," + authorizer("rejected", "token", role + "other"));
        assertRefused(() -> importRest(multiple));
        assertEquals(List.of(), rest.getRestApis().items());
        String api = importRest(document("3.0.1", "", allowed));
        assertRefused(() -> putRest(api, "overwrite", multiple));
        assertEquals(1, rest.getAuthorizers(b -> b.restApiId(api)).items().size());
        assertEquals(role, authorizerOf(api).authorizerCredentials());
    }

    @Test
    void authorizerImportIgnoresUnusedFieldsAndRejectsMalformedCredentialsWithoutMutation() {
        String document = document("3.0.1", "", authorizer("guard", "token", role));
        String api = importRest(document.replace("authorizerCredentials", "unusedCredentials"));
        assertNull(authorizerOf(api).authorizerCredentials());
        assertInvalid(() -> importRest(document.replace("\"" + role + "\"", "42")));
        assertEquals(1, rest.getRestApis().items().size());
    }

    @Test
    void httpImportIntegrationRequiresPassRoleAndRevocationPreservesReimport() {
        String document = document("3.0.1", path("/imported", "get", role), "");
        assertNeedsPassRole(() -> importHttp(document));
        assertEquals(List.of(), v2.getApis().items());
        String api = importHttp(document);
        Integration integration = v2.getIntegrations(b -> b.apiId(api)).items().getFirst();
        assertEquals(role, integration.credentialsArn());
        passRoleTo(null);
        assertRefused(() -> v2.reimportApi(b -> b.apiId(api).body(document)));
        assertEquals(List.of(integration), v2.getIntegrations(b -> b.apiId(api)).items());
        v2.reimportApi(b -> b.apiId(api).body(document.replace("\"" + role + "\"", "null")));
        assertNull(v2.getIntegrations(b -> b.apiId(api)).items().getFirst().credentialsArn());
    }

    @Test
    void httpImportUnreferencedRequestAuthorizerRequiresPassRole() {
        String document = document("3.0.1", "", authorizer("guard", "request", role))
                .replace("method.request.header.Authorization", "$request.header.Authorization");
        assertNeedsPassRole(() -> importHttp(document));
        String api = importHttp(document);
        assertEquals(role, v2.getAuthorizers(b -> b.apiId(api)).items().getFirst().authorizerCredentialsArn());
        List<?> authorizers = v2.getAuthorizers(b -> b.apiId(api)).items();
        passRoleTo(null);
        assertRefused(() -> v2.reimportApi(b -> b.apiId(api).body(document)));
        assertEquals(authorizers, v2.getAuthorizers(b -> b.apiId(api)).items());
    }

    @Test
    void httpImportChecksEveryRoleBeforeCreatingAnyResources() {
        passRoleTo(API_GATEWAY);
        assertRefused(() -> importHttp(document("3.0.1", path("/imported", "get", role),
                authorizer("guard", "request", role + "other"))));
        assertEquals(List.of(), v2.getApis().items());
    }

    @Test
    void httpImportYamlAnyMethodUsesTheSameRolePlan() {
        String document = yamlPath(ANY_METHOD, role);
        assertNeedsPassRole(() -> importHttp(document));
        String api = importHttp(document);
        assertEquals("ANY /imported", v2.getRoutes(b -> b.apiId(api)).items().getFirst().routeKey());
        assertEquals(role, v2.getIntegrations(b -> b.apiId(api)).items().getFirst().credentialsArn());
    }

    @Test
    void httpImportCallerAndUnusedCredentialsDoNotPassRoles() {
        importHttp(document("3.0.1", path("/imported", "get", CALLER_CREDENTIALS), ""));
        String document = document("3.0.1", path("/imported", "get", role), "");
        String api = importHttp(document.replace("\"credentials\"", "\"unusedCredentials\""));
        assertNull(v2.getIntegrations(b -> b.apiId(api)).items().getFirst().credentialsArn());
        importHttp(document.replace("aws_proxy", "http_proxy"));
    }

    @Test
    void httpImportMalformedAuthorizerLeavesExistingApiUntouched() {
        String api = importHttp(document("3.0.1", path("/imported", "get", CALLER_CREDENTIALS), ""));
        List<Route> routes = v2.getRoutes(b -> b.apiId(api)).items();
        assertInvalid(() -> v2.reimportApi(b -> b.apiId(api)
                .body(document("3.0.1", "", authorizer("guard", "token", role)))));
        assertEquals(routes, v2.getRoutes(b -> b.apiId(api)).items());
    }

    /** Lets the user pass the role to {@code service} alone, or to none. */
    private void passRoleTo(String service) {
        account.setPolicy(user, service == null ? MANAGES_APIS : IamTestPolicies.both(MANAGES_APIS,
                IamTestPolicies.on(role, IamTestPolicies.allowIf(
                        IamTestPolicies.equal("iam:PassedToService", service), "\"iam:PassRole\""))));
    }

    /** {@code call} is refused to who may not pass the role to API Gateway. Afterwards the user may. */
    private void assertNeedsPassRole(Executable call) {
        assertRefused(call);
        passRoleTo("lambda.amazonaws.com");
        assertRefused(call);
        passRoleTo(API_GATEWAY);
    }

    private static void assertRefused(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 403, call);
    }

    private static void assertInvalid(Executable call) {
        AwsSdkErrors.assertAwsError("BadRequestException", 400, call);
    }

    /** The root resource of {@code api}, which has a GET method now. */
    private String methodOf(String api) {
        String resource = rest.getResources(b -> b.restApiId(api)).items().getFirst().id();
        rest.putMethod(b -> b.restApiId(api).resourceId(resource).httpMethod("GET").authorizationType("NONE"));
        return resource;
    }

    private void integrate(ApiGatewayClient caller, String api, String resource) {
        caller.putIntegration(b -> b.restApiId(api).resourceId(resource).httpMethod("GET").type("AWS_PROXY")
                .integrationHttpMethod("POST").uri(uri).credentials(role));
    }

    private static PatchOperation patch(Op op, String path, String value) {
        return PatchOperation.builder().op(op).path(path).value(value).build();
    }

    private String loggingRole(PatchOperation... operations) {
        return rest.updateAccount(b -> b.patchOperations(operations)).cloudwatchRoleArn();
    }

    private String quickCreate(String target) {
        return v2.createApi(b -> b.name(NAME).protocolType("HTTP").target(target).credentialsArn(role)).apiId();
    }

    private String importRest(String document) {
        return rest.importRestApi(b -> b.body(SdkBytes.fromUtf8String(document))).id();
    }

    private void putRest(String api, String mode, String document) {
        rest.putRestApi(b -> b.restApiId(api).mode(mode).body(SdkBytes.fromUtf8String(document)));
    }

    private String importHttp(String document) {
        return v2.importApi(b -> b.body(document)).apiId();
    }

    private String importedRole(String api, String method) {
        String resource = rest.getResources(b -> b.restApiId(api)).items().stream()
                .filter(item -> "/imported".equals(item.path())).findFirst().orElseThrow().id();
        return rest.getIntegration(b -> b.restApiId(api).resourceId(resource).httpMethod(method)).credentials();
    }

    private Authorizer authorizerOf(String api) {
        return rest.getAuthorizers(b -> b.restApiId(api)).items().getFirst();
    }

    /** {@code arn}, with the partition and the account given as the variables an import fills in. */
    private String withVariables(String arn) {
        return arn.replace("arn:aws:iam::" + account.id() + ":", "arn:${AWS::Partition}:iam::${AWS::AccountId}:");
    }

    private static String document(String version, String paths, String authorizers) {
        boolean swagger = "2.0".equals(version);
        return "{\"" + (swagger ? "swagger" : "openapi") + "\":\"" + version
                + "\",\"info\":{\"title\":\"imported\",\"version\":\"1\"},\"paths\":{" + paths + "},"
                + (swagger ? "\"securityDefinitions\":{" + authorizers + "}"
                : "\"components\":{\"securitySchemes\":{" + authorizers + "}}") + "}";
    }

    private String path(String path, String method, String credentials) {
        return """
                "%s":{"%s":{"responses":{"200":{"description":"OK"}},
                  "x-amazon-apigateway-integration":{"type":"aws_proxy","httpMethod":"POST",
                    "credentials":"%s","uri":"%s"}}}
                """.formatted(path, method, credentials, uri);
    }

    private String authorizer(String name, String type, String credentials) {
        return """
                "%s":{"type":"apiKey","name":"Authorization","in":"header",
                  "x-amazon-apigateway-authorizer":{"type":"%s","authorizerCredentials":"%s",
                    "identitySource":"method.request.header.Authorization","authorizerUri":"%s"}}
                """.formatted(name, type, credentials, uri);
    }

    private String yamlPath(String method, String credentials) {
        return """
                openapi: 3.0.1
                info:
                  title: imported
                  version: '1'
                paths:
                  /imported:
                    %s:
                      responses:
                        '200':
                          description: OK
                      x-amazon-apigateway-integration:
                        type: aws_proxy
                        httpMethod: POST
                        uri: '%s'
                        credentials: '%s'
                """.formatted(method, uri, credentials);
    }
}
