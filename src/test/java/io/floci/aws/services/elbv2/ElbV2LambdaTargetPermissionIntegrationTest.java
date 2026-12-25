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
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Under IAM enforcement a target group takes, and a load balancer invokes, only a function whose policy lets it. */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class ElbV2LambdaTargetPermissionIntegrationTest {

    private static final String AUTH = EnforcementFixtures.auth("000000000000", "elasticloadbalancing");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    LambdaService lambda;

    @Inject
    ElbV2DataPlane dataPlane;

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
        String loadBalancerArn = AlbFixtures.createLoadBalancer("alb-permission");
        cleanup.register(() -> AlbFixtures.deleteLoadBalancer(loadBalancerArn));
        listenerPort = FreePorts.anyInterfacePort();
        String listenerArn = AlbFixtures.createListener(loadBalancerArn, targetGroupArn, listenerPort);
        cleanup.register(() -> AlbFixtures.deleteListener(listenerArn));
        AlbFixtures.awaitListenerSocket(listenerPort);
    }

    @Test
    void aFunctionIsRegisteredAndInvokedOnlyWhileItsPolicyLetsTheLoadBalancerForTheTargetGroup() {
        notRegistered();

        allow(targetGroupArn.replace("alb-permission", "another-group"));
        notRegistered();
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", targetGroupArn);
        notRegistered();
        ServiceInvokedFunctions.revoke(port, functionArn);

        allow(targetGroupArn);
        register().statusCode(200);
        request(200);

        ServiceInvokedFunctions.revoke(port, functionArn);
        clearInvocations(lambda);
        request(502);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        allow(targetGroupArn);
        request(200);
    }

    @Test
    void theAccessLogNamesTheMissingPermission() {
        AwsException refused = assertThrows(AwsException.class,
                () -> dataPlane.requireInvocable(functionArn, targetGroupArn));

        assertEquals("LambdaAccessDenied", ElbV2DataPlane.lambdaFailureReason(refused));
    }

    private void allow(String sourceArn) {
        ServiceInvokedFunctions.allow(port, functionArn, "elasticloadbalancing.amazonaws.com", sourceArn);
    }

    private ValidatableResponse register() {
        return EnforcementFixtures.query(port, AUTH, "RegisterTargets", "TargetGroupArn", targetGroupArn,
                "Targets.member.1.Id", functionArn);
    }

    private void notRegistered() {
        register().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", equalTo("elasticloadbalancing principal does not have permission"
                        + " to invoke " + functionArn + " from target group " + targetGroupArn));
        EnforcementFixtures.query(port, AUTH, "DescribeTargetHealth", "TargetGroupArn", targetGroupArn)
                .statusCode(200).body(not(containsString(functionArn)));
    }

    /** With a body and without one, since a request that has ended is dispatched on its own. */
    private void request(int status) {
        given().baseUri("http://127.0.0.1").port(listenerPort).get("/check").then().statusCode(status);
        given().baseUri("http://127.0.0.1").port(listenerPort).contentType("text/plain").body("hello")
                .post("/check").then().statusCode(status);
    }
}
