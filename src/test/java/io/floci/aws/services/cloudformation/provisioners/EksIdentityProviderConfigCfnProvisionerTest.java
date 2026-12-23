package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest.IdentityProviderConfig;
import io.floci.aws.services.eks.model.OidcIdentityProviderConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksIdentityProviderConfigCfnProvisionerTest {

    private static final String TYPE = "AWS::EKS::IdentityProviderConfig";

    private final EksService eks = mock(EksService.class);
    private final EksIdentityProviderConfigCfnProvisioner provisioner =
            new EksIdentityProviderConfigCfnProvisioner(eks);
    private final StackResource resource = ProvisionContexts.resource(TYPE, "Provider");

    @BeforeEach
    void setUp() {
        Cluster cluster = new Cluster();
        cluster.setName("c");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(eks.describeCluster("c")).thenReturn(cluster);
        when(eks.describeIdentityProviderConfig("c", named("first"))).thenReturn(provider("first"));
        when(eks.describeIdentityProviderConfig("c", named("second"))).thenReturn(provider("second"));
        resource.setPhysicalId("c/oidc/first");
        resource.getAttributes().put("IdentityProviderConfigArn", "arn:first");
    }

    @Test
    void aReplacementTakesTheProviderOffTheClusterFirstAndARollbackGivesItBack() {
        // Catches: a replacement on a cluster that takes one provider, refused because of the one it replaces.
        provisioner.provision(resource, template("second"), standalone("c/oidc/first", template("first")));

        InOrder calls = inOrder(eks);
        calls.verify(eks).disassociateIdentityProviderConfig("c", named("first"));
        calls.verify(eks).associateIdentityProviderConfig(eq("c"), any());
        assertEquals("c/oidc/second", resource.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(resource));
        calls.verify(eks).disassociateIdentityProviderConfig("c", named("second"));
        calls.verify(eks).restoreIdentityProviderConfig("c", provider("first"));
        assertEquals("c/oidc/first", resource.getPhysicalId());
        assertEquals("arn:first", resource.getAttributes().get("IdentityProviderConfigArn"));
    }

    @Test
    void aProviderThatCannotBeGivenBackIsKeptForAnotherTry() {
        // Catches: a cluster without its provider, reported as rolled back.
        AwsException refusal = new AwsException("InvalidParameterException", "no", 400);
        AwsException down = new AwsException("ServerException", "down", 500);
        when(eks.associateIdentityProviderConfig(anyString(), any())).thenThrow(refusal);
        doThrow(down).when(eks).restoreIdentityProviderConfig(anyString(), any());

        assertSame(refusal, assertThrows(AwsException.class, () -> provisioner.provision(resource,
                template("second"), standalone("c/oidc/first", template("first")))));
        assertNotNull(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));

        StackResource previous = ProvisionContexts.resource(TYPE, "Provider");
        previous.setPhysicalId("c/oidc/first");
        provisioner.mergeFailedUpdateResourceTracking(previous, resource);
        doNothing().when(eks).restoreIdentityProviderConfig(anyString(), any());
        assertTrue(provisioner.rollbackUpdate(previous));
        verify(eks, never()).disassociateIdentityProviderConfig("c", named("second"));
    }

    @Test
    void aRetainedProviderStaysAssociated() {
        // Catches: UpdateReplacePolicy: Retain losing the provider it is there to keep.
        resource.setUpdateReplacePolicy("Retain");

        provisioner.provision(resource, template("second"), standalone("c/oidc/first", template("first")));
        assertTrue(provisioner.completeUpdate(resource).complete());

        verify(eks, never()).disassociateIdentityProviderConfig(anyString(), any());
    }

    private static JsonNode template(String name) {
        return props("""
                {"ClusterName": "c", "Type": "oidc", "IdentityProviderConfigName": "%s",
                 "Oidc": {"ClientId": "kubernetes", "IssuerUrl": "https://%s.example.com"}}
                """.formatted(name, name));
    }

    private static IdentityProviderConfigRequest named(String name) {
        return new IdentityProviderConfigRequest(IdentityProviderConfig.oidc(name), null);
    }

    private static OidcIdentityProviderConfig provider(String name) {
        return new OidcIdentityProviderConfig(name, "arn:" + name, "c", "https://" + name + ".example.com",
                "kubernetes", null, null, null, null, null, Map.of(), "ACTIVE");
    }
}
