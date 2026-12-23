package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.AuthorizationType;
import software.amazon.awssdk.services.apigatewayv2.model.Authorizer;
import software.amazon.awssdk.services.apigatewayv2.model.Route;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsTestClients.create;
import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::Serverless::WebSocketApi} deployed as a stack: its routes, authorizer and permissions. */
@QuarkusTest
class SamWebSocketApiIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final String stackName = "sam-websocket-api-" + UUID.randomUUID();

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void theRoutesAndTheAuthorizerFollowTheTemplate() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             ApiGatewayV2Client gateway = create(ApiGatewayV2Client.builder(), ACCOUNT, Region.US_EAST_1);
             LambdaClient lambda = create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template("""
                                {AuthType: CUSTOM, AuthArn: !GetAtt Fn.Arn, IdentitySource: [route.request.header.X]}
                    """, "sendMessage: {FunctionArn: !GetAtt Fn.Arn}")).capabilities(Capability.CAPABILITY_IAM,
                    Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

            String apiId = physicalIdUnauthenticated(stackName, "Api");
            Map<String, Route> routes = routes(gateway, apiId);
            Authorizer authorizer = gateway.getAuthorizers(request -> request.apiId(apiId)).items().getFirst();
            assertEquals(AuthorizationType.CUSTOM, routes.get("$connect").authorizationType());
            assertEquals(authorizer.authorizerId(), routes.get("$connect").authorizerId());
            assertEquals(List.of("route.request.header.X"), authorizer.identitySource());
            assertEquals("integrations/" + physicalIdUnauthenticated(stackName, "ApiSendmessageIntegration"),
                    routes.get("sendMessage").target());
            assertEquals("default", gateway.getStages(request -> request.apiId(apiId)).items().getFirst().stageName());
            String policy = lambda.getPolicy(request -> request.functionName(
                    physicalIdUnauthenticated(stackName, "Fn"))).policy();
            assertTrue(policy.contains(":" + apiId + "/default/$connect\"")
                    && policy.contains(":" + apiId + "/default/sendMessage\"")
                    && policy.contains(":" + apiId + "/authorizers/*\""), policy);

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template("""
                                {AuthType: AWS_IAM}
                    """, "$default: {FunctionArn: !GetAtt Fn.Arn}")).capabilities(Capability.CAPABILITY_IAM,
                    Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(apiId, physicalIdUnauthenticated(stackName, "Api"));
            Map<String, Route> updated = routes(gateway, apiId);
            assertEquals(List.of("$connect", "$default"), updated.keySet().stream().sorted().toList());
            assertEquals(AuthorizationType.AWS_IAM, updated.get("$connect").authorizationType());
            assertNull(updated.get("$connect").authorizerId());
            assertEquals(List.of(), gateway.getAuthorizers(request -> request.apiId(apiId)).items());
        }
    }

    private static Map<String, Route> routes(ApiGatewayV2Client gateway, String apiId) {
        return gateway.getRoutes(request -> request.apiId(apiId)).items().stream()
                .collect(Collectors.toMap(Route::routeKey, Function.identity()));
    }

    private static String template(String auth, String route) {
        return """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => ({statusCode: 200});"
                  Api:
                    Type: AWS::Serverless::WebSocketApi
                    Properties:
                      RouteSelectionExpression: $request.body.action
                      Auth:
                %s      Routes:
                        $connect: {FunctionArn: !GetAtt Fn.Arn}
                        %s
                """.formatted(auth, route);
    }
}
