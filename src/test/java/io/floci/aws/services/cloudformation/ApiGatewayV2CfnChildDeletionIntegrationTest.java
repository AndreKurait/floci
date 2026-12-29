package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/** A stack deletes the children it made in an API that isn't its own, and none beside them. */
@QuarkusTest
class ApiGatewayV2CfnChildDeletionIntegrationTest extends ApiGatewayV2StackFixture {

    @InjectSpy
    ApiGatewayV2Service service;

    private String apiId;
    private String independentRoute;

    @BeforeEach
    void aStackInAnApiWithChildrenOfItsOwn() {
        apiId = createApi();
        independentRoute = api.createRoute(r -> r.apiId(apiId).routeKey("GET /independent")).routeId();
        api.createStage(r -> r.apiId(apiId).stageName("independent").autoDeploy(true));
        create("""
                {"Resources": {
                  "Integration": {"Type": "AWS::ApiGatewayV2::Integration", "Properties": {
                    "ApiId": "%1$s", "IntegrationType": "HTTP_PROXY", "IntegrationMethod": "GET",
                    "IntegrationUri": "https://example.com/backend", "PayloadFormatVersion": "1.0"}},
                  "Authorizer": {"Type": "AWS::ApiGatewayV2::Authorizer", "Properties": {
                    "ApiId": "%1$s", "Name": "owned", "AuthorizerType": "REQUEST",
                    "IdentitySource": ["$request.header.Authorization"], "AuthorizerPayloadFormatVersion": "2.0",
                    "AuthorizerUri": "arn:aws:lambda:us-east-1:000000000000:function:auth"}},
                  "Route": {"Type": "AWS::ApiGatewayV2::Route", "Properties": {
                    "ApiId": "%1$s", "RouteKey": "GET /owned", "AuthorizationType": "CUSTOM",
                    "AuthorizerId": {"Ref": "Authorizer"},
                    "Target": {"Fn::Join": ["", ["integrations/", {"Ref": "Integration"}]]}}},
                  "Deployment": {"Type": "AWS::ApiGatewayV2::Deployment", "DependsOn": "Route",
                    "Properties": {"ApiId": "%1$s"}},
                  "Stage": {"Type": "AWS::ApiGatewayV2::Stage", "Properties": {
                    "ApiId": "%1$s", "StageName": "owned", "DeploymentId": {"Ref": "Deployment"}}}}}
                """.formatted(apiId));
        assertEquals(List.of(2, 2, 1, 1, 1),
                List.of(Child.values()).stream().map(child -> child.idsIn(apiId, api).size()).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletionAndTemplateRemovalDeleteOnlyOwnedChildren(boolean removeInUpdate) {
        if (removeInUpdate) {
            update("""
                    {"Resources": {"Anchor": {"Type": "AWS::SSM::Parameter",
                      "Properties": {"Name": "/anchor", "Type": "String", "Value": "retained"}}}}""", "UPDATE_COMPLETE");
        } else {
            CfnStackWaits.deleteStack(cfn, STACK);
        }
        assertOnlyTheIndependentChildrenAreLeft();
    }

    @Test
    void authorizerBackendFailureReportsDeleteFailedAndRetryDeletesIt() {
        String authorizer = physicalId("Authorizer");
        doThrow(new AwsException("InternalFailure", "owned authorizer delete fault", 500)).when(service)
                .deleteAuthorizer("us-east-1", apiId, authorizer);
        cfn.deleteStack(r -> r.stackName(STACK));
        CfnStackWaits.awaitStatus(cfn, STACK, "DELETE_FAILED");
        assertEquals(List.of(authorizer), Child.AUTHORIZER.idsIn(apiId, api));

        doCallRealMethod().when(service).deleteAuthorizer("us-east-1", apiId, authorizer);
        CfnStackWaits.deleteStack(cfn, STACK);
        assertOnlyTheIndependentChildrenAreLeft();
    }

    private void assertOnlyTheIndependentChildrenAreLeft() {
        assertEquals(List.of(List.of(independentRoute), List.of("independent"), List.of(), List.of(), List.of()),
                List.of(Child.values()).stream().map(child -> child.idsIn(apiId, api)).toList());
    }
}
