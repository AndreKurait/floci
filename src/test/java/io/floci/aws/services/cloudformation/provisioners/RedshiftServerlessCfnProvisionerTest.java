package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourcePolicies;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.NamespaceUpdateSnapshot;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSharedSnapshots;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSnapshotCopyService;
import io.floci.aws.services.redshiftserverless.WorkgroupSettings;
import io.floci.aws.services.redshiftserverless.model.ConfigParameter;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.PricePerformanceTarget;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.services.redshiftserverless.model.SnapshotCopyConfiguration;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Redshift Serverless CFN provisioner in isolation, against a mocked service. */
class RedshiftServerlessCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE_TYPE = "AWS::RedshiftServerless::Namespace";
    private static final String WORKGROUP_TYPE = "AWS::RedshiftServerless::Workgroup";
    private static final String GENERATED_NAME = "my-stack-myresource-12345678";
    private static final String NAMESPACE_ARN = "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/ns-id";
    private static final String WORKGROUP_ARN = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/wg-id";
    private static final String ADMIN_SECRET_ARN =
            "arn:aws:secretsmanager:us-east-1:000000000000:secret:admin-abcdef";
    private static final String ADMIN_SECRET_KEY = "arn:aws:kms:us-east-1:000000000000:key/admin-key";

    private final RedshiftServerlessService service = mock(RedshiftServerlessService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final RedshiftServerlessSnapshotCopyService snapshotCopies =
            mock(RedshiftServerlessSnapshotCopyService.class);
    private final RedshiftResourcePolicies resourcePolicies = mock(RedshiftResourcePolicies.class);
    private final RedshiftServerlessSharedSnapshots sharedSnapshots = mock(RedshiftServerlessSharedSnapshots.class);
    private final RedshiftKeyAccess keyAccess = mock(RedshiftKeyAccess.class);
    private final RedshiftServerlessCfnProvisioner provisioner = new RedshiftServerlessCfnProvisioner(service,
            operationCaller, snapshotCopies, resourcePolicies, sharedSnapshots, keyAccess);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void noSnapshotCopyConfigurationsYet() {
        copiesOfTheNamespace();
    }

    private void copiesOfTheNamespace(SnapshotCopyConfiguration... stored) {
        when(snapshotCopies.listSnapshotCopyConfigurations(any(), any(), any(), any()))
                .thenReturn(new PaginatedResult<>(List.of(stored), null));
    }

    private static SnapshotCopyConfiguration copy(String id, String destinationRegion, String kmsKeyId,
                                                  Integer retention) {
        SnapshotCopyConfiguration configuration = new SnapshotCopyConfiguration();
        configuration.setSnapshotCopyConfigurationId(id);
        configuration.setNamespaceName("my-ns");
        configuration.setDestinationRegion(destinationRegion);
        configuration.setDestinationKmsKeyId(kmsKeyId);
        configuration.setSnapshotRetentionPeriod(retention);
        return configuration;
    }

    private void anExistingNamespace() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), any(), any(), any(), any(), anyList(), anyList(), eq(false),
                any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext namedNamespaceContext(String priorPhysicalId) {
        return ctx(priorPhysicalId, mapper.createObjectNode().put("NamespaceName", priorPhysicalId));
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode previous) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> inv.getArgument(0).toString());
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId, event -> {}, previous);
    }

    private static StackResource resource(String type, String priorPhysicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyResource");
        r.setResourceType(type);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static Namespace namespace(String name) {
        Namespace namespace = new Namespace();
        namespace.setNamespaceName(name);
        namespace.setNamespaceId("ns-id");
        namespace.setNamespaceArn(NAMESPACE_ARN);
        namespace.setAdminUsername("admin");
        namespace.setDbName("dev");
        namespace.setKmsKeyId("AWS_OWNED_KMS_KEY");
        namespace.setIamRoles(new ArrayList<>(List.of("arn:aws:iam::000000000000:role/a")));
        namespace.setLogExports(new ArrayList<>(List.of("userlog")));
        namespace.setStatus("AVAILABLE");
        namespace.setCreationDate(Instant.parse("2026-10-03T00:00:00Z"));
        return namespace;
    }

    private static Workgroup workgroup(String name, String namespaceName) {
        Workgroup workgroup = new Workgroup();
        workgroup.setWorkgroupName(name);
        workgroup.setWorkgroupId("wg-id");
        workgroup.setWorkgroupArn(WORKGROUP_ARN);
        workgroup.setNamespaceName(namespaceName);
        workgroup.setBaseCapacity(32);
        workgroup.setTrackName("current");
        workgroup.setStatus("AVAILABLE");
        workgroup.setCreationDate(Instant.parse("2026-10-03T00:00:00Z"));
        workgroup.setSecurityGroupIds(new ArrayList<>(List.of("sg-1", "sg-2")));
        workgroup.setEndpoint(new Endpoint("localhost", 7100));
        workgroup.setConfigParameters(new ArrayList<>(List.of(new ConfigParameter("datestyle", "ISO, MDY"))));
        return workgroup;
    }

    /** The attribute as Fn::GetAtt resolves it, from the text the stack stores. */
    private JsonNode resolved(StackResource r, String attribute) {
        return provisioner.attributeValue(r.getResourceType(), attribute, r.getAttributes().get(attribute));
    }

    /** Stacks saved by an earlier version hold this text, so it must keep resolving. */
    @Test
    void listAttributesOfASavedStackResolveToLists() {
        JsonNode subnets = mapper.valueToTree(List.of("subnet-1", "subnet-2"));

        assertEquals(subnets, provisioner.attributeValue(WORKGROUP_TYPE, "Workgroup.SubnetIds", "subnet-1,subnet-2"));
        assertEquals(mapper.createArrayNode(),
                provisioner.attributeValue(WORKGROUP_TYPE, "Workgroup.SecurityGroupIds", ""));
        assertEquals("my-ns",
                provisioner.attributeValue(WORKGROUP_TYPE, "Workgroup.NamespaceName", "my-ns").stringValue());
    }

    @Test
    void createNamespaceSendsPropertiesAndRecordsEveryDottedAttribute() {
        when(service.createNamespace(eq("my-ns"), eq("admin"), eq("Secret123"), eq("analytics"), isNull(),
                isNull(), anyList(), anyList(), anyMap(), isNull(), isNull(), eq(REGION), isNull()))
                .thenReturn(namespace("my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("AdminUsername", "admin");
        props.put("AdminUserPassword", "Secret123");
        props.put("DbName", "analytics");
        props.putObject("Tags").put("env", "dev");
        StackResource r = resource(NAMESPACE_TYPE, null);

        provisioner.provision(r, props, ctx(null));

        assertEquals("my-ns", r.getPhysicalId());
        Map<String, String> attributes = r.getAttributes();
        assertEquals("my-ns", attributes.get("Namespace.NamespaceName"));
        assertEquals("ns-id", attributes.get("Namespace.NamespaceId"));
        assertEquals(NAMESPACE_ARN, attributes.get("Namespace.NamespaceArn"));
        assertEquals("dev", attributes.get("Namespace.DbName"));
        assertEquals("AWS_OWNED_KMS_KEY", attributes.get("Namespace.KmsKeyId"));
        assertEquals("AVAILABLE", attributes.get("Namespace.Status"));
        assertEquals("2026-10-03T00:00:00Z", attributes.get("Namespace.CreationDate"));
        assertEquals("admin", attributes.get("Namespace.AdminUsername"));
        assertEquals(mapper.valueToTree(List.of("arn:aws:iam::000000000000:role/a")),
                resolved(r, "Namespace.IamRoles"));
        assertEquals(mapper.valueToTree(List.of("userlog")), resolved(r, "Namespace.LogExports"));
        assertFalse(attributes.containsKey("Namespace.DefaultIamRoleArn"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);
        verify(service).createNamespace(eq("my-ns"), eq("admin"), eq("Secret123"), eq("analytics"), isNull(),
                isNull(), anyList(), anyList(), tags.capture(), isNull(), isNull(), eq(REGION), isNull());
        assertEquals(Map.of("env", "dev"), tags.getValue());
    }

    @Test
    void namespaceRollbackRetainsSnapshotOnFailureAndRestoresAttributesOnRetry() throws Exception {
        Namespace previous = namespace("existing-ns");
        previous.setAdminUserPassword("Original123!");
        previous.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        NamespaceUpdateSnapshot snapshot = new NamespaceUpdateSnapshot(previous, null);
        when(service.getNamespace("existing-ns", REGION)).thenReturn(previous);
        when(service.snapshotNamespaceUpdate("existing-ns", REGION)).thenReturn(snapshot);
        when(service.reconcileNamespace(eq("existing-ns"), any(), any(), any(), any(), anyList(), anyList(),
                eq(false), any(), eq(REGION), isNull())).thenReturn(namespace("existing-ns"));
        StackResource resource = resource(NAMESPACE_TYPE, "existing-ns");
        resource.getAttributes().put("Namespace.NamespaceArn", NAMESPACE_ARN);
        Map<String, String> previousAttributes = Map.copyOf(resource.getAttributes());
        provisioner.provision(resource, mapper.readTree("""
                {"NamespaceName":"existing-ns", "AdminUserPassword":"Changed123!", "ManageAdminPassword":false}
                """), namedNamespaceContext("existing-ns"));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doThrow(new IllegalStateException("Backend unavailable")).when(service).restoreNamespaceUpdate(any(), eq(REGION));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doNothing().when(service).restoreNamespaceUpdate(any(), eq(REGION));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(previousAttributes, resource.getAttributes());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        ArgumentCaptor<NamespaceUpdateSnapshot> restored = ArgumentCaptor.forClass(NamespaceUpdateSnapshot.class);
        verify(service, times(2)).restoreNamespaceUpdate(restored.capture(), eq(REGION));
        assertEquals("Original123!", restored.getValue().namespace().getAdminUserPassword());
        assertEquals(ADMIN_SECRET_ARN, restored.getValue().namespace().getAdminPasswordSecretArn());
    }

    /** The rollback of the update before was skipped; since then the password was changed outside the stack. */
    @Test
    void theNextNamespaceUpdateIsUndoneToThePasswordItFound() throws Exception {
        Namespace first = namespace("existing-ns");
        first.setAdminUserPassword("Original123!");
        Namespace found = namespace("existing-ns");
        found.setAdminUserPassword("Outside123!");
        when(service.getNamespace("existing-ns", REGION)).thenReturn(found);
        when(service.snapshotNamespaceUpdate("existing-ns", REGION)).thenReturn(
                new NamespaceUpdateSnapshot(first, null), new NamespaceUpdateSnapshot(found, null));
        when(service.reconcileNamespace(eq("existing-ns"), any(), any(), any(), any(), anyList(), anyList(),
                eq(false), any(), eq(REGION), isNull())).thenReturn(found);
        StackResource resource = resource(NAMESPACE_TYPE, "existing-ns");
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"existing-ns", "LogExports":["userlog"]}
                """);
        provisioner.provision(resource, props, namedNamespaceContext("existing-ns"));
        String skipped = resource.getAttributes().get(CfnRollback.REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);

        provisioner.provision(resource, props, namedNamespaceContext("existing-ns"));
        String own = resource.getAttributes().get(CfnRollback.REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        assertTrue(skipped.contains("Original123!"));
        assertFalse(own.contains("Original123!"));
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<NamespaceUpdateSnapshot> restored = ArgumentCaptor.forClass(NamespaceUpdateSnapshot.class);
        verify(service).restoreNamespaceUpdate(restored.capture(), eq(REGION));
        assertEquals("Outside123!", restored.getValue().namespace().getAdminUserPassword());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void committedNamespaceUpdateClearsRollbackSnapshot() throws Exception {
        Namespace previous = namespace("existing-ns");
        when(service.getNamespace("existing-ns", REGION)).thenReturn(previous);
        when(service.snapshotNamespaceUpdate("existing-ns", REGION))
                .thenReturn(new NamespaceUpdateSnapshot(previous, null));
        when(service.reconcileNamespace(eq("existing-ns"), any(), any(), any(), any(), anyList(), anyList(),
                eq(false), any(), eq(REGION), isNull())).thenReturn(previous);
        StackResource resource = resource(NAMESPACE_TYPE, "existing-ns");
        provisioner.provision(resource, mapper.readTree("{\"NamespaceName\":\"existing-ns\"}"),
                namedNamespaceContext("existing-ns"));

        assertTrue(provisioner.completeUpdate(resource).complete());
        provisioner.clearUpdate(resource);

        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void createNamespacePassesManagedCredentialPropertiesWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        namespace.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        namespace.setAdminPasswordSecretKmsKeyId(ADMIN_SECRET_KEY);
        when(service.createNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), anyMap(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION), isNull())).thenReturn(namespace);
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "managed-ns");
        props.put("ManageAdminPassword", true);
        props.put("AdminPasswordSecretKmsKeyId", ADMIN_SECRET_KEY);
        StackResource resource = resource(NAMESPACE_TYPE, null);

        provisioner.provision(resource, props, ctx(null));

        verify(service).createNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), anyMap(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION), isNull());
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void updateNamespacePassesManagedCredentialPropertiesWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        namespace.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        namespace.setAdminPasswordSecretKmsKeyId(ADMIN_SECRET_KEY);
        when(service.getNamespace("managed-ns", REGION)).thenReturn(namespace);
        when(service.reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION), isNull())).thenReturn(namespace);
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "managed-ns");
        props.put("ManageAdminPassword", true);
        props.put("AdminPasswordSecretKmsKeyId", ADMIN_SECRET_KEY);
        StackResource resource = resource(NAMESPACE_TYPE, "managed-ns");

        provisioner.provision(resource, props, namedNamespaceContext("managed-ns"));

        verify(service).reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION), isNull());
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void updateNamespaceDisablesManagementWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        when(service.getNamespace("managed-ns", REGION)).thenReturn(namespace);
        when(service.reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION), isNull())).thenReturn(namespace);
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        StackResource resource = resource(NAMESPACE_TYPE, "managed-ns");

        ObjectNode before = mapper.createObjectNode().put("NamespaceName", "managed-ns").put("ManageAdminPassword", true);
        provisioner.provision(resource, mapper.createObjectNode().put("NamespaceName", "managed-ns"),
                ctx("managed-ns", before));

        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void anUnnamedNamespaceGetsALowercaseGeneratedNameThatIsStableAcrossUpdates() {
        when(service.createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                isNull(), isNull(), eq(REGION), isNull()))
                .thenAnswer(inv -> namespace(inv.getArgument(0)));
        StackResource created = resource(NAMESPACE_TYPE, null);

        ObjectNode before = mapper.createObjectNode().put("AdminUsername", "admin");
        provisioner.provision(created, before, ctx(null));

        String generated = created.getPhysicalId();
        assertTrue(generated.startsWith("my-stack-myresource-"), generated);
        assertEquals(generated, generated.toLowerCase());

        when(service.getNamespace(generated, REGION)).thenReturn(namespace(generated));
        when(service.reconcileNamespace(eq(generated), any(), any(), eq("custom-key"), any(), anyList(), anyList(), eq(false),
                isNull(), eq(REGION), isNull()))
                .thenReturn(namespace(generated));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        StackResource updated = resource(NAMESPACE_TYPE, generated);

        ObjectNode updatedProps = before.deepCopy().put("KmsKeyId", "custom-key");
        provisioner.provision(updated, updatedProps, ctx(generated, before));

        assertEquals(generated, updated.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(updated));
        verify(service).reconcileNamespace(eq(generated), any(), any(), eq("custom-key"), any(), anyList(), anyList(), eq(false),
                isNull(), eq(REGION), isNull());

        provisioner.clearUpdate(updated);
        Namespace replacement = namespace("other-ns");
        replacement.setAdminUsername(null);
        when(service.createNamespace(eq("other-ns"), isNull(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                isNull(), isNull(), eq(REGION), isNull())).thenReturn(replacement);
        ObjectNode replacementProps = mapper.createObjectNode().put("NamespaceName", "other-ns");
        assertEquals("admin", updated.getAttributes().get("Namespace.AdminUsername"));

        provisioner.provision(updated, replacementProps, ctx(generated, updatedProps));

        assertEquals("other-ns", updated.getPhysicalId());
        assertFalse(updated.getAttributes().containsKey("Namespace.AdminUsername"), "unset on the replacement namespace");
    }

    @Test
    void updateNamespaceUpdatesInPlaceAndRemovesTagsTheTemplateDropped() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), eq("custom-key"), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(service.storedTags(NAMESPACE_ARN)).thenReturn(Map.of("old", "1", "keep", "2"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("KmsKeyId", "custom-key");
        props.putObject("Tags").put("keep", "2");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        TagFixtures.gave(r, "old");
        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        verify(service, never()).createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(),
                anyMap(), any(), any(), any(), isNull());
        verify(service).untagResource(NAMESPACE_ARN, List.of("old"), REGION);
        verify(service, never()).tagResource(any(), any(), any());
        assertEquals("my-ns", r.getPhysicalId());
    }

    @Test
    void updateNamespaceRejectsADbNameChangeBecauseItIsFixedAtCreation() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("DbName", "analytics");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        ObjectNode before = props.deepCopy().put("DbName", "dev");
        AwsException rejected = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx("my-ns", before)));

        assertEquals("ValidationException", rejected.getErrorCode());
        verify(service, never()).reconcileNamespace(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                isNull());
    }

    @Test
    void updateNamespaceSendsOmittedKmsKeyAndDefaultRoleAsNullSoTheServiceResetsThem() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(), anyList(),
                eq(false), isNull(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("DbName", "dev");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        verify(service).reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION), isNull());
    }

    @Test
    void updateNamespaceDropsTheDefaultRoleAttributeWhenTheTemplateNoLongerDeclaresIt() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(), anyList(),
                eq(false), isNull(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");
        r.getAttributes().put("Namespace.DefaultIamRoleArn", "arn:aws:iam::000000000000:role/old");

        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        assertFalse(r.getAttributes().containsKey("Namespace.DefaultIamRoleArn"));
    }

    @Test
    void createNamespaceStoresTheSnapshotCopyConfigurationAndPutsTheResourcePolicy() throws Exception {
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns",
                 "SnapshotCopyConfigurations":[{"DestinationRegion":"us-west-2","DestinationKmsKeyId":"key-1",
                                                "SnapshotRetentionPeriod":7}],
                 "NamespaceResourcePolicy":{"Version":"2012-10-17","Statement":[]}}
                """);

        provisioner.provision(resource(NAMESPACE_TYPE, null), props, ctx(null));

        verify(snapshotCopies).createSnapshotCopyConfiguration("my-ns", "us-west-2", "key-1", 7, REGION);
        verify(resourcePolicies).put(NAMESPACE_ARN, props.get("NamespaceResourcePolicy").toString());
    }

    @Test
    void createNamespaceWithoutTheOptionalSettingsCallsNeitherService() {
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));

        provisioner.provision(resource(NAMESPACE_TYPE, null), mapper.createObjectNode().put("NamespaceName", "my-ns"),
                ctx(null));

        verify(snapshotCopies, never()).createSnapshotCopyConfiguration(any(), any(), any(), any(), any());
        verify(resourcePolicies, never()).put(any(), any());
    }

    @Test
    void createNamespaceRemovesTheNamespaceWhenItsSnapshotCopyConfigurationIsRefused() throws Exception {
        // Catches: a namespace left behind, with no stack resource to delete it, when a setting applied after it fails.
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(snapshotCopies.createSnapshotCopyConfiguration(any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("ValidationException", "not a known Region", 400));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","SnapshotCopyConfigurations":[{"DestinationRegion":"mars-1"}],
                 "NamespaceResourcePolicy":{"Version":"2012-10-17","Statement":[]}}
                """);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(NAMESPACE_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", refused.getErrorCode());
        verify(service).deleteCreated(any(Namespace.class), eq(REGION), isNull());
        verify(resourcePolicies, never()).put(any(), any());
    }

    @Test
    void createNamespaceRemovesTheNamespaceWhenItsResourcePolicyIsRefused() throws Exception {
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        when(resourcePolicies.put(any(), any()))
                .thenThrow(new AwsException("InvalidPolicyException", "bad policy", 400));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","NamespaceResourcePolicy":{"Version":"2012-10-17"}}
                """);

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource(NAMESPACE_TYPE, null), props, ctx(null)));

        verify(service).deleteCreated(any(Namespace.class), eq(REGION), isNull());
    }

    @Test
    void aTemplateWithTwoSnapshotCopyConfigurationsIsAValidationError() throws Exception {
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","SnapshotCopyConfigurations":[{"DestinationRegion":"us-west-2"},
                                                                       {"DestinationRegion":"eu-west-1"}]}
                """);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(NAMESPACE_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", refused.getErrorCode());
        verify(service, never()).createNamespace(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    @Test
    void aSnapshotCopyConfigurationNeedsADestinationRegion() throws Exception {
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","SnapshotCopyConfigurations":[{"SnapshotRetentionPeriod":3}]}
                """);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(NAMESPACE_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void updateNamespaceChangesOnlyTheRetentionOfAnUnchangedDestinationInPlace() throws Exception {
        anExistingNamespace();
        copiesOfTheNamespace(copy("copy-1", "us-west-2", "key-1", 3));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns",
                 "SnapshotCopyConfigurations":[{"DestinationRegion":"us-west-2","DestinationKmsKeyId":"key-1",
                                                "SnapshotRetentionPeriod":9}]}
                """);

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"), props, namedNamespaceContext("my-ns"));

        verify(snapshotCopies).updateSnapshotCopyConfiguration("copy-1", 9, REGION);
        verify(snapshotCopies, never()).deleteSnapshotCopyConfiguration(any(), any());
        verify(snapshotCopies, never()).createSnapshotCopyConfiguration(any(), any(), any(), any(), any());
    }

    @Test
    void updateNamespaceLeavesAMatchingSnapshotCopyConfigurationAlone() throws Exception {
        anExistingNamespace();
        copiesOfTheNamespace(copy("copy-1", "us-west-2", null, 3));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns",
                 "SnapshotCopyConfigurations":[{"DestinationRegion":"us-west-2","SnapshotRetentionPeriod":3}]}
                """);

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"), props, namedNamespaceContext("my-ns"));

        verify(snapshotCopies, never()).updateSnapshotCopyConfiguration(any(), any(), any());
        verify(snapshotCopies, never()).deleteSnapshotCopyConfiguration(any(), any());
        verify(snapshotCopies, never()).createSnapshotCopyConfiguration(any(), any(), any(), any(), any());
    }

    @Test
    void updateNamespaceMovesTheSnapshotCopyConfigurationToANewDestinationByDeleteAndCreate() throws Exception {
        // Catches: an update that keeps copying to the old Region because AWS lets only the retention change in place.
        anExistingNamespace();
        copiesOfTheNamespace(copy("copy-1", "us-west-2", "key-1", 3));
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","SnapshotCopyConfigurations":[{"DestinationRegion":"eu-west-1"}]}
                """);

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"), props, namedNamespaceContext("my-ns"));

        verify(snapshotCopies).deleteSnapshotCopyConfiguration("copy-1", REGION);
        verify(snapshotCopies).createSnapshotCopyConfiguration("my-ns", "eu-west-1", null, null, REGION);
    }

    @Test
    void anEmptySnapshotCopyListRemovesTheConfigurationAndAnAbsentOneLeavesIt() throws Exception {
        anExistingNamespace();
        copiesOfTheNamespace(copy("copy-1", "us-west-2", null, 3));

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"),
                mapper.createObjectNode().put("NamespaceName", "my-ns"), namedNamespaceContext("my-ns"));
        verify(snapshotCopies, never()).deleteSnapshotCopyConfiguration(any(), any());

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"),
                mapper.readTree("{\"NamespaceName\":\"my-ns\",\"SnapshotCopyConfigurations\":[]}"),
                namedNamespaceContext("my-ns"));
        verify(snapshotCopies).deleteSnapshotCopyConfiguration("copy-1", REGION);
    }

    @Test
    void aFailedNamespaceUpdateRestoresTheSnapshotCopyConfigurationItReplaced() throws Exception {
        // Catches: a rollback that restores the namespace but leaves the new destination copying.
        anExistingNamespace();
        Namespace previous = namespace("my-ns");
        when(service.snapshotNamespaceUpdate("my-ns", REGION)).thenReturn(new NamespaceUpdateSnapshot(previous, null));
        copiesOfTheNamespace(copy("copy-1", "us-west-2", "key-1", 3));
        StackResource resource = resource(NAMESPACE_TYPE, "my-ns");
        JsonNode props = mapper.readTree("""
                {"NamespaceName":"my-ns","SnapshotCopyConfigurations":[{"DestinationRegion":"eu-west-1"}]}
                """);
        provisioner.provision(resource, props, namedNamespaceContext("my-ns"));
        copiesOfTheNamespace(copy("copy-2", "eu-west-1", null, null));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(snapshotCopies).deleteSnapshotCopyConfiguration("copy-2", REGION);
        verify(snapshotCopies).createSnapshotCopyConfiguration("my-ns", "us-west-2", "key-1", 3, REGION);
    }

    @Test
    void updateNamespacePutsTheResourcePolicyAndLeavesItWhenTheTemplateOmitsIt() throws Exception {
        anExistingNamespace();
        JsonNode withPolicy = mapper.readTree("""
                {"NamespaceName":"my-ns","NamespaceResourcePolicy":{"Version":"2012-10-17","Statement":[]}}
                """);

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"), withPolicy, namedNamespaceContext("my-ns"));
        verify(resourcePolicies).put(NAMESPACE_ARN, withPolicy.get("NamespaceResourcePolicy").toString());

        provisioner.provision(resource(NAMESPACE_TYPE, "my-ns"),
                mapper.createObjectNode().put("NamespaceName", "my-ns"), namedNamespaceContext("my-ns"));
        verify(resourcePolicies, times(1)).put(any(), any());
    }

    @Test
    void deletingANamespaceTakesTheFinalSnapshotTheTemplateNamed() throws Exception {
        // Catches: FinalSnapshotName accepted at create and then never used when the stack deletes the namespace.
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        StackResource resource = resource(NAMESPACE_TYPE, null);
        provisioner.provision(resource, mapper.readTree("""
                {"NamespaceName":"my-ns","FinalSnapshotName":"last-one","FinalSnapshotRetentionPeriod":14}
                """), ctx(null));

        provisioner.delete(resource, REGION);

        verify(service).deleteNamespace("my-ns", REGION, null, "last-one", 14);
        assertTrue(resource.getAttributes().keySet().stream()
                        .anyMatch(key -> key.startsWith("__Floci") && key.contains("FinalSnapshot")),
                "the final snapshot is kept as a hidden attribute, which Fn::GetAtt does not serve");
    }

    @Test
    void deletingANamespaceWithoutAFinalSnapshotTakesNone() {
        when(service.createNamespace(eq("my-ns"), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                any(), any(), eq(REGION), isNull())).thenReturn(namespace("my-ns"));
        StackResource resource = resource(NAMESPACE_TYPE, null);
        provisioner.provision(resource, mapper.createObjectNode().put("NamespaceName", "my-ns"), ctx(null));

        provisioner.delete(resource, REGION);

        verify(service).deleteNamespace("my-ns", REGION, null, null, null);
    }

    @Test
    void anUpdateThatDropsTheFinalSnapshotNameStopsTakingOne() throws Exception {
        anExistingNamespace();
        StackResource resource = resource(NAMESPACE_TYPE, "my-ns");
        provisioner.provision(resource, mapper.readTree("""
                {"NamespaceName":"my-ns","FinalSnapshotName":"last-one"}
                """), namedNamespaceContext("my-ns"));
        provisioner.clearUpdate(resource);

        provisioner.provision(resource, mapper.createObjectNode().put("NamespaceName", "my-ns"),
                namedNamespaceContext("my-ns"));
        provisioner.delete(resource, REGION);

        verify(service).deleteNamespace("my-ns", REGION, null, null, null);
    }

    @Test
    void createWorkgroupParsesConfigParametersResolvedFromAnotherWorkgroupAttribute() {
        when(service.createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("ConfigParameters", "[{\"ParameterKey\":\"datestyle\",\"ParameterValue\":\"ISO, MDY\"}]");

        provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).createWorkgroup(eq("my-wg"), eq("my-ns"), settings.capture(), anyMap(), eq(REGION));
        assertEquals(1, settings.getValue().configParameters().size());
        assertEquals("datestyle", settings.getValue().configParameters().get(0).getParameterKey());
        assertEquals("ISO, MDY", settings.getValue().configParameters().get(0).getParameterValue());
    }

    @Test
    void createWorkgroupRejectsConfigParametersThatAreNotAList() {
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("ConfigParameters", "not-json");

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", rejected.getErrorCode());
    }

    @Test
    void createWorkgroupMapsEveryPropertyAndRecordsTheEndpointAttributes() {
        when(service.createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", 32);
        props.put("MaxCapacity", 64);
        props.put("EnhancedVpcRouting", false);
        props.put("PubliclyAccessible", true);
        props.put("Port", 5440);
        props.put("TrackName", "trailing");
        props.putArray("SecurityGroupIds").add("sg-1");
        props.putArray("SubnetIds").add("subnet-1");
        props.putArray("ConfigParameters").addObject()
                .put("ParameterKey", "datestyle").put("ParameterValue", "ISO, MDY");
        props.putObject("PricePerformanceTarget").put("Status", "ENABLED").put("Level", 50);
        StackResource r = resource(WORKGROUP_TYPE, null);

        provisioner.provision(r, props, ctx(null));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).createWorkgroup(eq("my-wg"), eq("my-ns"), settings.capture(), anyMap(), eq(REGION));
        WorkgroupSettings sent = settings.getValue();
        assertEquals(32, sent.baseCapacity());
        assertEquals(64, sent.maxCapacity());
        assertEquals(Boolean.FALSE, sent.enhancedVpcRouting());
        assertEquals(Boolean.TRUE, sent.publiclyAccessible());
        assertEquals(5440, sent.port());
        assertEquals("trailing", sent.trackName());
        assertEquals("datestyle", sent.configParameters().get(0).getParameterKey());
        PricePerformanceTarget target = sent.pricePerformanceTarget();
        assertEquals("ENABLED", target.getStatus());
        assertEquals(50, target.getLevel());

        assertEquals("my-wg", r.getPhysicalId());
        Map<String, String> attributes = r.getAttributes();
        assertEquals("wg-id", attributes.get("Workgroup.WorkgroupId"));
        assertEquals(WORKGROUP_ARN, attributes.get("Workgroup.WorkgroupArn"));
        assertEquals("my-ns", attributes.get("Workgroup.NamespaceName"));
        assertEquals("localhost", attributes.get("Workgroup.Endpoint.Address"));
        assertEquals("7100", attributes.get("Workgroup.Endpoint.Port"));
        assertEquals("32", attributes.get("Workgroup.BaseCapacity"));
        assertEquals(mapper.valueToTree(List.of("sg-1", "sg-2")), resolved(r, "Workgroup.SecurityGroupIds"));
        assertEquals(mapper.createArrayNode(), resolved(r, "Workgroup.SubnetIds"));
        assertEquals("[{\"ParameterKey\":\"datestyle\",\"ParameterValue\":\"ISO, MDY\"}]",
                attributes.get("Workgroup.ConfigParameters"));
        assertEquals("AVAILABLE", attributes.get("Workgroup.Status"));
        assertFalse(attributes.containsKey("Workgroup.MaxCapacity"), "unset on the stored workgroup");
    }

    @Test
    void updateWorkgroupUpdatesInPlaceAndRejectsANamespaceChange() {
        when(service.getWorkgroup("my-wg", REGION)).thenReturn(workgroup("my-wg", "my-ns"));
        when(service.updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        when(service.listTagsForResource(WORKGROUP_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", 64);

        ObjectNode before = props.deepCopy().put("BaseCapacity", 32);
        provisioner.provision(resource(WORKGROUP_TYPE, "my-wg"), props, ctx("my-wg", before));

        verify(service).updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION));
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());

        ObjectNode moved = mapper.createObjectNode();
        moved.put("WorkgroupName", "my-wg");
        moved.put("NamespaceName", "other-ns");
        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, "my-wg"), moved, ctx("my-wg", props)));
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename my-wg and update the stack again.", rejected.getMessage());
        assertEquals("ValidationError", rejected.getErrorCode());
    }

    @Test
    void anUpdateThatOmitsAPropertyResetsItToTheDefaultInsteadOfKeepingTheStoredValue() {
        when(service.getWorkgroup(GENERATED_NAME, REGION)).thenReturn(workgroup(GENERATED_NAME, "my-ns"));
        when(service.updateWorkgroup(eq(GENERATED_NAME), any(WorkgroupSettings.class), eq(REGION)))
                .thenReturn(workgroup(GENERATED_NAME, "my-ns"));
        when(service.listTagsForResource(WORKGROUP_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode().put("NamespaceName", "my-ns");
        ObjectNode before = props.deepCopy().put("BaseCapacity", 64);
        StackResource r = resource(WORKGROUP_TYPE, GENERATED_NAME);

        provisioner.provision(r, props, ctx(GENERATED_NAME, before));

        assertEquals(GENERATED_NAME, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).updateWorkgroup(eq(GENERATED_NAME), settings.capture(), eq(REGION));
        WorkgroupSettings sent = settings.getValue();
        assertEquals(RedshiftServerlessService.DEFAULT_BASE_CAPACITY, sent.baseCapacity());
        assertEquals(Boolean.FALSE, sent.enhancedVpcRouting());
        assertEquals(Boolean.FALSE, sent.publiclyAccessible());
        assertEquals(RedshiftServerlessService.DEFAULT_PORT, sent.port());
        assertEquals(RedshiftServerlessService.DEFAULT_TRACK_NAME, sent.trackName());
        assertEquals("DISABLED", sent.pricePerformanceTarget().getStatus());
        assertTrue(sent.configParameters().isEmpty());
        assertTrue(sent.subnetIds().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"my-wg, other-ns,", ", other-ns,", ", other-ns, 64"})
    void workgroupReplacesWhenItsNameIsDroppedOrAnUnnamedWorkgroupMoves(
            String explicitName, String targetNamespace, Integer priorMaxCapacity) {
        String prior = explicitName == null ? GENERATED_NAME : explicitName;
        ObjectNode before = mapper.createObjectNode().put("NamespaceName", "my-ns");
        if (explicitName != null) {
            before.put("WorkgroupName", explicitName);
        }
        when(service.getWorkgroup(prior, REGION)).thenReturn(workgroup(prior, "my-ns"));
        when(service.updateWorkgroup(eq(prior), any(), eq(REGION))).thenReturn(workgroup(prior, "my-ns"));
        when(service.createWorkgroup(any(), eq(targetNamespace), any(), anyMap(), eq(REGION)))
                .thenAnswer(inv -> workgroup(inv.getArgument(0), targetNamespace));
        StackResource r = resource(WORKGROUP_TYPE, prior);
        if (priorMaxCapacity != null) {
            before.put("MaxCapacity", priorMaxCapacity);
            r.getAttributes().put("Workgroup.MaxCapacity", priorMaxCapacity.toString());
        }
        provisioner.provision(r, mapper.createObjectNode().put("NamespaceName", targetNamespace), ctx(prior, before));
        assertNotEquals(prior, r.getPhysicalId());
        assertTrue(r.getPhysicalId().startsWith("my-stack-myresource-"));
        verify(service).createWorkgroup(eq(r.getPhysicalId()), eq(targetNamespace), any(), anyMap(), eq(REGION));
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        assertFalse(r.getAttributes().containsKey("Workgroup.MaxCapacity"), "unset on the replacement workgroup");
    }

    private static final String RESTORED_FROM = "__FlociRedshiftServerlessRestoredFrom";
    private static final String OTHER_ACCOUNT = "111122223333";

    private ObjectNode workgroupProps() {
        return mapper.createObjectNode().put("WorkgroupName", "my-wg").put("NamespaceName", "my-ns");
    }

    private void aWorkgroupThatCanBeCreated() {
        when(service.createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        doAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            return null;
        }).when(service).restoreCreated(any(), eq(REGION), any());
    }

    private void aWorkgroupThatCanBeUpdated() {
        when(service.getWorkgroup("my-wg", REGION)).thenReturn(workgroup("my-wg", "my-ns"));
        when(service.updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        when(service.listTagsForResource(WORKGROUP_ARN, REGION)).thenReturn(Map.of());
    }

    private void noRestoreWasRequested() {
        verify(service, never()).restoreFromSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
        verify(service, never()).restoreFromSharedSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createWorkgroupRestoresTheNamespaceFromTheSnapshotItNamesAfterTheWorkgroupExists() {
        // Catches: SnapshotName accepted by the stack and the namespace never restored from it.
        aWorkgroupThatCanBeCreated();
        StackResource r = resource(WORKGROUP_TYPE, null);

        provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1"), ctx(null));

        InOrder order = inOrder(service);
        order.verify(service).createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(),
                eq(REGION));
        order.verify(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", null, null, null, REGION, null);
        assertEquals("/snap-1", r.getAttributes().get(RESTORED_FROM));
    }

    @Test
    void createWorkgroupRestoresFromTheNameInASnapshotArn() {
        // Catches: SnapshotArn accepted and ignored, or its name never recovered from the ARN.
        aWorkgroupThatCanBeCreated();
        String arn = "arn:aws:redshift-serverless:us-east-1:000000000000:snapshot/snap-2";
        when(service.snapshotNameFromArn(arn, REGION, "SnapshotArn")).thenReturn("snap-2");

        provisioner.provision(resource(WORKGROUP_TYPE, null), workgroupProps().put("SnapshotArn", arn), ctx(null));

        verify(service).restoreFromSnapshot("my-ns", "my-wg", "snap-2", null, null, null, REGION, null);
    }

    @Test
    void aWorkgroupWithoutASnapshotRestoresNothing() {
        // Catches: a restore run for a workgroup the template gave no snapshot.
        aWorkgroupThatCanBeCreated();
        StackResource r = resource(WORKGROUP_TYPE, null);

        provisioner.provision(r, workgroupProps(), ctx(null));

        noRestoreWasRequested();
        assertFalse(r.getAttributes().containsKey(RESTORED_FROM));
    }

    @Test
    void aSnapshotNameAndAnArnTogetherAreAValidationErrorBeforeAnythingIsCreated() {
        // Catches: both snapshot properties accepted, the workgroup made and one of them silently chosen.
        ObjectNode props = workgroupProps().put("SnapshotName", "snap-1")
                .put("SnapshotArn", "arn:aws:redshift-serverless:us-east-1:000000000000:snapshot/snap-1");

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", rejected.getErrorCode());
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());
    }

    @Test
    void createWorkgroupRestoresASnapshotAnotherAccountSharedWithTheCaller() {
        // Catches: SnapshotOwnerAccount ignored, so the snapshot is looked up in the caller's own account.
        aWorkgroupThatCanBeCreated();
        RedshiftServerlessSnapshot snapshot = new RedshiftServerlessSnapshot();
        when(service.isOtherAccount(OTHER_ACCOUNT)).thenReturn(true);
        when(service.findSnapshotOfAccount(OTHER_ACCOUNT, "snap-1", REGION)).thenReturn(Optional.of(snapshot));
        when(sharedSnapshots.readable(OTHER_ACCOUNT, List.of(snapshot), REGION)).thenReturn(List.of(snapshot));

        provisioner.provision(resource(WORKGROUP_TYPE, null),
                workgroupProps().put("SnapshotName", "snap-1").put("SnapshotOwnerAccount", OTHER_ACCOUNT), ctx(null));

        verify(service).restoreFromSharedSnapshot("my-ns", "my-wg", "snap-1", OTHER_ACCOUNT, null, null, REGION, null);
        verify(service, never()).restoreFromSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aSnapshotAnotherAccountDidNotShareIsNotFoundAndNothingIsCreated() {
        // Catches: a snapshot of another account restored by a stack although its policy shares it with nobody.
        RedshiftServerlessSnapshot snapshot = new RedshiftServerlessSnapshot();
        when(service.isOtherAccount(OTHER_ACCOUNT)).thenReturn(true);
        when(service.findSnapshotOfAccount(OTHER_ACCOUNT, "snap-1", REGION)).thenReturn(Optional.of(snapshot));
        when(sharedSnapshots.readable(OTHER_ACCOUNT, List.of(snapshot), REGION)).thenReturn(List.of());
        ObjectNode props = workgroupProps().put("SnapshotName", "snap-1").put("SnapshotOwnerAccount", OTHER_ACCOUNT);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ResourceNotFoundException", refused.getErrorCode());
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());
        verify(service, never()).restoreFromSharedSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createWorkgroupRemovesTheWorkgroupItMadeWhenTheRestoreIsRefused() {
        // Catches: a workgroup left behind, unreferenced by the stack, after its snapshot could not be restored.
        aWorkgroupThatCanBeCreated();
        doThrow(new AwsException("ResourceNotFoundException", "The snapshot snap-1 was not found.", 400))
                .when(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", null, null, null, REGION, null);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(WORKGROUP_TYPE, null), workgroupProps().put("SnapshotName", "snap-1"), ctx(null)));

        assertEquals("ResourceNotFoundException", refused.getErrorCode());
        verify(service).deleteCreated(any(Workgroup.class), eq(REGION));
    }

    @Test
    void anUpdateThatChangesTheSnapshotRestoresAgainOnTheSameWorkgroup() {
        // Catches: a changed SnapshotName updating the workgroup only, leaving the namespace as it was.
        aWorkgroupThatCanBeUpdated();
        StackResource r = resource(WORKGROUP_TYPE, "my-wg");
        r.getAttributes().put(RESTORED_FROM, "/snap-0");
        ObjectNode before = workgroupProps().put("SnapshotName", "snap-0");

        provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1"), ctx("my-wg", before));

        verify(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", null, null, null, REGION, null);
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());
        assertEquals("/snap-1", r.getAttributes().get(RESTORED_FROM));
    }

    @Test
    void anUpdateThatLeavesTheSnapshotUnchangedDoesNotRestoreAgain() {
        // Catches: every update of a workgroup replacing the data written since the first restore.
        aWorkgroupThatCanBeUpdated();
        StackResource r = resource(WORKGROUP_TYPE, "my-wg");
        r.getAttributes().put(RESTORED_FROM, "/snap-1");
        ObjectNode before = workgroupProps().put("SnapshotName", "snap-1");

        provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1").put("BaseCapacity", 64),
                ctx("my-wg", before));

        verify(service).updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION));
        noRestoreWasRequested();
    }

    @Test
    void anUpdateThatDropsTheSnapshotDoesNotRestoreAndAddingItBackRestoresAgain() {
        // Catches: a removed SnapshotName restoring, or a re-added one counted as unchanged.
        aWorkgroupThatCanBeUpdated();
        StackResource r = resource(WORKGROUP_TYPE, "my-wg");
        r.getAttributes().put(RESTORED_FROM, "/snap-1");

        provisioner.provision(r, workgroupProps(), ctx("my-wg", workgroupProps().put("SnapshotName", "snap-1")));

        noRestoreWasRequested();
        assertFalse(r.getAttributes().containsKey(RESTORED_FROM));

        provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1"), ctx("my-wg", workgroupProps()));

        verify(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", null, null, null, REGION, null);
    }

    @Test
    void anUpdateThatChangesTheSnapshotOwnerRestoresAgain() {
        // Catches: SnapshotOwnerAccount left out of what an update compares, though the property description says
        // that changing it with SnapshotName set restores.
        aWorkgroupThatCanBeUpdated();
        StackResource r = resource(WORKGROUP_TYPE, "my-wg");
        r.getAttributes().put(RESTORED_FROM, "/snap-1");

        provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1").put("SnapshotOwnerAccount", "000000000000"),
                ctx("my-wg", workgroupProps().put("SnapshotName", "snap-1")));

        verify(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", "000000000000", null, null, REGION, null);
    }

    @Test
    void aRestoreRefusedOnUpdateKeepsTheWorkgroupAndWhatItWasLastRestoredFrom() {
        // Catches: a failed update deleting the workgroup, or recording a snapshot that was never restored.
        aWorkgroupThatCanBeUpdated();
        doThrow(new AwsException("ResourceNotFoundException", "The snapshot snap-1 was not found.", 400))
                .when(service).restoreFromSnapshot("my-ns", "my-wg", "snap-1", null, null, null, REGION, null);
        StackResource r = resource(WORKGROUP_TYPE, "my-wg");
        r.getAttributes().put(RESTORED_FROM, "/snap-0");

        assertThrows(AwsException.class, () -> provisioner.provision(r, workgroupProps().put("SnapshotName", "snap-1"),
                ctx("my-wg", workgroupProps().put("SnapshotName", "snap-0"))));

        verify(service, never()).deleteWorkgroup(any(), any());
        assertEquals("/snap-0", r.getAttributes().get(RESTORED_FROM));
    }

    @ParameterizedTest
    @ValueSource(strings = {NAMESPACE_TYPE, WORKGROUP_TYPE})
    void anUnnamedDispatcherStubIsProvisionedAsANewResource(String type) {
        String stubId = "MyResource-12345678";
        StackResource r = resource(type, stubId);
        r.getAttributes().put("Arn", CfnResourceDispatcher.stubArn("us-east-1", r.getLogicalId()));
        ObjectNode props = mapper.createObjectNode();
        if (NAMESPACE_TYPE.equals(type)) {
            when(service.getNamespace(stubId, REGION)).thenThrow(new AwsException("ResourceNotFoundException", stubId, 404));
            when(service.createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(),
                    anyMap(), any(), any(), eq(REGION), isNull())).thenAnswer(inv -> namespace(inv.getArgument(0)));
        } else {
            props.put("NamespaceName", "my-ns");
            when(service.getWorkgroup(stubId, REGION)).thenThrow(new AwsException("ResourceNotFoundException", stubId, 404));
            when(service.createWorkgroup(any(), eq("my-ns"), any(), anyMap(), eq(REGION)))
                    .thenAnswer(inv -> workgroup(inv.getArgument(0), "my-ns"));
        }
        provisioner.provision(r, props, ctx(stubId, props));
        assertTrue(r.getPhysicalId().startsWith("my-stack-myresource-"));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aNonNumericCapacityIsAValidationError() {
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", "many");

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", rejected.getErrorCode());
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());
    }

    @Test
    void deleteToleratesOnlyNotFoundAndLetsOtherFailuresReachTheStack() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteWorkgroup("gone-wg", REGION);
        provisioner.delete(WORKGROUP_TYPE, "gone-wg", REGION);

        doThrow(new AwsException("ConflictException", "still has a workgroup", 409))
                .when(service).deleteNamespace("busy-ns", REGION, null);
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(NAMESPACE_TYPE, "busy-ns", REGION));
        assertEquals("ConflictException", failure.getErrorCode());

        provisioner.delete(NAMESPACE_TYPE, "ok-ns", REGION);
        verify(service).deleteNamespace("ok-ns", REGION, null);
    }

    @Test
    void theProvisionerServesBothTypes() {
        assertEquals(Set.of(NAMESPACE_TYPE, WORKGROUP_TYPE), provisioner.resourceTypes());
    }
}
