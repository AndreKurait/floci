package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::DBProxyEndpoint} in isolation, with only {@link RdsService} mocked. */
class RdsDbProxyEndpointCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "readers";
    private static final String BEFORE = """
            {"DBProxyEndpointName":"readers","DBProxyName":"proxy","VpcSubnetIds":["a","b"],"TargetRole":"READ_ONLY",
             "VpcSecurityGroupIds":["sg-1"],"Tags":[{"Key":"env","Value":"dev"}]}""";

    private final RdsService rds = mock(RdsService.class);
    private final RdsDbProxyEndpointCfnProvisioner provisioner = new RdsDbProxyEndpointCfnProvisioner(rds);
    private final DbProxyEndpoint endpoint = endpoint(NAME);

    @BeforeEach
    void setUp() {
        endpoint.setVpcSecurityGroupIds(List.of("sg-1"));
        endpoint.setTargetRole("READ_ONLY");
        endpoint.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.describeDbProxyEndpoints(REGION, null, NAME, null, null))
                .thenReturn(new RdsService.ProxyEndpointPage(List.of(endpoint), null));
        when(rds.modifyDbProxyEndpoint(eq(REGION), eq(NAME), any(), any())).thenReturn(endpoint);
        when(rds.createDbProxyEndpoint(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> endpoint(call.getArgument(2)));
    }

    @Test
    void createsTheEndpointAndReportsIt() {
        StackResource created = provision(BEFORE, null);

        assertEquals(NAME, created.getPhysicalId());
        assertEquals("arn:readers", created.getAttributes().get("DBProxyEndpointArn"));
        assertEquals("host", created.getAttributes().get("Endpoint"));
        assertEquals("false", created.getAttributes().get("IsDefault"));
        assertEquals("vpc-1", created.getAttributes().get("VpcId"));
        verify(rds).createDbProxyEndpoint(REGION, "proxy", NAME, List.of("a", "b"), List.of("sg-1"), "READ_ONLY", null,
                Map.of("env", "dev"));
    }

    @ParameterizedTest
    @CsvSource({"DBProxyEndpointName, DBProxyName", "DBProxyName, DBProxyEndpointName"})
    void anEndpointWithoutARequiredNameCreatesNothing(String given, String required) {
        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> provision("{\"" + given + "\":\"proxy\"}", null));

        verifyNoInteractions(rds);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DBProxyEndpointArn", "Endpoint", "IsDefault", "VpcId"})
    void aTemplateThatSetsAReadOnlyPropertyCreatesNothing(String property) {
        ProvisionContexts.assertReadOnlyRefused(provisioner, BEFORE, property);

        verifyNoInteractions(rds);
    }

    @Test
    void anotherProxyMakesANewEndpointUnderAnotherName() {
        String moved = BEFORE.replace("\"proxy\"", "\"other\"");

        AwsRefusals.assertRefused("ValidationError", CfnExceptions.customNamedReplacement(NAME).getMessage(),
                () -> provision(moved, BEFORE));
        StackResource replaced = provision(moved.replace("readers", "renamed"), BEFORE);

        assertEquals("renamed", replaced.getPhysicalId());
        verify(rds, never()).modifyDbProxyEndpoint(any(), any(), any(), any());
        verify(rds, never()).deleteDbProxyEndpoint(any(), any());
    }

    @Test
    void aChangedTargetRoleIsRefusedBeforeAnythingChanges() {
        AwsRefusals.assertRefused("ValidationError", "TargetRole is a create-only property and cannot be updated.",
                () -> provision(BEFORE.replace("READ_ONLY", "READ_WRITE").replace("sg-1", "sg-2"), BEFORE));

        verify(rds, never()).modifyDbProxyEndpoint(any(), any(), any(), any());
        verify(rds, never()).addTagsToResource(any(), any(), any());
    }

    @Test
    void aNameThatIsTakenIsAnsweredAsCloudFormationDoes() {
        when(rds.createDbProxyEndpoint(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("DBProxyEndpointAlreadyExistsFault", "taken", 400));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::RDS::DBProxyEndpoint' with identifier '"
                + NAME + "' already exists.", () -> provision(BEFORE, null));
    }

    @Test
    void anUpdateThatNamesNoGroupsKeepsThem() {
        provision(BEFORE.replace("\"VpcSecurityGroupIds\":[\"sg-1\"],", ""), BEFORE);

        verify(rds).modifyDbProxyEndpoint(REGION, NAME, null, null);
    }

    @Test
    void aRollbackPutsBackTheGroupsAndTheStacksTags() {
        StackResource updated = provision(BEFORE.replace("sg-1", "sg-2").replace("dev", "prod"), BEFORE);
        verify(rds).modifyDbProxyEndpoint(REGION, NAME, null, List.of("sg-2"));
        verify(rds).addTagsToResource("arn:readers", Map.of("env", "prod"), REGION);

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).modifyDbProxyEndpoint(REGION, NAME, null, List.of("sg-1"));
        verify(rds).addTagsToResource("arn:readers", Map.of("env", "dev"), REGION);
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheGroupsBack() {
        doThrow(new IllegalStateException()).when(rds).addTagsToResource("arn:readers", Map.of("env", "prod"), REGION);

        assertThrows(IllegalStateException.class,
                () -> provision(BEFORE.replace("sg-1", "sg-2").replace("dev", "prod"), BEFORE));

        verify(rds).modifyDbProxyEndpoint(REGION, NAME, null, List.of("sg-1"));
    }

    private static DbProxyEndpoint endpoint(String name) {
        DbProxyEndpoint endpoint = new DbProxyEndpoint();
        endpoint.setDbProxyEndpointName(name);
        endpoint.setDbProxyEndpointArn("arn:" + name);
        endpoint.setEndpoint("host");
        endpoint.setVpcId("vpc-1");
        return endpoint;
    }

    private StackResource provision(String properties, String before) {
        return ProvisionContexts.provisioned(provisioner, NAME, properties, before);
    }
}
