package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::DBClusterEndpoint} in isolation, with only {@link RdsService} mocked. */
class RdsDbClusterEndpointCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::RDS::DBClusterEndpoint";
    private static final String ARN = "arn:aws:rds:us-east-1:000000000000:cluster-endpoint:reports";
    private static final String BEFORE = """
            {"DBClusterIdentifier":"orders","DBClusterEndpointIdentifier":"reports","CustomEndpointType":"READER",
             "StaticMembers":["b"],"Tags":[{"Key":"env","Value":"dev"}]}""";

    private final RdsService rds = mock(RdsService.class);
    private final RdsDbClusterEndpointCfnProvisioner provisioner = new RdsDbClusterEndpointCfnProvisioner(rds);
    private final DbClusterEndpoint endpoint = new DbClusterEndpoint();

    @BeforeEach
    void setUp() {
        endpoint.setDbClusterEndpointArn(ARN);
        endpoint.setDbClusterEndpointResourceIdentifier("cluster-endpoint-1");
        endpoint.setEndpoint("host");
        endpoint.setEndpointType("CUSTOM");
        endpoint.setStatus("available");
        endpoint.setCustomEndpointType("READER");
        endpoint.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.requireClusterEndpoint(REGION, "reports")).thenReturn(endpoint);
        when(rds.createDbClusterEndpoint(any(), any(), any(), any(), any(), any(), any())).thenReturn(endpoint);
        when(rds.modifyDbClusterEndpoint(any(), any(), any(), any(), any())).thenReturn(endpoint);
        when(rds.replaceClusterEndpointSettings(any(), any(), any(), any(), any(), anyBoolean())).thenReturn(endpoint);
    }

    @Test
    void createsTheEndpointAndReportsIt() {
        StackResource created = provision(BEFORE, null);

        assertEquals(ARN, created.getPhysicalId());
        assertEquals(Map.of("DBClusterEndpointArn", ARN, "DBClusterEndpointResourceIdentifier", "cluster-endpoint-1",
                "Endpoint", "host", "EndpointType", "CUSTOM", "Status", "available",
                RdsCfnLifecycle.TAG_KEYS_ATTR, "[\"env\"]"), created.getAttributes());
        verify(rds).createDbClusterEndpoint(REGION, "orders", "reports", "READER", List.of("b"), null,
                Map.of("env", "dev"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DBClusterIdentifier", "DBClusterEndpointIdentifier", "CustomEndpointType"})
    void anEndpointWithoutARequiredPropertyCreatesNothing(String required) {
        ObjectNode props = (ObjectNode) ProvisionContexts.json(BEFORE);
        props.remove(required);

        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> provision(props.toString(), null));

        verifyNoInteractions(rds);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DBClusterEndpointArn", "DBClusterEndpointResourceIdentifier", "Endpoint", "EndpointType",
            "Status"})
    void aTemplateThatSetsAReadOnlyPropertyCreatesNothing(String property) {
        ProvisionContexts.assertReadOnlyRefused(provisioner, BEFORE, property);

        verifyNoInteractions(rds);
    }

    @Test
    void aNameThatIsTakenIsAnsweredAsCloudFormationDoes() {
        when(rds.createDbClusterEndpoint(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("DBClusterEndpointAlreadyExistsFault", "taken", 400));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + TYPE
                + "' with identifier 'reports' already exists.", () -> provision(BEFORE, null));
    }

    @Test
    void anUpdateThatNamesNoMembersKeepsThem() {
        provision(BEFORE.replace("\"StaticMembers\":[\"b\"],", "").replace("READER", "ANY"), BEFORE);

        verify(rds).modifyDbClusterEndpoint(REGION, "reports", "ANY", null, null);
        verify(rds, never()).createDbClusterEndpoint(any(), any(), any(), any(), any(), any(), any());
    }

    /** Instance b may be the writer since, which a call that names it would be refused for. */
    @Test
    void anUpdateOfTheTagsAloneNamesNoMembers() {
        endpoint.setStaticMembers(List.of("b"));

        provision(BEFORE.replace("dev", "prod"), BEFORE);

        verify(rds, never()).modifyDbClusterEndpoint(any(), any(), any(), any(), any());
        verify(rds).addTagsToResource(ARN, Map.of("env", "prod"), REGION);
    }

    /** A static list, also one that deletes have emptied, and an exclusion list are each put back as what they were. */
    @ParameterizedTest
    @CsvSource({"b, , false", ", , false", ", b, true", ", , true"})
    void aRollbackPutsBackTheMembersAndTheStacksTags(String member, String excluded, boolean exclusionList) {
        List<String> statics = member == null ? List.of() : List.of(member);
        List<String> left = excluded == null ? List.of() : List.of(excluded);
        endpoint.setExclusionList(exclusionList);
        endpoint.setStaticMembers(statics);
        endpoint.setExcludedMembers(left);
        StackResource updated = provision(BEFORE.replace("READER", "ANY").replace("\"b\"", "\"c\"")
                .replace("dev", "prod"), BEFORE);
        verify(rds).modifyDbClusterEndpoint(REGION, "reports", "ANY", List.of("c"), null);
        verify(rds).addTagsToResource(ARN, Map.of("env", "prod"), REGION);

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).replaceClusterEndpointSettings(REGION, "reports", "READER", statics, left, exclusionList);
        verify(rds).addTagsToResource(ARN, Map.of("env", "dev"), REGION);
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheMembersBack() {
        endpoint.setStaticMembers(List.of("b"));
        doThrow(new IllegalStateException()).when(rds).addTagsToResource(ARN, Map.of("env", "prod"), REGION);

        assertThrows(IllegalStateException.class,
                () -> provision(BEFORE.replace("\"b\"", "\"c\"").replace("dev", "prod"), BEFORE));

        verify(rds).replaceClusterEndpointSettings(REGION, "reports", "READER", List.of("b"), List.of(), false);
    }

    @Test
    void aStubGetsAnEndpoint() {
        StackResource stub = ProvisionContexts.stub(TYPE, "Reports");

        StackResource updated = ProvisionContexts.updated(provisioner, stub, ProvisionContexts.json(BEFORE),
                ProvisionContexts.json(BEFORE));

        assertEquals(ARN, updated.getPhysicalId());
        verify(rds, never()).modifyDbClusterEndpoint(any(), any(), any(), any(), any());
    }

    private StackResource provision(String properties, String before) {
        return ProvisionContexts.provisioned(provisioner, ARN, properties, before);
    }
}
