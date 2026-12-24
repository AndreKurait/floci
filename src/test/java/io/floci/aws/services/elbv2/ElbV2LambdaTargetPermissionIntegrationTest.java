package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** What a load balancer may invoke under IAM enforcement: a function whose policy lets it, for the target group. */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class ElbV2LambdaTargetPermissionIntegrationTest {

    private static final String AUTH = EnforcementFixtures.auth("000000000000", "elasticloadbalancing");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    LambdaService lambda;

    private int port;
    private int listenerPort;
    private String functionArn;
    private String targetGroupArn;

    @BeforeEach
    void forwardToAFunction() throws Exception {
        port = RestAssured.port;
        functionArn = ServiceInvokedFunctions.create(cleanup, port, "alb-permission");
        doReturn(new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8),
                null, "request")).when(lambda).invoke(anyString(), eq(functionArn), any(byte[].class),
                eq(InvocationType.RequestResponse));
        targetGroupArn = EnforcementFixtures.query(port, AUTH, "CreateTargetGroup", "Name", "alb-permission",
                "TargetType", "lambda").statusCode(200).extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        cleanup.register(() -> AlbFixtures.deleteTargetGroup(targetGroupArn));
        EnforcementFixtures.query(port, AUTH, "RegisterTargets", "TargetGroupArn", targetGroupArn,
                "Targets.member.1.Id", functionArn).statusCode(200);
        String loadBalancerArn = AlbFixtures.createLoadBalancer("alb-permission");
        cleanup.register(() -> AlbFixtures.deleteLoadBalancer(loadBalancerArn));
        listenerPort = FreePorts.anyInterfacePort();
        String listenerArn = AlbFixtures.createListener(loadBalancerArn, targetGroupArn, listenerPort);
        cleanup.register(() -> AlbFixtures.deleteListener(listenerArn));
        AlbFixtures.awaitListenerSocket(listenerPort);
    }

    @Test
    void aFunctionIsInvokedOnlyWhileItsPolicyLetsTheLoadBalancerForTheTargetGroup() {
        request(502);

        ServiceInvokedFunctions.allow(port, functionArn, "elasticloadbalancing.amazonaws.com",
                targetGroupArn.replace("alb-permission", "another-group"));
        request(502);
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", targetGroupArn);
        request(502);
        ServiceInvokedFunctions.revoke(port, functionArn);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, "elasticloadbalancing.amazonaws.com", targetGroupArn);
        request(200);

        ServiceInvokedFunctions.revoke(port, functionArn);
        request(502);
    }

    @Test
    void theAccessLogNamesTheMissingPermission() {
        assertEquals("LambdaAccessDenied",
                ElbV2DataPlane.lambdaFailureReason(new AwsException("AccessDeniedException", "refused", 403)));
    }

    /** With a body and without one, since a request that has ended is dispatched on its own. */
    private void request(int status) {
        given().baseUri("http://127.0.0.1").port(listenerPort).get("/check").then().statusCode(status);
        given().baseUri("http://127.0.0.1").port(listenerPort).contentType("text/plain").body("hello")
                .post("/check").then().statusCode(status);
    }
}
