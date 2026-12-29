package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.Ec2FlowLogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Numbers of a resource that a parameter or a mapping gives. Each was read as 0 unless the template wrote it out. */
class CfnNumberFromParameterTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine("000000000000", "us-east-1",
            "my-stack", "stack/id", Map.of("Number", "60", "Name", "web"), Map.of(), Map.of(), Map.of(),
            Map.of("Numbers", mapper.readTree("{\"prod\": {\"App\": 60}}")), mapper,
            (Function<String, String>) name -> null);
    private final ProvisionContext ctx = new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");

    @ParameterizedTest
    @ValueSource(strings = {"60", "\"60\"", "{\"Ref\": \"Number\"}", "{\"Fn::Sub\": \"${Number}\"}",
            "{\"Fn::FindInMap\": [\"Numbers\", \"prod\", \"App\"]}"})
    void thePortsOfASecurityGroupsRuleAreReadHoweverTheTemplateGivesThem(String number) {
        IpPermission permission = permission("\"FromPort\": %1$s, \"ToPort\": %1$s,".formatted(number));

        assertEquals(60, permission.getFromPort());
        assertEquals(60, permission.getToPort());
    }

    @Test
    void aRuleWithoutPortsHasNone() {
        IpPermission permission = permission("");

        assertNull(permission.getFromPort());
        assertNull(permission.getToPort());
    }

    @Test
    void aPortThatIsNoNumberIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> permission("\"FromPort\": {\"Ref\": \"Name\"}, \"ToPort\": 80,"));
        assertEquals("ValidationError", refused.getErrorCode());
    }

    @Test
    void aParameterGivesTheAggregationIntervalOfAFlowLog() {
        FlowLogService flowLogs = mock(FlowLogService.class);
        FlowLog flowLog = new FlowLog();
        flowLog.setFlowLogId("fl-1");
        when(flowLogs.createFlowLog(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(),
                any(), any(), any(), any(), any())).thenReturn(flowLog);

        new Ec2FlowLogCfnProvisioner(flowLogs, mock(Ec2Service.class), CfnResourceAccesses.unchecked()).provision(
                resource("AWS::EC2::FlowLog"),
                mapper.readTree("""
                        {"ResourceId": "vpc-1", "ResourceType": "VPC", "MaxAggregationInterval": {"Ref": "Number"}}
                        """), ctx);

        verify(flowLogs).createFlowLog(any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(60),
                any(), any(), any(), any(), any());
    }

    @Test
    void aParameterGivesTheRateLimitOfAnApiDestination() {
        EventBridgeService events = mock(EventBridgeService.class);
        ApiDestination destination = new ApiDestination("orders",
                "arn:aws:events:us-east-1:000000000000:api-destination/orders/1", "arn:connection",
                "https://api.example.com/orders", "POST", 60, null);
        when(events.createApiDestination(any(), any(), any(), any(), any(), any(), any())).thenReturn(destination);

        new EventsCfnProvisioner(events, AllowingAuthorizers.allowBusKeys(),
                AllowingAuthorizers.anyEventBridgeKey(), mock(CfnOperationCaller.class),
                mock(CfnResourceAccess.class)).provision(resource("AWS::Events::ApiDestination"), mapper.readTree("""
                        {"Name": "orders", "ConnectionArn": "arn:connection", "HttpMethod": "POST",
                         "InvocationEndpoint": "https://api.example.com/orders",
                         "InvocationRateLimitPerSecond": {"Ref": "Number"}}
                        """), ctx);

        verify(events).createApiDestination(any(), any(), any(), any(), any(), eq(60), any());
    }

    private IpPermission permission(String ports) {
        JsonNode rule = mapper.readTree("{%s \"IpProtocol\": \"tcp\", \"CidrIp\": \"10.0.0.0/8\"}".formatted(ports));
        return Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(rule, ctx);
    }

    private static StackResource resource(String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Resource");
        resource.setResourceType(type);
        resource.setAttributes(new HashMap<>());
        return resource;
    }
}
