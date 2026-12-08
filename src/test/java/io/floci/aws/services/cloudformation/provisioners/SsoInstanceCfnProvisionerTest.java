package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.InstanceUpdateState;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AWS::SSO::Instance used to fall through to the generic stub, so no instance was ever created. */
class SsoInstanceCfnProvisionerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ARN = "arn:aws:sso:::instance/ssoins-0123456789abcdef";

    private final SsoAdminService sso = mock(SsoAdminService.class);
    private final SsoInstanceCfnProvisioner provisioner = new SsoInstanceCfnProvisioner(sso);
    private final ObjectMapper mapper = new ObjectMapper();

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.asText();
        });
        return new ProvisionContext(engine, "eu-west-1", ACCOUNT, "idc-stack", priorPhysicalId);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Instance");
        r.setResourceType("AWS::SSO::Instance");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static SsoInstance instance(String name) {
        return new SsoInstance(ARN, "d-0123456789", name, ACCOUNT, "eu-west-1", 0L, "ACTIVE", null, true,
                new HashMap<>());
    }

    private ObjectNode props(String name) {
        ObjectNode props = mapper.createObjectNode().put("Name", name);
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "aos");
        return props;
    }

    @Test
    void createsTheInstanceInTheStackAccountAndSetsEveryAttribute() {
        when(sso.createInstance(any(), eq(ACCOUNT), eq("eu-west-1"))).thenReturn(instance("idc"));
        StackResource r = resource();

        provisioner.provision(r, props("idc"), ctx(null));

        verify(sso).createInstance(argThat(request -> "idc".equals(request.path("Name").asText())
                && "team".equals(request.path("Tags").path(0).path("Key").asText())
                && "aos".equals(request.path("Tags").path(0).path("Value").asText())),
                eq(ACCOUNT), eq("eu-west-1"));
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(Map.of("InstanceArn", ARN, "IdentityStoreId", "d-0123456789",
                "OwnerAccountId", ACCOUNT, "Status", "ACTIVE"), r.getAttributes());
    }

    @Test
    void anUnnamedInstanceSendsNoName() {
        when(sso.createInstance(any(), eq(ACCOUNT), eq("eu-west-1"))).thenReturn(instance(null));

        provisioner.provision(resource(), mapper.createObjectNode(), ctx(null));

        verify(sso).createInstance(argThat(request -> !request.has("Name") && !request.has("Tags")),
                eq(ACCOUNT), eq("eu-west-1"));
    }

    @Test
    void anUpdateRenamesAndRetagsInPlaceWithoutCreating() {
        SsoInstance current = instance("old");
        when(sso.describeInstance(any())).thenReturn(current);
        when(sso.instanceUpdateState(current)).thenReturn(
                new InstanceUpdateState("old", false, "AWS_OWNED_KMS_KEY", null, "ENABLED", null));
        when(sso.storedTags(ARN)).thenReturn(Map.of("stale", "x", "team", "old"));
        StackResource r = resource();

        provisioner.provision(r, props("new"), ctx(ARN));

        verify(sso, never()).createInstance(any(), any(), any());
        verify(sso).updateInstance(argThat(request -> ARN.equals(request.path("InstanceArn").asText())
                && "new".equals(request.path("Name").asText())), eq(ACCOUNT));
        verify(sso).untagResource(argThat(request -> ARN.equals(request.path("ResourceArn").asText())
                && request.path("TagKeys").size() == 1 && "stale".equals(request.path("TagKeys").path(0).asText())));
        verify(sso).tagResource(argThat(request -> ARN.equals(request.path("ResourceArn").asText())
                && "aos".equals(request.path("Tags").path(0).path("Value").asText())));
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void anUnchangedNameIsNotSentAgain() {
        SsoInstance current = instance("idc");
        when(sso.describeInstance(any())).thenReturn(current);
        when(sso.instanceUpdateState(current)).thenReturn(
                new InstanceUpdateState("idc", false, "AWS_OWNED_KMS_KEY", null, "ENABLED", null));
        when(sso.storedTags(ARN)).thenReturn(Map.of("team", "aos"));

        provisioner.provision(resource(), props("idc"), ctx(ARN));

        verify(sso, never()).updateInstance(any(), any());
        verify(sso, never()).untagResource(any());
    }

    @Test
    void deleteUsesTheOwnerAccountAndToleratesAnInstanceAlreadyGone() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("OwnerAccountId", ACCOUNT);
        when(sso.describeInstance(any())).thenReturn(instance("idc"));

        provisioner.delete(r, "eu-west-1");

        verify(sso).deleteInstance(argThat(request -> ARN.equals(request.path("InstanceArn").asText())), eq(ACCOUNT));

        SsoAdminService gone = mock(SsoAdminService.class);
        when(gone.describeInstance(any())).thenThrow(
                new AwsException("ResourceNotFoundException", "IAM Identity Center instance not found", 400));
        new SsoInstanceCfnProvisioner(gone).delete(r, "eu-west-1");
        verify(gone, never()).deleteInstance(any(), any());
    }

    @Test
    void aRefusedDeleteStillFailsTheResource() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("OwnerAccountId", ACCOUNT);
        when(sso.describeInstance(any())).thenReturn(instance("idc"));
        doThrow(new AwsException("ConflictException", "Regions remain", 400))
                .when(sso).deleteInstance(any(), eq(ACCOUNT));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete(r, "eu-west-1"));
        assertEquals("ConflictException", e.getErrorCode());
    }
}
