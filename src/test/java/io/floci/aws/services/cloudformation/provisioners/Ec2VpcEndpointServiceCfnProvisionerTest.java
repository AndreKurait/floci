package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The endpoint service CFN provisioner in isolation, with the PrivateLink service and Ec2Service mocked. */
class Ec2VpcEndpointServiceCfnProvisionerTest {

    private static final String SERVICE_ID = "vpce-svc-0123456789abcdef0";
    private static final String REGION = "us-east-1";

    private final Ec2PrivateLinkService privateLink = mock(Ec2PrivateLinkService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2VpcEndpointServiceCfnProvisioner provisioner =
            new Ec2VpcEndpointServiceCfnProvisioner(privateLink, ec2);

    private ProvisionContext ctx(String priorId) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "my-stack",
                priorId, event -> { }, JacksonConfig.jsonMapper().createObjectNode());
    }

    private VpcEndpointServiceConfiguration service() {
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration();
        service.setServiceId(SERVICE_ID);
        when(privateLink.create(any(), any(Ec2PrivateLinkService.ServiceSpec.class))).thenReturn(service);
        when(privateLink.describeOne(REGION, SERVICE_ID)).thenReturn(service);
        return service;
    }

    private static JsonNode props(String json) {
        return ProvisionContexts.props(json);
    }

    @Test
    void createWithoutAPayerResponsibilityLeavesTheServiceAsCreated() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        provisioner.provision(resource, props("{}"), ctx(null));

        assertEquals(SERVICE_ID, resource.getPhysicalId());
        verify(privateLink, never()).modifyPayerResponsibility(anyString(), anyString(), anyString());
    }

    @Test
    void createWithAPayerResponsibilityAppliesItToTheNewService() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        provisioner.provision(resource, props("{\"PayerResponsibility\": \"ServiceOwner\"}"), ctx(null));

        assertEquals(SERVICE_ID, resource.getPhysicalId());
        verify(privateLink).modifyPayerResponsibility(REGION, SERVICE_ID, "ServiceOwner");
    }

    @Test
    void updateAppliesAPayerResponsibilityTheStackAddsToTheExistingService() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        provisioner.provision(resource, props("{\"PayerResponsibility\": \"ServiceOwner\"}"), ctx(SERVICE_ID));

        verify(privateLink).update(any(), any(), any(Ec2PrivateLinkService.ServiceSpec.class));
        verify(privateLink).modifyPayerResponsibility(REGION, SERVICE_ID, "ServiceOwner");
    }

    @Test
    void updateThatDropsThePayerResponsibilityLeavesItAsItWas() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        provisioner.provision(resource, props("{}"), ctx(SERVICE_ID));

        verify(privateLink, never()).modifyPayerResponsibility(anyString(), anyString(), anyString());
    }

    @Test
    void aPayerResponsibilityTheServiceRefusesFailsTheResource() {
        service();
        doThrow(new AwsException("InvalidParameterValue", "Value (Consumer) for parameter PayerResponsibility is "
                + "invalid. Valid values: ServiceOwner", 400))
                .when(privateLink).modifyPayerResponsibility(REGION, SERVICE_ID, "Consumer");
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props("{\"PayerResponsibility\": \"Consumer\"}"), ctx(null)));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    @Test
    void permissionsKeepTheTransitGatewayAttachmentPrincipalsBesideTheAllowedOnes() {
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Permissions");

        provisioner.provision(resource, props("{\"ServiceId\": \"" + SERVICE_ID + "\", "
                + "\"AllowedPrincipals\": [\"*\"], "
                + "\"TransitGatewayAttachmentAllowedPrincipals\": [\"arn:aws:iam::111122223333:root\"]}"),
                ProvisionContexts.standalone(null, null));

        assertEquals(SERVICE_ID, resource.getPhysicalId());
        verify(privateLink).replacePermissions(REGION, SERVICE_ID, List.of("*"));
        verify(privateLink).replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID,
                List.of("arn:aws:iam::111122223333:root"));
    }

    @Test
    void permissionsWithoutTheAttachmentPrincipalsClearThem() {
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Permissions");

        provisioner.provision(resource, props("{\"ServiceId\": \"" + SERVICE_ID + "\", "
                + "\"AllowedPrincipals\": [\"*\"]}"), ProvisionContexts.standalone(null, null));

        verify(privateLink).replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of());
    }

    @Test
    void deletingThePermissionsRevokesBothKinds() {
        provisioner.delete("AWS::EC2::VPCEndpointServicePermissions", SERVICE_ID, REGION);

        verify(privateLink).replacePermissions(REGION, SERVICE_ID, List.of());
        verify(privateLink).replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of());
    }
}
