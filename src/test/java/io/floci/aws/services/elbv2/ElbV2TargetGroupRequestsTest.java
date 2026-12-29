package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.QueryRequests;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** What a request makes of a target group is taken or refused as AWS does, with its codes and texts. */
class ElbV2TargetGroupRequestsTest {

    private static final String REGION = "us-west-2";
    private static final List<String> HTTP = List.of("Protocol", "HTTP", "Port", "80", "VpcId", "vpc-a");

    private final ElbV2Service service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
            mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
    private final ElbV2QueryHandler handler = new ElbV2QueryHandler(service);

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            TargetType=lambda Port=80 | ValidationError | \
            Port cannot be specified for target groups with target type 'lambda'
            TargetType=lambda Protocol=HTTP | ValidationError | \
            Protocol cannot be specified for target groups with target type 'lambda'
            TargetType=lambda VpcId=vpc-a | ValidationError | \
            VPC ID cannot be specified for target groups with target type 'lambda'
            TargetType=ip Protocol=HTTP Port=80 | ValidationError | A VPC ID must be specified
            TargetType=ip Protocol=HTTP VpcId=vpc-a | ValidationError | A port must be specified
            TargetType=alb Protocol=HTTP Port=80 VpcId=vpc-a | InvalidConfigurationRequest | \
            Target type 'alb' is not supported for target groups with HTTP protocol
            Protocol=TCP Port=80 VpcId=vpc-a ProtocolVersion=HTTP2 | InvalidConfigurationRequest | \
            You cannot specify the protocol version for a target group with the 'TCP' protocol
            Protocol=HTTP Port=80 VpcId=vpc-a HealthCheckPath=ready | ValidationError | \
            Health check path 'ready' must begin with a '/' character and can only contain printable ASCII \
            characters, without spaces
            Protocol=HTTP Port=80 VpcId=vpc-a HealthCheckPort=8O80 | ValidationError | \
            Health check port '8O80' must be within '1-65535' or 'traffic-port'
            """)
    void aTargetGroupTakesTheSettingsOfItsKind(String parameters, String code, String message) {
        assertRefused("CreateTargetGroup", code, message,
                Stream.concat(Stream.of("Name", "group"), Stream.of(parameters.split("[ =]"))).toArray(String[]::new));
        assertRefused("DescribeTargetGroups", "TargetGroupNotFound", "One or more target groups not found",
                "Names.member.1", "group");
    }

    @Test
    void aNameHasAtMost32Characters() {
        String name = "a".repeat(33);
        assertRefused("CreateTargetGroup", "ValidationError",
                "Target group name '" + name + "' cannot be longer than '32' characters",
                "Name", name, "TargetType", "lambda");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Protocol=HTTPS Port=443 VpcId=vpc-a ProtocolVersion=", "TargetType=lambda",
            "TargetType=alb Protocol=TCP Port=80 VpcId=vpc-a", "Protocol=TCP Port=80 VpcId=vpc-a ProtocolVersion="})
    void anEmptyProtocolVersionIsNone(String parameters) {
        create(parameters.split("[ =]", -1));

        assertEquals("HTTP1", service.describeTargetGroups(REGION, null, null, List.of("group")).getFirst()
                .getProtocolVersion());
    }

    @Test
    void theHealthChecksIntervalIsNoShorterThanItsTimeout() {
        String arn = create(HTTP.toArray(String[]::new));
        String message = "Health check interval must be greater than the timeout.";

        assertRefused("ModifyTargetGroup", "ValidationError", message, "TargetGroupArn", arn,
                "HealthCheckIntervalSeconds", "5", "HealthCheckTimeoutSeconds", "30");
        assertRefused("ModifyTargetGroup", "ValidationError", message, "TargetGroupArn", arn,
                "HealthCheckTimeoutSeconds", "31");

        TargetGroup group = service.getTargetGroup(REGION, arn);
        assertEquals(List.of(30, 5), List.of(group.getHealthCheckIntervalSeconds(),
                group.getHealthCheckTimeoutSeconds()));
    }

    // Catches: a stack that can't change another setting, as its template names the old ones with every change.
    @Test
    void aTargetGroupKeepsTheHealthCheckOfAnEarlierVersion() {
        String arn = create(HTTP.toArray(String[]::new));
        TargetGroup earlier = new TargetGroup();
        earlier.setHealthCheckProtocol("HTTP");
        earlier.setHealthCheckPath("ready now");
        earlier.setHealthCheckIntervalSeconds(5);
        earlier.setHealthCheckTimeoutSeconds(10);
        service.restoreHealthCheck(REGION, arn, earlier);

        assertEquals(200, handle("ModifyTargetGroup", "TargetGroupArn", arn, "HealthCheckPath", "ready now",
                "HealthCheckIntervalSeconds", "5", "HealthCheckTimeoutSeconds", "10", "HealthyThresholdCount", "3")
                .getStatus());

        assertEquals(3, service.getTargetGroup(REGION, arn).getHealthyThresholdCount());
        assertRefused("ModifyTargetGroup", "ValidationError", "Health check path 'steady now' must begin with a '/' "
                        + "character and can only contain printable ASCII characters, without spaces",
                "TargetGroupArn", arn, "HealthCheckPath", "steady now");
    }

    @Test
    void aTargetGroupInUseIsNamedByItsArn() {
        String arn = create(HTTP.toArray(String[]::new));
        String loadBalancer = service.createLoadBalancer(REGION, "front", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of(), Map.of()).getLoadBalancerArn();
        assertEquals(200, handle("CreateListener", "LoadBalancerArn", loadBalancer, "Protocol", "HTTP", "Port", "80",
                "DefaultActions.member.1.Type", "forward", "DefaultActions.member.1.TargetGroupArn", arn).getStatus());

        assertRefused("DeleteTargetGroup", "ResourceInUse",
                "Target group '" + arn + "' is currently in use by a listener or a rule", "TargetGroupArn", arn);
    }

    private String create(String... parameters) {
        Response response = handle("CreateTargetGroup",
                Stream.concat(Stream.of("Name", "group"), Stream.of(parameters)).toArray(String[]::new));
        assertEquals(200, response.getStatus(), () -> String.valueOf(response.getEntity()));
        return XmlParser.extractFirst((String) response.getEntity(), "TargetGroupArn", null);
    }

    private void assertRefused(String action, String code, String message, String... parameters) {
        String body = (String) handle(action, parameters).getEntity();
        assertEquals(message, XmlParser.extractFirst(body, "Message", null));
        assertEquals(code, XmlParser.extractFirst(body, "Code", null));
    }

    private Response handle(String action, String... parameters) {
        return handler.handle(action, QueryRequests.params(parameters), REGION);
    }
}
