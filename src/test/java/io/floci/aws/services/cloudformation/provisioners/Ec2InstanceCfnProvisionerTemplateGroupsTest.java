package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which security groups an {@code AWS::EC2::Instance} launches in when it names a launch template: the
 * template's only where the instance declares none of its own. A template's groups are instance-level ones, which
 * RunInstances refuses beside network interfaces, so a declared primary interface beside them is refused.
 */
class Ec2InstanceCfnProvisionerTemplateGroupsTest {

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final TestTime time = TestTime.create();
    private final Ec2InstanceCfnProvisioner provisioner =
            new Ec2InstanceCfnProvisioner(ec2, null, null, CfnResourceAccesses.unchecked(), time::nanoTime,
                    time::sleepAdvancing);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void aLaunchTemplatesGroupsApplyWhenTheInstanceDeclaresNone() throws Exception {
        templateWithGroups("sg-template");

        launch("""
                {"SubnetId":"subnet-1","LaunchTemplate":{"LaunchTemplateId":"lt-1","Version":"1"}}
                """);

        verifyLaunchedIn(List.of("sg-template"));
    }

    @Test
    void theInstancesOwnGroupsWinOverItsLaunchTemplates() throws Exception {
        templateWithGroups("sg-template");

        launch("""
                {"SubnetId":"subnet-1","SecurityGroupIds":["sg-own"],
                 "LaunchTemplate":{"LaunchTemplateId":"lt-1","Version":"1"}}
                """);

        verifyLaunchedIn(List.of("sg-own"));
    }

    // Catches: a declared primary interface launched beside a template's groups, in the interface's groups or in the
    // VPC's default one, where RunInstances refuses the request it merges from the two.
    @ParameterizedTest
    @ValueSource(strings = {",\"GroupSet\":[\"sg-primary\"]", ""})
    void aDeclaredPrimaryInterfaceBesideALaunchTemplatesGroupsIsRefused(String groupSet) {
        templateWithGroups("sg-template");

        AwsException refused = assertThrows(AwsException.class, () -> launch("""
                {"LaunchTemplate":{"LaunchTemplateId":"lt-1","Version":"1"},"NetworkInterfaces":[
                  {"DeviceIndex":0,"SubnetId":"subnet-1"%s}
                ]}
                """.formatted(groupSet)));

        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        assertEquals("Network interfaces and an instance-level security groups may not be specified on the same request",
                refused.getMessage());
        verify(ec2, never()).runInstances(anyString(), any(), anyString(), anyInt(), anyInt(), any(), anyList(),
                any(), any(), anyList(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any());
    }

    @Test
    void aDeclaredPrimaryInterfaceBesideATemplateWithoutGroupsLaunchesInItsOwn() throws Exception {
        templateWithGroups(null);

        launch("""
                {"LaunchTemplate":{"LaunchTemplateId":"lt-1","Version":"1"},"NetworkInterfaces":[
                  {"DeviceIndex":0,"SubnetId":"subnet-1","GroupSet":["sg-primary"]}
                ]}
                """);

        verifyLaunchedIn(List.of("sg-primary"));
    }

    /** Version 1 of launch template lt-1, supplying image ami-1 and the security group {@code groupId}, if any. */
    private void templateWithGroups(String groupId) {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId("ami-1");
        data.setSecurityGroupIds(groupId == null ? List.of() : List.of(groupId));
        LaunchTemplate template = new LaunchTemplate();
        template.setLaunchTemplateId("lt-1");
        template.setLatestVersionNumber("1");
        template.setData(data);
        when(ec2.launchTemplateVersion("us-east-1", "lt-1", null, "1")).thenReturn(template);
    }

    private void launch(String properties) throws Exception {
        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        Reservation reservation = new Reservation();
        reservation.getInstances().add(instance);
        when(ec2.runInstances(anyString(), any(), anyString(), anyInt(), anyInt(), any(), anyList(),
                any(), any(), anyList(), any(), any(), any(), any(), anyInt(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any())).thenReturn(reservation);
        StackResource resource = new StackResource();
        resource.setLogicalId("Server");
        resource.setResourceType("AWS::EC2::Instance");
        resource.setAttributes(new HashMap<>());
        provisioner.provision(resource, mapper.readTree(properties), context());
    }

    private void verifyLaunchedIn(List<String> groupIds) {
        verify(ec2).runInstances(eq("us-east-1"), eq("ami-1"), eq("t3.micro"), eq(1), eq(1), any(),
                eq(groupIds), eq("subnet-1"), any(), anyList(), any(), any(), any(),
                any(), anyInt(), any(), any(), any(), any(), anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                any());
    }

    private static ProvisionContext context() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", null, event -> {}, null);
    }
}
