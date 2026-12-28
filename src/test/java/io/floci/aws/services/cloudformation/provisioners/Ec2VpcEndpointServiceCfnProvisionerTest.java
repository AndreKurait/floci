package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The endpoint service CFN provisioner in isolation, with the PrivateLink service and Ec2Service mocked. */
class Ec2VpcEndpointServiceCfnProvisionerTest {

    private static final String SERVICE_ID = "vpce-svc-0123456789abcdef0";
    private static final String REGION = "us-east-1";
    private static final String SERVICE_ARN = "arn:aws:ec2:*:*:vpc-endpoint-service/";
    private static final String MODIFY_PERMISSIONS = "ec2:ModifyVpcEndpointServicePermissions";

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

    private VpcEndpointServiceConfiguration service(String principal) {
        VpcEndpointServiceConfiguration service = service();
        allow(service, principal);
        return service;
    }

    private static void allow(VpcEndpointServiceConfiguration service, String principal) {
        VpcEndpointServicePermission permission = new VpcEndpointServicePermission();
        permission.setPrincipal(principal);
        service.setAllowedPrincipals(List.of(permission));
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

        // ModifyVpcEndpointServiceConfiguration does not take it, and the update leaves everything else.
        verify(privateLink, never()).update(any(), any(), any(Ec2PrivateLinkService.ServiceSpec.class));
        verify(privateLink).modifyPayerResponsibility(REGION, SERVICE_ID, "ServiceOwner");
    }

    @Test
    void updateThatDropsThePayerResponsibilityLeavesItAsItWas() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");

        provisioner.provision(resource, props("{}"), ctx(SERVICE_ID));

