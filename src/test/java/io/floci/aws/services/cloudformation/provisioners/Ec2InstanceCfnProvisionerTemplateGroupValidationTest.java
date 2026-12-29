package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The security groups an {@code AWS::EC2::Instance} takes from its launch template are checked by the launch as
 * the ones it declares itself are: a group of another VPC fails the instance and never becomes its group.
 */
class Ec2InstanceCfnProvisionerTemplateGroupValidationTest {

    private static final String REGION = "us-east-1";
    private static final String AMI = "ami-0abcdef1234567890";

    private final Ec2Service ec2 = service();
    private final Ec2InstanceCfnProvisioner provisioner =
            new Ec2InstanceCfnProvisioner(ec2, null, null, CfnResourceAccesses.unchecked());
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void aTemplatesGroupOfAnotherVpcFailsTheLaunchAsADeclaredOneDoes() {
        Vpc vpc = ec2.createVpc(REGION, "10.42.0.0/16", false);
        Subnet subnet = ec2.createSubnet(REGION, vpc.getVpcId(), "10.42.1.0/24", REGION + "a");
        Vpc other = ec2.createVpc(REGION, "10.43.0.0/16", false);
        SecurityGroup foreign = ec2.createSecurityGroup(REGION, "foreign", "group of another VPC", other.getVpcId());
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(AMI);
        data.setSecurityGroupIds(List.of(foreign.getGroupId()));
        LaunchTemplate template = ec2.createLaunchTemplate(REGION, "with-a-foreign-group", data, List.of());

        ObjectNode declared = mapper.createObjectNode().put("ImageId", AMI).put("SubnetId", subnet.getSubnetId());
        declared.putArray("SecurityGroupIds").add(foreign.getGroupId());
        AwsException declaredFailure = assertThrows(AwsException.class, () -> launch(declared));

        ObjectNode fromTemplate = mapper.createObjectNode().put("SubnetId", subnet.getSubnetId());
        fromTemplate.putObject("LaunchTemplate").put("LaunchTemplateId", template.getLaunchTemplateId());
        AwsException templateFailure = assertThrows(AwsException.class, () -> launch(fromTemplate));

        assertEquals("InvalidParameter", templateFailure.getErrorCode());
        assertEquals(declaredFailure.getErrorCode(), templateFailure.getErrorCode());
        assertEquals(declaredFailure.getMessage(), templateFailure.getMessage());
        List<Reservation> launched = ec2.describeInstances(REGION, List.of(), Map.of());
        assertEquals(List.of(), launched, "neither launch may leave an instance");
    }

    private void launch(JsonNode properties) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Server");
        resource.setResourceType("AWS::EC2::Instance");
        resource.setAttributes(new HashMap<>());
        provisioner.provision(resource, properties, context());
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
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", null, event -> {}, null);
    }

    /** An EC2 service whose launches start no container. */
    private static Ec2Service service() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2Config = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2Config);
        when(ec2Config.mock()).thenReturn(true);
        when(ec2Config.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2ImageCatalog imageCatalog = new Ec2ImageCatalog();
        return new Ec2Service(config, mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                new AmiImageResolver(imageCatalog), imageCatalog, new Ec2InstanceTypeCatalog(),
                new InMemoryStorageFactory("000000000000"));
    }
}
