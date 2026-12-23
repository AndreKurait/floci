package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.CustomerManagedPolicyReference;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.PermissionsBoundary;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The order of an update's requests: wherever it stops, the permission set allows no more than before or after it. */
class SsoPermissionSetCfnProvisionerTest {

    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-7223b02a5d9f7c8e";
    private static final String ARN = "arn:aws:sso:::permissionSet/ssoins-7223b02a5d9f7c8e/ps-0123456789abcdef";
    private static final String OLD = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String NEW = "arn:aws:iam::aws:policy/SecurityAudit";
    private static final JsonNode BEFORE = json("{\"InstanceArn\":\"" + INSTANCE + "\",\"Name\":\"set\"}");

    private final SsoAdminService sso = mock(SsoAdminService.class);
    private final SsoPermissionSetCfnProvisioner provisioner =
            new SsoPermissionSetCfnProvisioner(sso, CfnResourceAccesses.unchecked());

    @Test
    void anotherBoundaryComesAfterWhatGoesAndBeforeWhatIsAdded() {
        update(new PermissionsBoundary(null, OLD), ",\"PermissionsBoundary\":{\"ManagedPolicyArn\":\"" + NEW + "\"}");

        InOrder order = inOrder(sso);
        order.verify(sso).detachPolicy(INSTANCE, ARN, OLD);
        order.verify(sso).detachCustomerManagedPolicyReference(any());
        order.verify(sso).deleteInlinePolicy(INSTANCE, ARN);
        order.verify(sso).putPermissionsBoundary(any());
        order.verify(sso).putInlinePolicy(eq(INSTANCE), eq(ARN), any());
        order.verify(sso).attachPolicy(INSTANCE, ARN, NEW);
    }

    @Test
    void aBoundaryThatIsDroppedGoesLast() {
        update(new PermissionsBoundary(null, OLD), "");

        InOrder order = inOrder(sso);
        order.verify(sso).detachPolicy(INSTANCE, ARN, OLD);
        order.verify(sso).attachPolicy(INSTANCE, ARN, NEW);
        order.verify(sso).updatePermissionSet(any());
        order.verify(sso).deletePermissionsBoundary(INSTANCE, ARN);
        verify(sso, never()).deleteInlinePolicy(any(), any());
    }

    /** Replaces the managed and inline policies, drops the customer managed one and changes the description. */
    private void update(PermissionsBoundary boundary, String boundaryProperty) {
        when(sso.getPermissionSet(INSTANCE, ARN)).thenReturn(new PermissionSet(ARN, "set", "one", "PT1H", null,
                Map.of(OLD, "ReadOnlyAccess"), Map.of("own\n/", new CustomerManagedPolicyReference("own", "/")),
                "{\"Version\":\"old\"}", boundary, Map.of(), 0L));
        StackResource resource = ProvisionContexts.resource("AWS::SSO::PermissionSet", "Set");
        resource.setPhysicalId(ARN + "|" + INSTANCE);
        resource.getAttributes().put("PermissionSetArn", ARN);

        StackResource updated = provisionUpdate(provisioner, resource, json("{\"InstanceArn\":\"" + INSTANCE
                + "\",\"Name\":\"set\",\"Description\":\"two\",\"ManagedPolicies\":[\"" + NEW + "\"],"
                + "\"InlinePolicy\":{\"Version\":\"new\"}" + boundaryProperty + "}"),
                standalone(ARN + "|" + INSTANCE, BEFORE));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
    }
}