        verify(privateLink, never()).modifyPayerResponsibility(anyString(), anyString(), anyString());
    }

    // Catches: with rollback disabled a failed update left the tag it had added, and the next update, whose template
    // does not have it, took it for one added outside the stack.
    @Test
    void theUpdateAfterAFailedOneRemovesATagThatOneAdded() {
        service();
        when(ec2.describeTags(REGION, Map.of("resource-id", List.of(SERVICE_ID)))).thenReturn(List.of(
                Map.of("key", "Kept", "value", "kept"), Map.of("key", "Added", "value", "added"),
                Map.of("key", "Other", "value", "by hand")));
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointService", "Service");
        resource.getAttributes().put("__FlociDeclaredTagKeys", "[\"Kept\"]");
        String kept = "{\"Key\": \"Kept\", \"Value\": \"kept\"}";

        provisioner.provision(resource, props("{\"Tags\": [" + kept + "]}"),
                ProvisionContexts.afterAFailedUpdate(ProvisionContexts.standalone(SERVICE_ID, props(
                        "{\"Tags\": [" + kept + ", {\"Key\": \"Added\", \"Value\": \"added\"}]}"))));

        verify(ec2).deleteTags(eq(REGION), eq(List.of(SERVICE_ID)), argThat(removed ->
                List.of("Added").equals(removed.stream().map(Tag::getKey).toList())));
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
    void aServiceWhosePayerItsCallerMayNotSetIsNotLeftBehind() {
        service();

        StackResource refused = provisionAs("AWS::EC2::VPCEndpointService", null, "{\"PayerResponsibility\":"
                + "\"ServiceOwner\"}", null, "ec2:*VpcEndpointServiceConfiguration*", "*");

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("ec2:ModifyVpcEndpointServicePayerResponsibility"),
                refused.getStatusReason());
        verify(privateLink).delete(REGION, List.of(SERVICE_ID));
        verify(privateLink, never()).modifyPayerResponsibility(anyString(), anyString(), anyString());
    }

    /** The update may still fail, so the service keeps its permissions until that is done. */
    @Test
    void permissionsThatMoveToAnotherServiceAreRevokedAfterwardsWhereTheyMayBe() {
        service();
        StackResource moved = movedPermissions();

        assertEquals("CREATE_COMPLETE", moved.getStatus(), moved.getStatusReason());
        assertEquals(SERVICE_ID, moved.getPhysicalId());
        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of("*"), List.of());
        UpdateCleanupResult refused = dispatcher(MODIFY_PERMISSIONS, SERVICE_ARN + SERVICE_ID)
                .completeUpdate(moved, REGION);
        assertFalse(refused.complete());
        assertTrue(refused.failureReason().contains("vpc-endpoint-service/vpce-svc-old"), refused.failureReason());
        verify(privateLink, never()).replaceAllPermissions(eq(REGION), eq("vpce-svc-old"), any(), any());

        assertTrue(dispatcher(MODIFY_PERMISSIONS, SERVICE_ARN + "vpce-svc-old")
                .completeUpdate(movedPermissions(), REGION).complete());
        verify(privateLink).replaceAllPermissions(REGION, "vpce-svc-old", List.of(), List.of());
    }

    @Test
    void permissionsThatMovedToAnotherServiceAreThoseOfTheOldOneAgainAfterARollback() {
        service();
        StackResource moved = movedPermissions();

        assertTrue(dispatcher(MODIFY_PERMISSIONS, SERVICE_ARN + SERVICE_ID)
                .rollbackUpdate(moved, REGION, event -> { }));

        assertEquals("vpce-svc-old", moved.getPhysicalId());
        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of(), List.of());
        verify(privateLink, never()).replaceAllPermissions(eq(REGION), eq("vpce-svc-old"), any(), any());
    }

    /** Those that another resource of the stack had given the service, or anyone else. */
    @Test
    void theServiceThatPermissionsMovedToHasItsFormerOnesAgainAfterARollback() {
        service("arn:aws:iam::111122223333:root");
        StackResource moved = movedPermissions();
        CfnResourceDispatcher allowed = dispatcher(MODIFY_PERMISSIONS, SERVICE_ARN + SERVICE_ID);

        AwsException refused = assertThrows(AwsException.class, () -> dispatcher(MODIFY_PERMISSIONS,
                SERVICE_ARN + "vpce-svc-old").rollbackUpdate(moved, REGION, event -> { }));
        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(SERVICE_ID, moved.getPhysicalId());

        List<String> former = List.of("arn:aws:iam::111122223333:root");
        doThrow(new AwsException("InternalError", "Not now", 500)).doNothing()
                .when(privateLink).replaceAllPermissions(REGION, SERVICE_ID, former, List.of());
        assertThrows(AwsException.class, () -> allowed.rollbackUpdate(moved, REGION, event -> { }));
        assertTrue(allowed.rollbackUpdate(moved, REGION, event -> { }));

        assertEquals("vpce-svc-old", moved.getPhysicalId());
        verify(privateLink, times(2)).replaceAllPermissions(REGION, SERVICE_ID, former, List.of());
        verify(privateLink, never()).replaceAllPermissions(REGION, SERVICE_ID, List.of(), List.of());
        assertFalse(moved.getAttributes().containsKey("__FlociEndpointPermissionsTakeover"));
    }

    @Test
    void permissionsThatAreCreatedOverOthersGiveThemBackUntilTheStackIsDone() {
        service("arn:aws:iam::111122223333:root");
        StackResource undone = createdPermissions();
        StackResource committed = createdPermissions();

        assertTrue(provisioner.undoTakeover(undone, REGION));
        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of("arn:aws:iam::111122223333:root"),
                List.of());

        assertTrue(CfnRollback.commitCreate(committed));
        assertFalse(provisioner.undoTakeover(committed, REGION));
    }

    /** Another resource of the stack that names the service keeps it only with what it wrote there. */
    @Test
    void deletingPermissionsLeavesThoseAnotherResourceOfTheStackWrote() {
        VpcEndpointServiceConfiguration service = service();
        StackResource peer = createdPermissions();
        StackResource former = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Former");
        former.setPhysicalId(SERVICE_ID);

        allow(service, "*");
        provisioner.delete(former, REGION, List.of(peer));
        verify(privateLink, never()).replaceAllPermissions(REGION, SERVICE_ID, List.of(), List.of());

        allow(service, "arn:aws:iam::111122223333:root");
        provisioner.delete(former, REGION, List.of(peer));
        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of(), List.of());
    }

    private StackResource createdPermissions() {
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Permissions");
        provisioner.provision(resource, props("{\"ServiceId\": \"" + SERVICE_ID + "\", "
                + "\"AllowedPrincipals\": [\"*\"]}"), ProvisionContexts.standalone(null, null));
        return resource;
    }

    private StackResource movedPermissions() {
        String permissions = "{\"ServiceId\":\"%s\",\"AllowedPrincipals\":[\"*\"]}";
        return provisionAs("AWS::EC2::VPCEndpointServicePermissions", "vpce-svc-old", permissions.formatted(SERVICE_ID),
                permissions.formatted("vpce-svc-old"), MODIFY_PERMISSIONS, SERVICE_ARN + SERVICE_ID);
    }

    private CfnResourceDispatcher dispatcher(String action, String resource) {
        CfnResourceAccess access = CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Action": "%s", "Resource": "%s"}}""".formatted(action, resource));
        return new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                new CloudFormationResourceRegistry(List.of(provisioner)), mock(CfnDynamicReferences.class), null,
                access);
    }

    private StackResource provisionAs(String type, String prior, String properties, String priorProperties,
                                      String action, String resource) {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return dispatcher(action, resource).provision("Resource", type, props(properties),
                CloudFormationTemplateEngine.standalone("000000000000", REGION, "my-stack", mapper, value -> value),
                REGION, "000000000000", "my-stack", prior, prior == null ? null : Map.of(), event -> { },
                priorProperties == null ? null : props(priorProperties));
    }

    @Test
    void permissionsKeepTheTransitGatewayAttachmentPrincipalsBesideTheAllowedOnes() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Permissions");

        provisioner.provision(resource, props("{\"ServiceId\": \"" + SERVICE_ID + "\", "
                + "\"AllowedPrincipals\": [\"*\"], "
                + "\"TransitGatewayAttachmentAllowedPrincipals\": [\"arn:aws:iam::111122223333:root\"]}"),
                ProvisionContexts.standalone(null, null));

        assertEquals(SERVICE_ID, resource.getPhysicalId());
        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of("*"),
                List.of("arn:aws:iam::111122223333:root"));
    }

    @Test
    void permissionsWithoutTheAttachmentPrincipalsClearThem() {
        service();
        StackResource resource = ProvisionContexts.resource("AWS::EC2::VPCEndpointServicePermissions", "Permissions");

        provisioner.provision(resource, props("{\"ServiceId\": \"" + SERVICE_ID + "\", "
                + "\"AllowedPrincipals\": [\"*\"]}"), ProvisionContexts.standalone(null, null));

        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of("*"), List.of());
    }

    @Test
    void deletingThePermissionsRevokesBothKinds() {
        provisioner.delete("AWS::EC2::VPCEndpointServicePermissions", SERVICE_ID, REGION);

        verify(privateLink).replaceAllPermissions(REGION, SERVICE_ID, List.of(), List.of());
    }
}
