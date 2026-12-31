package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.redshift.RedshiftClusterSettings;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourcePolicies;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.model.Parameter;
import io.floci.aws.services.redshift.model.Snapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedshiftClusterCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ARN_PREFIX = "arn:aws:redshift:us-east-1:000000000000:";

    /** A mocked service that mints the ARNs the tag calls take, as the real one does. */
    private static RedshiftService service() {
        RedshiftService service = mock(RedshiftService.class);
        when(service.clusterArn(anyString())).thenAnswer(i -> ARN_PREFIX + "cluster:" + i.getArgument(0));
        when(service.parameterGroupArn(anyString())).thenAnswer(i -> ARN_PREFIX + "parametergroup:" + i.getArgument(0));
        when(service.subnetGroupArn(anyString())).thenAnswer(i -> ARN_PREFIX + "subnetgroup:" + i.getArgument(0));
        return service;
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return new ProvisionContext(engine(), "us-east-1", "000000000000", "test-stack", priorPhysicalId);
    }

    private static CloudFormationTemplateEngine engine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode n = inv.getArgument(0);
            return n == null || n.isNull() ? null : n.asString();
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> inv.getArgument(0).toString());
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode n = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            if (n != null && n.isArray()) {
                n.forEach(e -> out.add(e.asString()));
            }
            return out;
        });
        return engine;
    }

    private static final Caller CALLER = Caller.role("arn:aws:iam::000000000000:role/stack");

    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final RedshiftResourcePolicies resourcePolicies = mock(RedshiftResourcePolicies.class);
    private final RedshiftKeyAccess keyAccess = mock(RedshiftKeyAccess.class);

    private RedshiftClusterCfnProvisioner provisioner(RedshiftService service) {
        return new RedshiftClusterCfnProvisioner(service, operationCaller, resourcePolicies, keyAccess);
    }

    private Cluster availableCluster(String id) {
        Cluster c = new Cluster();
        c.setClusterIdentifier(id);
        c.setEndpoint(new Endpoint("host-" + id, 5439));
        return c;
    }

    private JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void resourceTypesCoversAllFour() {
        RedshiftClusterCfnProvisioner p = provisioner(service());
        assertEquals(Set.of("AWS::Redshift::Cluster", "AWS::Redshift::ClusterParameterGroup",
                "AWS::Redshift::ClusterSubnetGroup", "AWS::Redshift::ClusterSecurityGroup"),
                p.resourceTypes());
    }

    @Test
    void provisionThrowsOnUnknownResourceType() {
        RedshiftClusterCfnProvisioner p = provisioner(service());
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::UnknownType");
        r.setLogicalId("Unknown");
        assertThrows(IllegalStateException.class, () -> p.provision(r, json("{}"), ctx(null)));
    }

    @Test
    void provisionParameterGroupMapsToService() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"d"}"""), ctx(null));

        verify(service).createClusterParameterGroup("pg1", "redshift-1.0", "d");
        assertEquals("pg1", r.getPhysicalId());
    }

    @Test
    void provisionParameterGroupWithGeneratedNameAndTags() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        p.provision(r, json("""
            {"ParameterGroupFamily":"redshift-1.0","Description":"d",
             "Tags":[{"Key":"env","Value":"test"}]}"""), ctx(null));

        assertNotNull(r.getPhysicalId());
        verify(service).createClusterParameterGroup(eq(r.getPhysicalId()), eq("redshift-1.0"), eq("d"));
        verify(service).createTags(ARN_PREFIX + "parametergroup:" + r.getPhysicalId(), Map.of("env", "test"));
    }

    @Test
    void provisionParameterGroupReusesPriorEntityWithoutCallingCreate() {
        RedshiftService service = service();
        ClusterParameterGroup existing = new ClusterParameterGroup("pg1", "redshift-1.0", "d");
        when(service.getClusterParameterGroup("pg1")).thenReturn(Optional.of(existing));
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"d",
             "Parameters":[{"ParameterName":"wlm_json_configuration","ParameterValue":"[]"}]}"""), ctx("pg1"));

        verify(service, never()).createClusterParameterGroup(anyString(), anyString(), anyString());
        assertEquals("pg1", r.getPhysicalId());
        ArgumentCaptor<List<Parameter>> captor = ArgumentCaptor.forClass(List.class);
        verify(service).modifyClusterParameterGroup(eq("pg1"), captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("wlm_json_configuration", captor.getValue().get(0).getParameterName());
        assertEquals("[]", captor.getValue().get(0).getParameterValue());
    }

    @Test
    void anUpdateResetsTheParametersThatTheTemplateDoesNotDeclare() {
        RedshiftService service = service();
        when(service.getClusterParameterGroup("pg1"))
                .thenReturn(Optional.of(new ClusterParameterGroup("pg1", "redshift-1.0", "d")));
        when(service.describeClusterParameters("pg1")).thenReturn(List.of(parameter("require_ssl", "user"),
                parameter("wlm_json_configuration", "user"), parameter("search_path", "engine-default")));
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        provisioner(service).provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"d",
             "Parameters":[{"ParameterName":"WLM_json_configuration","ParameterValue":"[]"}]}"""), ctx("pg1"));

        InOrder calls = inOrder(service);
        calls.verify(service).resetClusterParameterGroup("pg1", false, List.of("require_ssl"));
        calls.verify(service).modifyClusterParameterGroup(eq("pg1"), any());
    }

    private static Parameter parameter(String name, String source) {
        Parameter parameter = new Parameter(name, "value");
        parameter.setSource(source);
        return parameter;
    }

    @Test
    void provisionParameterGroupAppliesParametersOnCreate() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"d",
             "Parameters":[{"ParameterName":"enable_user_activity_logging","ParameterValue":"true"}]}"""), ctx(null));

        verify(service).createClusterParameterGroup("pg1", "redshift-1.0", "d");
        ArgumentCaptor<List<Parameter>> captor = ArgumentCaptor.forClass(List.class);
        verify(service).modifyClusterParameterGroup(eq("pg1"), captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("enable_user_activity_logging", captor.getValue().get(0).getParameterName());
        assertEquals("true", captor.getValue().get(0).getParameterValue());
    }

    @Test
    void changingParameterGroupDescriptionTriggersReplacement() {
        RedshiftService service = service();
        ClusterParameterGroup existing = new ClusterParameterGroup("pg1", "redshift-1.0", "old description");
        when(service.getClusterParameterGroup("pg1")).thenReturn(Optional.of(existing));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");
        r.setPhysicalId("pg1");

        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"new description"}"""),
                ctx("pg1"));

        assertNotEquals("pg1", r.getPhysicalId());
        assertEquals("pg1", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));
        verify(service).createClusterParameterGroup(eq(r.getPhysicalId()), eq("redshift-1.0"), eq("new description"));
    }

    @Test
    void changingParameterGroupFamilyTriggersReplacement() {
        RedshiftService service = service();
        ClusterParameterGroup existing = new ClusterParameterGroup("pg1", "redshift-1.0", "d");
        when(service.getClusterParameterGroup("pg1")).thenReturn(Optional.of(existing));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");
        r.setPhysicalId("pg1");

        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-2.0","Description":"d"}"""), ctx("pg1"));

        assertNotEquals("pg1", r.getPhysicalId());
        assertEquals("pg1", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));
    }

    @Test
    void deleteParameterGroupToleratesNotFound() {
        RedshiftService service = service();
        doThrow(new AwsException("ClusterParameterGroupNotFound", "gone", 404))
                .when(service).deleteClusterParameterGroup("pg1");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertDoesNotThrow(() -> p.delete("AWS::Redshift::ClusterParameterGroup", "pg1", "us-east-1"));
    }

    @Test
    void deleteParameterGroupAndSubnetGroupTolerateFaultSuffix() {
        RedshiftService service = service();
        doThrow(new AwsException("ClusterParameterGroupNotFoundFault", "gone", 404))
                .when(service).deleteClusterParameterGroup("pg1");
        doThrow(new AwsException("ClusterSubnetGroupNotFoundFault", "gone", 404))
                .when(service).deleteClusterSubnetGroup("sg1");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertDoesNotThrow(() -> p.delete("AWS::Redshift::ClusterParameterGroup", "pg1", "us-east-1"));
        assertDoesNotThrow(() -> p.delete("AWS::Redshift::ClusterSubnetGroup", "sg1", "us-east-1"));
    }

    @Test
    void deleteParameterGroupPropagatesUnexpectedError() {
        RedshiftService service = service();
        doThrow(new AwsException("InternalFailure", "boom", 500))
                .when(service).deleteClusterParameterGroup("pg1");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertThrows(AwsException.class,
                () -> p.delete("AWS::Redshift::ClusterParameterGroup", "pg1", "us-east-1"));
    }

    @Test
    void provisionSubnetGroupMapsToServiceAndReconcilesOnUpdate() {
        RedshiftService service = service();
        when(service.modifyClusterSubnetGroup("sg1", "d2", List.of("subnet-a")))
                .thenReturn(new ClusterSubnetGroup("sg1", "d2", "vpc-1", List.of("subnet-a")));
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterSubnetGroup");
        r.setLogicalId("Subnets");

        p.provision(r, json("""
            {"ClusterSubnetGroupName":"sg1","Description":"d","SubnetIds":["subnet-a","subnet-b"]}"""), ctx(null));
        verify(service).createClusterSubnetGroup("sg1", "d", null, List.of("subnet-a", "subnet-b"), Map.of());
        assertEquals("sg1", r.getPhysicalId());
        assertEquals("sg1", r.getAttributes().get("ClusterSubnetGroupName"));

        p.provision(r, json("""
            {"ClusterSubnetGroupName":"sg1","Description":"d2","SubnetIds":["subnet-a"]}"""), ctx("sg1"));
        verify(service).modifyClusterSubnetGroup("sg1", "d2", List.of("subnet-a"));
        assertEquals("sg1", r.getPhysicalId());
    }

    /** A subnet group's Tags are created with it, and an update tags it by its ARN, as the other Redshift resources. */
    @Test
    void provisionSubnetGroupAppliesItsTags() {
        RedshiftService service = service();
        ClusterSubnetGroup stored = new ClusterSubnetGroup("sg1", "d", "vpc-1", List.of("subnet-a"));
        stored.setTags(new LinkedHashMap<>(Map.of("env", "dev", "team", "data")));
        when(service.modifyClusterSubnetGroup("sg1", "d", List.of("subnet-a"))).thenReturn(stored);
        when(service.storedTags(ARN_PREFIX + "subnetgroup:sg1")).thenReturn(stored.getTags());
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterSubnetGroup");
        r.setLogicalId("Subnets");

        p.provision(r, json("""
            {"ClusterSubnetGroupName":"sg1","Description":"d","SubnetIds":["subnet-a"],
             "Tags":[{"Key":"env","Value":"dev"}]}"""), ctx(null));
        verify(service).createClusterSubnetGroup("sg1", "d", null, List.of("subnet-a"), Map.of("env", "dev"));

        TagFixtures.gave(r, "team");
        p.provision(r, json("""
            {"ClusterSubnetGroupName":"sg1","Description":"d","SubnetIds":["subnet-a"],
             "Tags":[{"Key":"env","Value":"prod"}]}"""), ctx("sg1"));
        verify(service).deleteTags(ARN_PREFIX + "subnetgroup:sg1", List.of("team"));
        verify(service).createTags(ARN_PREFIX + "subnetgroup:sg1", Map.of("env", "prod"));
    }

    @Test
    void anUpdateWithoutTagsUntagsTheParameterGroup() {
        RedshiftService service = service();
        ClusterParameterGroup stored = new ClusterParameterGroup("pg1", "redshift-1.0", "d");
        stored.setTags(new LinkedHashMap<>(Map.of("env", "dev")));
        when(service.getClusterParameterGroup("pg1")).thenReturn(Optional.of(stored));
        when(service.storedTags(ARN_PREFIX + "parametergroup:pg1")).thenReturn(stored.getTags());
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterParameterGroup");
        r.setLogicalId("Params");

        TagFixtures.gave(r, "env");
        p.provision(r, json("""
            {"ParameterGroupName":"pg1","ParameterGroupFamily":"redshift-1.0","Description":"d"}"""), ctx("pg1"));

        verify(service).deleteTags(ARN_PREFIX + "parametergroup:pg1", List.of("env"));
        verify(service, never()).createTags(anyString(), any());
    }

    @Test
    void anUpdateDroppingATagKeyUntagsItOnTheCluster() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setTags(new LinkedHashMap<>(Map.of("env", "dev", "team", "data")));
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.storedTags(ARN_PREFIX + "cluster:warehouse")).thenReturn(stored.getTags());
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(stored);
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("Warehouse");

        TagFixtures.gave(r, "team");
        p.provision(r, json("""
            {"ClusterIdentifier":"warehouse","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Passw0rd!","Tags":[{"Key":"env","Value":"prod"}]}"""), ctx("warehouse"));

        verify(service).deleteTags(ARN_PREFIX + "cluster:warehouse", List.of("team"));
        verify(service).createTags(ARN_PREFIX + "cluster:warehouse", Map.of("env", "prod"));
    }

    @Test
    void provisionSubnetGroupWithGeneratedName() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterSubnetGroup");
        r.setLogicalId("Subnets");

        p.provision(r, json("""
            {"Description":"d","SubnetIds":["subnet-1"]}"""), ctx(null));

        assertNotNull(r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("ClusterSubnetGroupName"));
        verify(service).createClusterSubnetGroup(eq(r.getPhysicalId()), eq("d"), isNull(), eq(List.of("subnet-1")), eq(Map.of()));
    }

    @Test
    void deleteSubnetGroupToleratesNotFound() {
        RedshiftService service = service();
        doThrow(new AwsException("ClusterSubnetGroupNotFound", "gone", 404))
                .when(service).deleteClusterSubnetGroup("sg1");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertDoesNotThrow(() -> p.delete("AWS::Redshift::ClusterSubnetGroup", "sg1", "us-east-1"));
    }

    @Test
    void deleteSubnetGroupPropagatesUnexpectedError() {
        RedshiftService service = service();
        doThrow(new AwsException("InternalFailure", "boom", 500))
                .when(service).deleteClusterSubnetGroup("sg1");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertThrows(AwsException.class,
                () -> p.delete("AWS::Redshift::ClusterSubnetGroup", "sg1", "us-east-1"));
    }

    @Test
    void provisionSecurityGroupIsAcceptOnly() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::ClusterSecurityGroup");
        r.setLogicalId("SecGroup");

        p.provision(r, json("""
            {"Description":"sg desc"}"""), ctx(null));

        assertNotNull(r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Id"));
        verifyNoInteractions(service);
        assertDoesNotThrow(() -> p.delete("AWS::Redshift::ClusterSecurityGroup", r.getPhysicalId(), "us-east-1"));
    }

    private static final String PUBLIC_TEMPLATE = """
            {"ClusterIdentifier":"warehouse","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Passw0rd!","PubliclyAccessible":true}""";

    @Test
    void aCreatedClusterIsMadePublicWhenTheTemplateSaysSo() {
        RedshiftService service = service();
        when(service.createCluster("warehouse", "ra3.large", "admin", "Passw0rd!", null, List.of()))
                .thenReturn(availableCluster("warehouse"));
        when(service.modifyCluster("warehouse", null, null, null, null, null, null, null, true))
                .thenReturn(publicCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(PUBLIC_TEMPLATE), ctx(null));

        verify(service).modifyCluster("warehouse", null, null, null, null, null, null, null, true);
    }

    @Test
    void aRestoredClusterIsMadePublicWhenTheTemplateSaysSoAndGoesWhenThatFails() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        when(service.modifyCluster("restored", null, null, null, null, null, null, null, true))
                .thenThrow(new AwsException("InternalFailure", "The cluster could not be stored", 500));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);

        assertThrows(AwsException.class, () -> provisioner.provision(cluster("Warehouse"), json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "PubliclyAccessible":"true"}"""), ctx(null)));

        verify(service).deleteCreated(any());
    }

    @Test
    void anUpdateThatDropsPubliclyAccessibleMakesTheClusterPrivate() {
        RedshiftService service = service();
        Cluster stored = publicCluster("warehouse");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(stored);
        when(service.modifyCluster("warehouse", null, null, null, null, null, null, null, false))
                .thenReturn(availableCluster("warehouse"));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);

        provisioner.provision(cluster("Warehouse"), json(PUBLIC_TEMPLATE), ctx("warehouse"));
        verify(service, never()).modifyCluster("warehouse", null, null, null, null, null, null, null, false);
        provisioner.provision(cluster("Warehouse"),
                json(PUBLIC_TEMPLATE.replace(",\"PubliclyAccessible\":true", "")), ctx("warehouse"));

        verify(service).modifyCluster("warehouse", null, null, null, null, null, null, null, false);
    }

    private static StackResource cluster(String logicalId) {
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId(logicalId);
        return resource;
    }

    private Cluster publicCluster(String identifier) {
        Cluster cluster = availableCluster(identifier);
        cluster.setMasterUsername("admin");
        cluster.setPubliclyAccessible(true);
        return cluster;
    }

    @Test
    void snapshotPrivateAttributesUseHiddenKeys() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "MasterUsername":"admin","MasterUserPassword":"Template123","DBName":"dev"}"""), ctx(null));

        assertEquals("restored", resource.getAttributes().get("__FlociUsesRedshiftClusterIdentifier"));
        assertEquals("backup", resource.getAttributes().get("__FlociUsesRedshiftSnapshotIdentifier"));
        assertEquals("admin", resource.getAttributes().get("__FlociUsesRedshiftRestoreMasterUsername"));
        assertEquals("dev", resource.getAttributes().get("__FlociUsesRedshiftDBName"));
        assertNotNull(resource.getAttributes().get("__FlociUsesRedshiftMasterUserPasswordHash"));
        assertFalse(resource.getAttributes().containsValue("Template123"));
        assertTrue(resource.getAttributes().keySet().stream().noneMatch(key -> key.startsWith("Floci::")));
    }

    @Test
    void snapshotCreateRestoresWithoutMasterPasswordAndSetsReferences() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup",
                 "Tags":[{"Key":"env","Value":"restore"}]}"""), ctx(null));

        assertEquals("restored", resource.getPhysicalId());
        assertEquals("host-restored", resource.getAttributes().get("Endpoint.Address"));
        assertEquals("5439", resource.getAttributes().get("Endpoint.Port"));
        assertTrue(resource.getAttributes().get("ClusterNamespaceArn").contains(":namespace:"));
        verify(service).createTags(ARN_PREFIX + "cluster:restored", Map.of("env", "restore"));
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    @Test
    void unchangedSnapshotUpdatesWithoutRestoringAgain() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        when(service.modifyCluster(eq("restored"), eq("ra3.large"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(availableCluster("restored"));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");
        JsonNode props = json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup"}""");
        provisioner.provision(resource, props, ctx(null));
        provisioner.provision(resource, props, ctx("restored"));

        verify(service).restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null);
        assertEquals("restored", resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void changedSnapshotReplacesAndRollbackRestoresPriorSnapshot() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot(anyString(), anyString(), isNull(), isNull(), eq("ra3.large"), isNull(), eq(false), isNull(), eq("us-east-1"),
                isNull()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");
        JsonNode original = json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup",
                 "MasterUsername":"admin","MasterUserPassword":"Original123","DBName":"dev"}""");
        provisioner.provision(resource, original, ctx(null));
        resource.getAttributes().put("MasterPasswordSecretArn", "old-managed-secret");
        String originalPasswordHash = resource.getAttributes().get("__FlociUsesRedshiftMasterUserPasswordHash");
        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"new-backup",
                 "MasterUsername":"other","MasterUserPassword":"Replacement123","DBName":"analytics"}"""),
                ctx("restored"));

        String replacement = resource.getPhysicalId();
        assertNotEquals("restored", replacement);
        assertFalse(resource.getAttributes().containsKey("MasterPasswordSecretArn"));
        assertEquals("restored", provisioner.updateCleanupPhysicalId(resource));
        verify(service).restoreFromClusterSnapshot(replacement, "new-backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null);
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("restored", resource.getPhysicalId());
        assertEquals("backup", resource.getAttributes().get("__FlociUsesRedshiftSnapshotIdentifier"));
        assertEquals("admin", resource.getAttributes().get("__FlociUsesRedshiftRestoreMasterUsername"));
        assertEquals("dev", resource.getAttributes().get("__FlociUsesRedshiftDBName"));
        assertEquals(originalPasswordHash, resource.getAttributes().get("__FlociUsesRedshiftMasterUserPasswordHash"));
        assertFalse(resource.getAttributes().containsKey("__FlociRedshiftPriorAttributes"));
        verify(service).deleteCluster(replacement);
        when(service.modifyCluster(eq("restored"), eq("ra3.large"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(availableCluster("restored"));
        provisioner.provision(resource, original, ctx("restored"));
        assertEquals("restored", resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void missingSnapshotPropagatesWithoutAssigningPhysicalId() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "missing", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenThrow(new AwsException("ClusterSnapshotNotFound", "Snapshot missing not found", 404));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"missing"}"""), ctx(null)));

        assertEquals("ClusterSnapshotNotFound", error.getErrorCode());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void snapshotCreateForwardsManagedPasswordAndSubnetSettings() {
        RedshiftService service = service();
        Cluster restored = availableCluster("restored");
        restored.setMasterPasswordSecretArn("secret-arn");
        when(operationCaller.caller("us-east-1")).thenReturn(CALLER);
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", "restore-subnets",
                true, "alias/restore", "us-east-1", CALLER)).thenReturn(restored);
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "ClusterSubnetGroupName":"restore-subnets","ManageMasterPassword":true,
                 "MasterPasswordSecretKmsKeyId":"alias/restore"}"""), ctx(null));

        assertEquals("restored", resource.getPhysicalId());
        assertEquals("secret-arn", resource.getAttributes().get("MasterPasswordSecretArn"));
    }

    @Test
    void snapshotCreateCleansUpWhenConfigurationFails() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        when(service.modifyCluster(eq("restored"), eq("ra3.large"), isNull(), isNull(), eq("params"), anyList()))
                .thenThrow(new AwsException("InternalFailure", "storage failed", 500));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        assertThrows(AwsException.class, () -> provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "ClusterParameterGroupName":"params"}"""), ctx(null)));

        verify(service).deleteCreated(any());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void blankSnapshotIsRejectedBeforeCreatingACluster() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                json("{\"SnapshotIdentifier\":\" \"}"), ctx(null)));

        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void unchangedTemplateAfterSnapshotReplacementKeepsTheReplacement() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot(anyString(), anyString(), isNull(), isNull(), anyString(), isNull(),
                eq(false), isNull(), eq("us-east-1"), isNull()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        when(service.modifyCluster(anyString(), eq("ra3.large"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");
        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup"}"""), ctx(null));
        JsonNode changed = json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"new-backup"}""");
        provisioner.provision(resource, changed, ctx("restored"));
        String replacement = resource.getPhysicalId();
        provisioner.completeUpdate(resource);
        provisioner.clearUpdate(resource);

        provisioner.provision(resource, changed, ctx(replacement));

        assertEquals(replacement, resource.getPhysicalId());
        verify(service).modifyCluster(eq(replacement), eq("ra3.large"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull());
    }

    @Test
    void removingSnapshotReplacesWithFreshCluster() {
        RedshiftService service = service();
        when(service.createCluster(anyString(), eq("ra3.large"), eq("admin"), eq("Secret123"), isNull(), anyList()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");
        resource.setPhysicalId("restored");
        resource.getAttributes().put("__FlociUsesRedshiftSnapshotIdentifier", "backup");

        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","MasterUsername":"admin",
                 "MasterUserPassword":"Secret123"}"""), ctx("restored"));

        assertNotEquals("restored", resource.getPhysicalId());
        assertEquals("restored", provisioner.updateCleanupPhysicalId(resource));
        assertFalse(resource.getAttributes().containsKey("__FlociUsesRedshiftSnapshotIdentifier"));
    }

    @Test
    void snapshotCreateCleansUpWhenTaggingFails() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        doThrow(new AwsException("InternalFailure", "tag storage failed", 500))
                .when(service).createTags(ARN_PREFIX + "cluster:restored", Map.of("env", "restore"));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        assertThrows(AwsException.class, () -> provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "Tags":[{"Key":"env","Value":"restore"}]}"""), ctx(null)));

        verify(service).deleteCreated(any());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void managedSnapshotCreateRejectsAnExplicitPassword() {
        RedshiftService service = service();
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::Redshift::Cluster");
        resource.setLogicalId("Warehouse");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup",
                 "ManageMasterPassword":true,"MasterUserPassword":"Secret123"}"""), ctx(null)));

        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void provisionCreatesClusterAndSetsRefAndEndpointAttributes() {
        RedshiftService service = service();
        when(service.createCluster(eq("my-cluster"), eq("ra3.large"), eq("admin"), eq("Secret123"),
                isNull(), anyList())).thenReturn(availableCluster("my-cluster"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("Warehouse");
        JsonNode props = json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.large",
             "MasterUsername":"admin","MasterUserPassword":"Secret123",
             "ClusterType":"single-node","DBName":"dev"}""");

        p.provision(r, props, ctx(null));

        assertEquals("my-cluster", r.getPhysicalId());
        assertEquals("host-my-cluster", r.getAttributes().get("Endpoint.Address"));
        assertEquals("5439", r.getAttributes().get("Endpoint.Port"));
        assertFalse(r.getAttributes().containsKey("Id"));
        assertTrue(r.getAttributes().get("ClusterNamespaceArn")
                .startsWith("arn:aws:redshift:us-east-1:000000000000:namespace:"));
    }

    @Test
    void provisionGeneratesLowercaseIdentifierWhenAbsent() {
        RedshiftService service = service();
        when(service.createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList()))
                .thenAnswer(inv -> availableCluster(inv.getArgument(0)));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("MyWarehouse");
        p.provision(r, json("""
            {"NodeType":"ra3.large","MasterUsername":"admin","MasterUserPassword":"Secret123"}"""),
            ctx(null));

        assertEquals(r.getPhysicalId().toLowerCase(), r.getPhysicalId());
        assertTrue(r.getPhysicalId().length() <= 63);
    }

    @Test
    void provisionSupportsManageMasterPassword() {
        RedshiftService service = service();
        when(operationCaller.caller("us-east-1")).thenReturn(CALLER);
        when(service.createClusterWithManagedMasterPassword(anyString(), anyString(), anyString(), isNull(),
                anyList(), anyList(), any(), anyString(), isNull(), isNull(), isNull(), eq(CALLER))).thenAnswer(inv -> {
            Cluster cluster = availableCluster(inv.getArgument(0));
            cluster.setMasterPasswordSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:redshift-managed");
            return cluster;
        });
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");

        p.provision(r, json("""
            {"NodeType":"ra3.large","MasterUsername":"admin","ManageMasterPassword":true,
             "MasterPasswordSecretKmsKeyId":"alias/redshift-key"}"""), ctx(null));

        verify(service).createClusterWithManagedMasterPassword(anyString(), eq("ra3.large"), eq("admin"),
                isNull(), anyList(), eq(List.of()), eq("alias/redshift-key"), eq("us-east-1"),
                isNull(), isNull(), isNull(), eq(CALLER));
        assertEquals("arn:aws:secretsmanager:us-east-1:000000000000:secret:redshift-managed",
                r.getAttributes().get("MasterPasswordSecretArn"));
    }

    @Test
    void provisionRejectsMissingMasterPassword() {
        RedshiftClusterCfnProvisioner p = provisioner(service());
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");

        AwsException ex = assertThrows(AwsException.class, () -> p.provision(r, json("""
            {"NodeType":"ra3.large","MasterUsername":"admin"}"""), ctx(null)));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void provisionAppliesTags() {
        RedshiftService service = service();
        when(service.createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("my-cluster"));
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");

        p.provision(r, json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123","Tags":[{"Key":"env","Value":"dev"}]}"""), ctx(null));

        verify(service).createTags(ARN_PREFIX + "cluster:my-cluster", Map.of("env", "dev"));
    }

    @Test
    void deleteCallsDeleteClusterAndToleratesNotFound() {
        RedshiftService service = service();
        doThrow(new AwsException("ClusterNotFound", "gone", 404)).when(service).deleteCluster("my-cluster");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertDoesNotThrow(() -> p.delete("AWS::Redshift::Cluster", "my-cluster", "us-east-1"));
    }

    @Test
    void deletePropagatesUnexpectedError() {
        RedshiftService service = service();
        doThrow(new AwsException("InternalFailure", "boom", 500)).when(service).deleteCluster("my-cluster");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        assertThrows(AwsException.class,
                () -> p.delete("AWS::Redshift::Cluster", "my-cluster", "us-east-1"));
    }

    @Test
    void updateInPlaceCallsModifyCluster() {
        RedshiftService service = service();
        when(operationCaller.caller("us-east-1")).thenReturn(CALLER);
        when(service.modifyCluster(eq("my-cluster"), eq("ra3.4xlarge"), isNull(), eq("NewSecret9"),
                isNull(), anyList(), isNull(), isNull(), isNull(), eq(CALLER)))
                .thenReturn(availableCluster("my-cluster"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        p.provision(r, json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.4xlarge","MasterUsername":"admin",
             "MasterUserPassword":"NewSecret9"}"""), ctx("my-cluster"));

        verify(service).modifyCluster(eq("my-cluster"), eq("ra3.4xlarge"), isNull(), eq("NewSecret9"),
                isNull(), anyList(), isNull(), isNull(), isNull(), eq(CALLER));
        verify(service, never()).createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList());
    }

    private static final String REPLACEMENT_CLUSTER = """
            {"ClusterIdentifier":"new-name","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123"}""";

    private RedshiftService serviceReplacing() {
        RedshiftService service = service();
        when(service.createCluster(eq("new-name"), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("new-name"));
        when(service.describeClusters("old-name")).thenReturn(List.of(availableCluster("old-name")));
        return service;
    }

    @Test
    void aReplacedClusterUnderSnapshotIsSnapshotBeforeItIsDeleted() {
        RedshiftService service = serviceReplacing();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = cluster("W");
        p.provision(r, json(REPLACEMENT_CLUSTER), ctx("old-name"));
        r.setUpdateReplacePolicy("Snapshot");

        assertTrue(p.completeUpdate(r).complete());

        InOrder order = inOrder(service);
        order.verify(service).createSnapshot(startsWith("old-name-"), eq("old-name"));
        order.verify(service).deleteCluster("old-name");
    }

    @Test
    void aClusterSnapshotThatCannotBeTakenKeepsTheReplacedClusterOwedItsDelete() {
        RedshiftService service = serviceReplacing();
        doThrow(new AwsException("InvalidClusterState", "paused", 400))
                .when(service).createSnapshot(anyString(), eq("old-name"));
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = cluster("W");
        p.provision(r, json(REPLACEMENT_CLUSTER), ctx("old-name"));
        r.setUpdateReplacePolicy("Snapshot");

        assertFalse(p.completeUpdate(r).complete());

        verify(service, never()).deleteCluster("old-name");
        assertEquals("old-name", p.updateCleanupPhysicalId(r), "still owed");
    }

    @Test
    void aRetryAfterAFailedDeleteReplacesTheClusterSnapshotWithAFreshOne() {
        RedshiftService service = serviceReplacing();
        Set<String> snapshots = keepSnapshots(service);
        doThrow(new AwsException("InvalidClusterState", "busy", 400)).when(service).deleteCluster("old-name");
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = replacedUnderSnapshot(p);
        assertFalse(p.completeUpdate(r).complete());
        String first = Set.copyOf(snapshots).iterator().next();
        doReturn(null).when(service).deleteCluster("old-name");

        assertTrue(p.completeUpdate(r).complete());

        assertEquals(1, snapshots.size());
        String fresh = snapshots.iterator().next();
        assertNotEquals(first, fresh);
        InOrder order = inOrder(service);
        order.verify(service).createSnapshot(first, "old-name");
        order.verify(service).createSnapshot(fresh, "old-name");
        order.verify(service).deleteSnapshot(first, "old-name");
        order.verify(service).deleteCluster("old-name");
    }

    /** The first delete may have removed the container, and then the snapshot it took is the only copy left. */
    @Test
    void aRetryThatCannotTakeAFreshClusterSnapshotKeepsTheOneItHas() {
        RedshiftService service = serviceReplacing();
        Set<String> snapshots = keepSnapshots(service);
        doThrow(new AwsException("InternalFailure", "no answer", 500)).when(service).deleteCluster("old-name");
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = replacedUnderSnapshot(p);
        assertFalse(p.completeUpdate(r).complete());
        Set<String> taken = Set.copyOf(snapshots);
        doAnswer(call -> {
            throw taken.contains(call.<String>getArgument(0))
                    ? new AwsException("ClusterSnapshotAlreadyExists", "taken", 400)
                    : new AwsException("InternalFailure", "no container", 500);
        }).when(service).createSnapshot(anyString(), eq("old-name"));

        assertFalse(p.completeUpdate(r).complete());

        assertEquals(taken, snapshots);
        verify(service, never()).deleteSnapshot(anyString(), anyString());
        verify(service).deleteCluster("old-name");
    }

    @Test
    void aRetryOnAClusterBeingDeletedKeepsItsSnapshotAndTakesNoSecondOne() {
        RedshiftService service = serviceReplacing();
        Set<String> snapshots = keepSnapshots(service);
        doThrow(new AwsException("InternalFailure", "no answer", 500)).when(service).deleteCluster("old-name");
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = replacedUnderSnapshot(p);
        assertFalse(p.completeUpdate(r).complete());
        Cluster deleting = availableCluster("old-name");
        deleting.setClusterStatus("deleting");
        when(service.describeClusters("old-name")).thenReturn(List.of(deleting));
        doReturn(null).when(service).deleteCluster("old-name");

        assertTrue(p.completeUpdate(r).complete());

        verify(service).createSnapshot(anyString(), eq("old-name"));
        assertEquals(1, snapshots.size());
        verify(service, never()).deleteSnapshot(anyString(), anyString());
    }

    private StackResource replacedUnderSnapshot(RedshiftClusterCfnProvisioner p) {
        StackResource r = cluster("W");
        p.provision(r, json(REPLACEMENT_CLUSTER), ctx("old-name"));
        r.setUpdateReplacePolicy("Snapshot");
        return r;
    }

    /** Has {@code service} hold the ids of the snapshots taken of {@code old-name} and not deleted since. */
    private static Set<String> keepSnapshots(RedshiftService service) {
        Set<String> held = new LinkedHashSet<>();
        doAnswer(call -> {
            held.add(call.getArgument(0));
            return null;
        }).when(service).createSnapshot(anyString(), eq("old-name"));
        doAnswer(call -> {
            held.remove(call.<String>getArgument(0));
            return null;
        }).when(service).deleteSnapshot(anyString(), eq("old-name"));
        when(service.getSnapshot(anyString())).thenAnswer(call ->
                held.contains(call.<String>getArgument(0)) ? Optional.of(new Snapshot()) : Optional.empty());
        return held;
    }

    @Test
    void aReplacedClusterWithoutSnapshotPolicyIsDeletedWithoutOne() {
        RedshiftService service = serviceReplacing();
        RedshiftClusterCfnProvisioner p = provisioner(service);
        StackResource r = cluster("W");
        p.provision(r, json(REPLACEMENT_CLUSTER), ctx("old-name"));

        assertTrue(p.completeUpdate(r).complete());

        verify(service, never()).createSnapshot(anyString(), anyString());
        verify(service).deleteCluster("old-name");
    }

    /** An update of {@code old-name} into {@code new-name} by a caller whose policy allows {@code actions} alone. */
    private StackResource replaceAs(RedshiftService service, String updateReplacePolicy, String... actions) {
        String policy = """
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(provisioner(service))), mock(CfnDynamicReferences.class),
                null, CfnResourceAccesses.enforcing(policy));
        return dispatcher.provision("W", "AWS::Redshift::Cluster", json(REPLACEMENT_CLUSTER),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value),
                "us-east-1", "000000000000", "test-stack", "old-name", Map.of(), event -> { },
                json(REPLACEMENT_CLUSTER.replace("new-name", "old-name")), null, null, null, null, null,
                updateReplacePolicy);
    }

    private static void assertRefusedFor(StackResource resource, String action) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("AccessDenied", resource.getErrorCode());
        assertTrue(resource.getStatusReason().contains(action), resource.getStatusReason());
    }

    @Test
    void aReplacedClusterIsRefusedBeforeItIsMadeWhenNobodyMayDeleteOrSnapshotItsPredecessor() {
        RedshiftService service = serviceReplacing();

        StackResource noDelete = replaceAs(service, "Delete", "redshift:CreateCluster");
        assertRefusedFor(noDelete, "redshift:DeleteCluster");

        StackResource noSnapshot = replaceAs(service, "Snapshot", "redshift:CreateCluster", "redshift:DeleteCluster");
        assertRefusedFor(noSnapshot, "redshift:CreateClusterSnapshot");

        verify(service, never()).createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList());

        StackResource retained = replaceAs(service, "Retain", "redshift:CreateCluster");
        assertEquals("CREATE_COMPLETE", retained.getStatus(), retained.getStatusReason());
        StackResource allowed = replaceAs(service, "Snapshot",
                "redshift:CreateCluster", "redshift:DeleteCluster", "redshift:CreateClusterSnapshot");
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(service, never()).createSnapshot(anyString(), anyString());
        verify(service, never()).deleteCluster(anyString());
    }

    private static final String FINAL_SNAPSHOT = "old-name-0123456789abcdef0123456789abcdef";

    /** A service that has {@code old-name} on file in {@code status}. */
    private RedshiftService serviceHolding(String status) {
        RedshiftService service = service();
        Cluster cluster = availableCluster("old-name");
        cluster.setClusterStatus(status);
        cluster.setSnapshotGeneration("01234567-89ab-cdef-0123-456789abcdef");
        when(service.describeClusters("old-name")).thenReturn(List.of(cluster));
        return service;
    }

    /** A stack's delete of {@code old-name} by a caller whose policy allows {@code actions} alone. */
    private void deleteAs(RedshiftService service, String deletionPolicy, String... actions) {
        String policy = """
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
        StackResource resource = cluster("W");
        resource.setPhysicalId("old-name");
        resource.setDeletionPolicy(deletionPolicy);
        new CfnResourceDispatcher(MAPPER, new CloudFormationResourceRegistry(List.of(provisioner(service))),
                mock(CfnDynamicReferences.class), null, CfnResourceAccesses.enforcing(policy))
                .delete(resource, "us-east-1");
    }

    @Test
    void aStackDeleteUnderSnapshotSnapshotsTheClusterBeforeItIsDeleted() {
        RedshiftService service = serviceHolding("available");

        deleteAs(service, "Snapshot", "redshift:DeleteCluster", "redshift:CreateClusterSnapshot");

        InOrder order = inOrder(service);
        order.verify(service).createSnapshot(FINAL_SNAPSHOT, "old-name");
        order.verify(service).deleteCluster("old-name");
    }

    @Test
    void aStackDeleteKeepsAClusterWhoseSnapshotCannotBeTaken() {
        RedshiftService service = serviceHolding("paused");
        doThrow(new AwsException("InvalidClusterState", "paused", 400))
                .when(service).createSnapshot(anyString(), eq("old-name"));

        AwsException failure = assertThrows(AwsException.class,
                () -> deleteAs(service, "Snapshot", "redshift:DeleteCluster", "redshift:CreateClusterSnapshot"));

        assertEquals("Could not take the final snapshot " + FINAL_SNAPSHOT + " of Redshift cluster old-name, "
                + "so it was not deleted: paused", failure.getMessage());
        verify(service, never()).deleteCluster(anyString());
    }

    /** Whichever name the snapshot of the failed attempt has, the fresh one takes one that is free. */
    @ParameterizedTest
    @CsvSource({FINAL_SNAPSHOT + "," + FINAL_SNAPSHOT + "-2", FINAL_SNAPSHOT + "-2," + FINAL_SNAPSHOT})
    void aRetriedStackDeleteTakesAFreshSnapshotAndOnlyThenRemovesTheEarlierOne(String earlier, String fresh) {
        RedshiftService service = serviceHolding("available");
        Snapshot theUsers = snapshot("old-name-before-the-migration");
        when(service.describeSnapshots(null, "old-name")).thenReturn(List.of(theUsers, snapshot(earlier)));

        deleteAs(service, "Snapshot", "redshift:DeleteCluster", "redshift:CreateClusterSnapshot");

        InOrder order = inOrder(service);
        order.verify(service).createSnapshot(fresh, "old-name");
        order.verify(service).deleteSnapshot(earlier, "old-name");
        order.verify(service).deleteCluster("old-name");
        verify(service, never()).deleteSnapshot(theUsers.getSnapshotIdentifier(), "old-name");
    }

    @Test
    void aRetriedStackDeleteThatCannotTakeAFreshSnapshotKeepsTheClusterAndTheEarlierOne() {
        RedshiftService service = serviceHolding("available");
        when(service.describeSnapshots(null, "old-name")).thenReturn(List.of(snapshot(FINAL_SNAPSHOT)));
        doThrow(new AwsException("InternalFailure", "no container", 500))
                .when(service).createSnapshot(anyString(), eq("old-name"));

        assertThrows(AwsException.class,
                () -> deleteAs(service, "Snapshot", "redshift:DeleteCluster", "redshift:CreateClusterSnapshot"));

        verify(service, never()).deleteSnapshot(anyString(), anyString());
        verify(service, never()).deleteCluster(anyString());
    }

    @Test
    void aRetriedStackDeleteOfAClusterBeingDeletedKeepsItsSnapshotAndTakesNoSecondOne() {
        RedshiftService service = serviceHolding("deleting");
        when(service.describeSnapshots(null, "old-name")).thenReturn(List.of(snapshot(FINAL_SNAPSHOT)));

        deleteAs(service, "Snapshot", "redshift:DeleteCluster");

        verify(service, never()).createSnapshot(anyString(), anyString());
        verify(service, never()).deleteSnapshot(anyString(), anyString());
        verify(service).deleteCluster("old-name");
    }

    private static Snapshot snapshot(String id) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier(id);
        return snapshot;
    }

    @Test
    void aStackDeleteOfAClusterAlreadyGoneTakesNoSnapshotAndAsksForNone() {
        RedshiftService service = service();
        when(service.describeClusters("old-name")).thenThrow(new AwsException("ClusterNotFound", "gone", 404));

        deleteAs(service, "Snapshot", "redshift:DeleteCluster");

        verify(service, never()).createSnapshot(anyString(), anyString());
        verify(service).deleteCluster("old-name");
    }

    @Test
    void aStackDeleteIsRefusedBeforeTheSnapshotWhenTheCallerMayNotTakeIt() {
        RedshiftService service = serviceHolding("available");

        AwsException refused = assertThrows(AwsException.class,
                () -> deleteAs(service, "Snapshot", "redshift:DeleteCluster"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("redshift:CreateClusterSnapshot"), refused.getMessage());
        verify(service, never()).deleteCluster(anyString());

        deleteAs(service, "Delete", "redshift:DeleteCluster");
        deleteAs(service, null, "redshift:DeleteCluster");
        verify(service, times(2)).deleteCluster("old-name");
        verify(service, never()).createSnapshot(anyString(), anyString());
    }

    @Test
    void replacementCreatesNewClusterAndReportsOldIdForCleanup() {
        RedshiftService service = service();
        when(service.createCluster(eq("new-name"), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("new-name"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        // prior id "old-name" differs from the template's new ClusterIdentifier "new-name"
        p.provision(r, json("""
            {"ClusterIdentifier":"new-name","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123"}"""), ctx("old-name"));

        assertEquals("new-name", r.getPhysicalId());
        assertEquals("old-name", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));

        when(service.deleteCluster("old-name")).thenReturn(null);
        UpdateCleanupResult result = p.completeUpdate(r);
        verify(service).deleteCluster("old-name");
        assertEquals(new UpdateCleanupResult(true, true, "old-name", 0, null), result);
    }

    @Test
    void replacementCleanupToleratesAlreadyDeletedOldCluster() {
        RedshiftService service = service();
        when(service.createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("new-name"));
        doThrow(new AwsException("ClusterNotFound", "gone", 404)).when(service).deleteCluster("old-name");
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        p.provision(r, json("""
            {"ClusterIdentifier":"new-name","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123"}"""), ctx("old-name"));

        assertDoesNotThrow(() -> p.completeUpdate(r));
    }

    @Test
    void clearUpdateDropsCleanupRecord() {
        RedshiftService service = service();
        when(service.createCluster(eq("new-name"), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("new-name"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        p.provision(r, json("""
            {"ClusterIdentifier":"new-name","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123"}"""), ctx("old-name"));

        assertTrue(p.hasReplacementUpdate(r));
        p.completeUpdate(r);
        p.clearUpdate(r);
        assertFalse(p.hasReplacementUpdate(r));
        assertNull(p.updateCleanupPhysicalId(r));
    }

    @Test
    void rollbackUpdateRestoresPriorPhysicalIdAndDeletesReplacement() {
        RedshiftService service = service();
        when(service.createCluster(eq("new-name"), anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(availableCluster("new-name"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        r.setPhysicalId("old-name");
        r.getAttributes().put("Id", "old-name");

        p.provision(r, json("""
            {"ClusterIdentifier":"new-name","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123"}"""), ctx("old-name"));

        assertEquals("new-name", r.getPhysicalId());
        assertTrue(p.rollbackUpdate(r));
        assertEquals("old-name", r.getPhysicalId());
        verify(service).deleteCluster("new-name");
    }

    @Test
    void changingMasterUsernameTriggersReplacement() {
        RedshiftService service = service();
        Cluster existing = availableCluster("my-cluster");
        existing.setMasterUsername("admin");
        when(service.describeClusters("my-cluster")).thenReturn(List.of(existing));
        when(service.createCluster(anyString(), anyString(), eq("newadmin"), anyString(), any(), anyList()))
                .thenAnswer(inv -> availableCluster(inv.getArgument(0)));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        p.provision(r, json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.large","MasterUsername":"newadmin",
             "MasterUserPassword":"Secret123"}"""), ctx("my-cluster"));

        assertNotEquals("my-cluster", r.getPhysicalId());
        assertTrue(r.getPhysicalId().startsWith("my-cluster-"));
        assertEquals("my-cluster", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));

        when(service.deleteCluster("my-cluster")).thenReturn(null);
        UpdateCleanupResult result = p.completeUpdate(r);
        verify(service).deleteCluster("my-cluster");
        assertEquals(new UpdateCleanupResult(true, true, "my-cluster", 0, null), result);
    }

    @Test
    void changingClusterSubnetGroupTriggersReplacement() {
        RedshiftService service = service();
        Cluster existing = availableCluster("my-cluster");
        existing.setMasterUsername("admin");
        existing.setClusterSubnetGroupName("subnet-group-1");
        when(service.describeClusters("my-cluster")).thenReturn(List.of(existing));
        when(service.createCluster(anyString(), anyString(), anyString(), anyString(), eq("subnet-group-2"), anyList()))
                .thenAnswer(inv -> availableCluster(inv.getArgument(0)));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        p.provision(r, json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123","ClusterSubnetGroupName":"subnet-group-2"}"""), ctx("my-cluster"));

        assertNotEquals("my-cluster", r.getPhysicalId());
        assertEquals("my-cluster", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));
    }

    @ParameterizedTest
    @ValueSource(strings = {"__FlociUsesRedshiftDBName", "Floci::DBName"})
    void changingDBNameTriggersReplacement(String dbNameKey) {
        RedshiftService service = service();
        Cluster existing = availableCluster("my-cluster");
        existing.setMasterUsername("admin");
        when(service.describeClusters("my-cluster")).thenReturn(List.of(existing));
        when(service.createCluster(anyString(), anyString(), anyString(), anyString(), any(), anyList()))
                .thenAnswer(inv -> availableCluster(inv.getArgument(0)));
        when(service.modifyCluster(eq("my-cluster"), any(), any(), any(), any(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(availableCluster("my-cluster"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        r.setPhysicalId("my-cluster");
        r.getAttributes().put("Floci::DBName", "analytics");
        r.getAttributes().put(dbNameKey, "dev");

        p.provision(r, json("""
            {"ClusterIdentifier":"my-cluster","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Secret123","DBName":"analytics"}"""), ctx("my-cluster"));

        assertNotEquals("my-cluster", r.getPhysicalId());
        assertEquals("my-cluster", p.updateCleanupPhysicalId(r));
        assertTrue(p.hasReplacementUpdate(r));
        assertEquals("analytics", r.getAttributes().get("__FlociUsesRedshiftDBName"));
    }

    @Test
    void unrelatedUpdateOnSnapshotRestoredClusterPreservesInheritedPassword() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null, "us-east-1",
                null))
                .thenReturn(availableCluster("restored"));
        when(service.modifyCluster(eq("restored"), eq("ra3.xlplus"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(availableCluster("restored"));
        RedshiftClusterCfnProvisioner p = provisioner(service);

        StackResource r = new StackResource();
        r.setResourceType("AWS::Redshift::Cluster");
        r.setLogicalId("W");
        // Initial restore with template password "TemplatePass1" (deliberately ignored during snapshot restore)
        p.provision(r, json("""
            {"ClusterIdentifier":"restored","NodeType":"ra3.large","SnapshotIdentifier":"backup",
             "MasterUserPassword":"TemplatePass1"}"""), ctx(null));

        // Now an unrelated update: NodeType changes to ra3.xlplus, MasterUserPassword unchanged
        p.provision(r, json("""
            {"ClusterIdentifier":"restored","NodeType":"ra3.xlplus","SnapshotIdentifier":"backup",
             "MasterUserPassword":"TemplatePass1"}"""), ctx("restored"));

        // Password passed to modifyCluster must be null, preserving inherited password
        verify(service).modifyCluster(eq("restored"), eq("ra3.xlplus"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull());

        // Now explicitly updating MasterUserPassword to a new password
        when(service.modifyCluster(eq("restored"), eq("ra3.xlplus"), isNull(), eq("BrandNewPass2"), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenReturn(availableCluster("restored"));
        p.provision(r, json("""
            {"ClusterIdentifier":"restored","NodeType":"ra3.xlplus","SnapshotIdentifier":"backup",
             "MasterUserPassword":"BrandNewPass2"}"""), ctx("restored"));

        verify(service).modifyCluster(eq("restored"), eq("ra3.xlplus"), isNull(), eq("BrandNewPass2"), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull());
    }

    private static final String CREATE_PREFIX = """
            {"ClusterIdentifier":"warehouse","NodeType":"ra3.large","MasterUsername":"admin",
             "MasterUserPassword":"Passw0rd!\"""";

    private String template(String extra) {
        return CREATE_PREFIX + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private RedshiftService serviceWithCluster() {
        RedshiftService service = service();
        when(service.createCluster("warehouse", "ra3.large", "admin", "Passw0rd!", null, List.of()))
                .thenReturn(availableCluster("warehouse"));
        return service;
    }

    /** Retention, Multi-AZ and public access change through one modification, not one call each. */
    @Test
    void retentionMultiAzAndPublicAccessAreOneModification() {
        // Catches: a template that sets all three property values making three separate modify calls.
        RedshiftService service = serviceWithCluster();
        when(service.modifyCluster("warehouse", null, null, null, null, null, true, 7, true))
                .thenReturn(publicCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "AutomatedSnapshotRetentionPeriod":7,"MultiAZ":true,"PubliclyAccessible":true""")), ctx(null));

        verify(service).modifyCluster("warehouse", null, null, null, null, null, true, 7, true);
        verify(service, never()).modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    /** A cluster already at the template's retention, Multi-AZ and public access is not modified. */
    @Test
    void aClusterAlreadyAtTheTemplateIsNotModified() {
        // Catches: an update that calls ModifyCluster for a value the cluster already has.
        RedshiftService service = serviceWithCluster();

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "AutomatedSnapshotRetentionPeriod":1,"MultiAZ":false""")), ctx(null));

        verify(service, never()).modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    /** An update that drops AutomatedSnapshotRetentionPeriod returns the cluster to the page's default of one day. */
    @Test
    void anUpdateThatDropsRetentionReturnsToTheDefault() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setAutomatedSnapshotRetentionPeriod(14);
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.modifyCluster("warehouse", null, null, null, null, null, null, 1, null))
                .thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));

        // Catches: a dropped retention left at its old value.
        verify(service).modifyCluster("warehouse", null, null, null, null, null, null, 1, null);
    }

    /** The stored-and-reported settings reach the service together and are checked before a cluster exists. */
    @Test
    void storedSettingsAreAppliedToTheCreatedCluster() {
        RedshiftService service = serviceWithCluster();
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(availableCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "Encrypted":true,"KmsKeyId":"alias/data","PreferredMaintenanceWindow":"Sun:03:00-Sun:03:30",
                "AllowVersionUpgrade":false,"EnhancedVpcRouting":true,"AvailabilityZone":"us-east-1b",
                "AvailabilityZoneRelocation":true,"MaintenanceTrackName":"trailing\"""")), ctx(null));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        RedshiftClusterSettings settings = captor.getValue();
        // Catches: a setting the template gives that is dropped on the way to the service.
        assertEquals("trailing", settings.maintenanceTrackName());
        assertEquals(Boolean.TRUE, settings.encrypted());
        assertEquals("alias/data", settings.kmsKeyId());
        assertEquals("sun:03:00-sun:03:30", settings.preferredMaintenanceWindow());
        assertEquals(Boolean.FALSE, settings.allowVersionUpgrade());
        assertEquals(Boolean.TRUE, settings.enhancedVpcRouting());
        assertEquals("us-east-1b", settings.availabilityZone());
        assertEquals(Boolean.TRUE, settings.availabilityZoneRelocation());
    }

    @Test
    void anInvalidMaintenanceWindowIsRefusedBeforeACluster() {
        // Catches: a cluster created and then deleted again for a window that could never be stored.
        RedshiftService service = service();

        AwsException error = assertThrows(AwsException.class, () -> provisioner(service)
                .provision(cluster("Warehouse"), json(template("""
                        "PreferredMaintenanceWindow":"sun:03:00-sun:03:10\"""")), ctx(null)));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    @Test
    void anUnknownMaintenanceTrackIsRefusedBeforeACluster() {
        // Catches: a cluster created and then deleted again for a track that does not exist.
        RedshiftService service = service();

        AwsException error = assertThrows(AwsException.class, () -> provisioner(service)
                .provision(cluster("Warehouse"), json(template("""
                        "MaintenanceTrackName":"nosuch\"""")), ctx(null)));

        assertEquals("InvalidClusterTrack", error.getErrorCode());
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    @Test
    void aClusterTypeAndNodeCountAreAppliedToTheCreatedCluster() {
        RedshiftService service = serviceWithCluster();
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(availableCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "ClusterType":"multi-node","NumberOfNodes":3""")), ctx(null));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        // Catches: a node count the template gives that is dropped on the way to the service.
        assertEquals(3, captor.getValue().numberOfNodes());
    }

    @Test
    void aNodeCountIsAppliedToAClusterWithAManagedPasswordAndToARestoredOne() {
        RedshiftService service = service();
        when(operationCaller.caller("us-east-1")).thenReturn(CALLER);
        when(service.createClusterWithManagedMasterPassword(eq("managed-multi"), eq("ra3.large"), eq("admin"),
                isNull(), anyList(), eq(List.of()), isNull(), eq("us-east-1"), isNull(), isNull(), isNull(),
                eq(CALLER))).thenReturn(availableCluster("managed-multi"));
        when(service.restoreFromClusterSnapshot("restored", "backup", null, null, "ra3.large", null, false, null,
                "us-east-1", CALLER)).thenReturn(availableCluster("restored"));
        when(service.applyClusterSettings(anyString(), any()))
                .thenAnswer(call -> availableCluster(call.getArgument(0)));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);

        provisioner.provision(cluster("Managed"), json("""
                {"ClusterIdentifier":"managed-multi","NodeType":"ra3.large","ClusterType":"multi-node",
                 "NumberOfNodes":4,"MasterUsername":"admin","ManageMasterPassword":true}"""), ctx(null));
        provisioner.provision(cluster("Restored"), json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "NumberOfNodes":2}"""), ctx(null));

        ArgumentCaptor<RedshiftClusterSettings> settings = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("managed-multi"), settings.capture());
        assertEquals(4, settings.getValue().numberOfNodes());
        verify(service).applyClusterSettings(eq("restored"), settings.capture());
        assertEquals(2, settings.getValue().numberOfNodes());
    }

    @Test
    void aShapeAwsRefusesIsRefusedBeforeACluster() {
        // Catches: a cluster created and then deleted again for a type and count that AWS does not accept.
        RedshiftService service = service();

        AwsException error = assertThrows(AwsException.class, () -> provisioner(service)
                .provision(cluster("Warehouse"), json(template("""
                        "ClusterType":"single-node","NumberOfNodes":2""")), ctx(null)));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals("Number of nodes must be 1 or not be supplied for cluster type single-node.", error.getMessage());
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    @Test
    void aNodeCountThatIsNotANumberIsRefusedBeforeACluster() {
        // Catches: a NumberFormatException escaping as an internal error, with a cluster already created.
        RedshiftService service = service();

        AwsException error = assertThrows(AwsException.class, () -> provisioner(service)
                .provision(cluster("Warehouse"), json(template("""
                        "NumberOfNodes":"many\"""")), ctx(null)));

        assertEquals("ValidationException", error.getErrorCode());
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    @Test
    void anUpdateThatChangesTheNodeCountStoresTheNewCount() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setNumberOfNodes(3);
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), eq(4), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "ClusterType":"multi-node","NumberOfNodes":4""")), ctx("warehouse"));

        // Catches: an update that changes the count while the cluster keeps reporting the old one.
        verify(service).modifyCluster(eq("warehouse"), eq("ra3.large"), eq(4), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull());
        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        assertEquals(4, captor.getValue().numberOfNodes());
    }

    @Test
    void aClusterVersionIsAppliedToTheCreatedCluster() {
        RedshiftService service = serviceWithCluster();
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(availableCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "ClusterVersion":"1.0\"""")), ctx(null));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        // Catches: a ClusterVersion the template gives that is dropped on the way to the service.
        assertEquals("1.0", captor.getValue().clusterVersion());
    }

    @Test
    void anUpdateThatChangesTheClusterVersionStoresTheNewVersion() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "ClusterVersion":"1.1\"""")), ctx("warehouse"));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        // Catches: an update that changes the version while the cluster keeps reporting the old one.
        assertEquals("1.1", captor.getValue().clusterVersion());
    }

    @Test
    void anUpdateThatLeavesOutTheClusterVersionChangesNothing() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setClusterVersion("1.1");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));

        // Catches: a template without the property moving the cluster to a version the page names no default for.
        verify(service, never()).applyClusterSettings(any(), any());
    }

    /** The cluster an update finds, reached by the one modification every update of it makes. */
    private Cluster storedClusterOfAnUpdate(RedshiftService service) {
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(stored);
        return stored;
    }

    private static String action(String operation) {
        return "\"ResourceAction\":\"" + operation + "\"";
    }

    private static final String A_TAG = "\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]";

    /**
     * An update of {@code warehouse} from the template that gave {@code before} to the one that gives {@code after},
     * which also changes the node type, so that there is something to modify.
     */
    private void update(RedshiftService service, String before, String after) {
        updateFrom(service, template(before).replace("ra3.large", "ra3.xlplus"), after);
    }

    private void updateFrom(RedshiftService service, String before, String after) {
        provisioner(service).provision(cluster("Warehouse"), json(template(after)),
                new ProvisionContext(engine(), "us-east-1", "000000000000", "test-stack", "warehouse", event -> { },
                        json(before)));
    }

    private static void verifyUpdated(RedshiftService service) {
        verify(service).modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static void verifyNoPauseOrResume(RedshiftService service) {
        verify(service, never()).pauseCluster(anyString());
        verify(service, never()).resumeCluster(anyString());
    }

    @Test
    void anUpdateThatChangesTheActionToPauseClusterPausesOnceTheRestIsInPlace() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);
        when(service.pauseCluster("warehouse")).thenReturn(availableCluster("warehouse"));

        update(service, "", action("pause-cluster"));

        // Catches: a ResourceAction that is read and dropped, or a pause that comes before the modification a
        // paused cluster would refuse.
        InOrder order = inOrder(service);
        order.verify(service).modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        order.verify(service).pauseCluster("warehouse");
        verify(service, never()).resumeCluster(anyString());
    }

    // Catches: settings changed outside the stack put back by an update that only pauses the cluster.
    @Test
    void anUpdateThatChangesTheActionAloneModifiesNothing() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);
        when(service.pauseCluster("warehouse")).thenReturn(availableCluster("warehouse"));

        updateFrom(service, template(""), action("pause-cluster"));

        verify(service).pauseCluster("warehouse");
        verify(service, never()).modifyCluster(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(service, never()).applyClusterSettings(any(), any());
    }

    @Test
    void anUpdateThatKeepsPauseClusterDoesNotPauseAgain() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        update(service, action("pause-cluster"), action("pause-cluster") + "," + A_TAG);

        // Catches: a cluster resumed meanwhile paused again by an update that changes something else, as the
        // template that said pause-cluster before says it still.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void anUpdateThatChangesPauseClusterToResumeClusterResumesBeforeTheRest() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        update(service, action("pause-cluster"), action("resume-cluster"));

        // Catches: a resume that comes after the modification, which a paused cluster refuses.
        InOrder order = inOrder(service);
        order.verify(service).resumeCluster("warehouse");
        order.verify(service).modifyCluster(eq("warehouse"), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(service, never()).pauseCluster(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "failover-primary-compute", "resume-cluster"})
    void anUpdateResumesNothingUnlessThePreviousTemplateSaidPauseCluster(String previous) {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        update(service, previous.isEmpty() ? "" : action(previous), action("resume-cluster") + "," + A_TAG);

        // Catches: a resume-cluster left in the template, or given where no pause-cluster went before, resuming a
        // cluster that runs and failing the update of it, or the one that rolls it back.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void aCreateThatGivesAResourceActionCarriesNoneOut() {
        RedshiftService service = serviceWithCluster();

        provisioner(service).provision(cluster("Warehouse"), json(template(action("pause-cluster"))), ctx(null));

        // Catches: a new cluster paused or resumed at once, which the create handler's calls do not include.
        verifyNoPauseOrResume(service);
    }

    @Test
    void anUpdateWithoutAResourceActionPausesAndResumesNothing() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        update(service, action("pause-cluster"), "");

        // Catches: a template that drops the property read as a request for the step it last named.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void anUpdateThatNamesAnOperationOutsideTheThreeCarriesNoneOut() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        update(service, "", action("reboot-cluster"));

        // Catches: a value the update handler of AWS passes over refused here, or taken for one of the three.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void aFailoverOfAClusterWhoseTemplateIsNotMultiAzIsSkippedAsAwsSkipsIt() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        assertDoesNotThrow(() -> update(service, "", action("failover-primary-compute")));

        // Catches: a failover that fails an update or pauses the cluster where AWS's handler goes on.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void aFailoverOfAMultiAzClusterChangesNothing() {
        RedshiftService service = service();
        Cluster stored = storedClusterOfAnUpdate(service);
        stored.setMultiAZ(true);

        assertDoesNotThrow(() -> update(service, "\"MultiAZ\":true",
                action("failover-primary-compute") + ",\"MultiAZ\":true"));

        // Catches: a failover that pauses or resumes the cluster, or fails where Floci has no second compute.
        verifyUpdated(service);
        verifyNoPauseOrResume(service);
    }

    @Test
    void aPauseTheServiceRefusesFailsTheUpdateAndKeepsTheCluster() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);
        when(service.pauseCluster("warehouse")).thenThrow(new AwsException("InvalidClusterState",
                "Cluster warehouse must be available for this operation", 400));

        AwsException failure = assertThrows(AwsException.class, () -> update(service, "", action("pause-cluster")));

        // Catches: a refusal of the pause swallowed so the stack reports a cluster that was not paused, or one that
        // takes the cluster an update keeps down with it.
        assertEquals("InvalidClusterState", failure.getErrorCode());
        verify(service, never()).deleteCluster(anyString());
    }

    @Test
    void aShorterRetentionComesAfterTheTagsAndBeforeThePause() {
        RedshiftService service = service();
        Cluster stored = storedClusterOfAnUpdate(service);
        stored.setAutomatedSnapshotRetentionPeriod(30);
        stored.setSnapshotCopyDestinationRegion("us-west-2");
        stored.setSnapshotCopyRetentionPeriod(30);
        when(service.modifySnapshotCopyRetentionPeriod("warehouse", 7, false)).thenReturn(stored);
        when(service.modifyCluster("warehouse", null, null, null, null, null, null, 7, null)).thenReturn(stored);
        when(service.pauseCluster("warehouse")).thenReturn(stored);
        String copies = ",\"DestinationRegion\":\"us-west-2\",\"SnapshotCopyRetentionPeriod\":";

        updateFrom(service, template("\"AutomatedSnapshotRetentionPeriod\":30" + copies + "30"),
                "\"AutomatedSnapshotRetentionPeriod\":7" + copies + "7," + A_TAG + "," + action("pause-cluster"));

        // Catches: snapshots removed before the tags, which can be refused, or a period that a paused cluster refuses.
        InOrder order = inOrder(service);
        order.verify(service).createTags(ARN_PREFIX + "cluster:warehouse", Map.of("env", "prod"));
        order.verify(service).modifySnapshotCopyRetentionPeriod("warehouse", 7, false);
        order.verify(service).modifyCluster("warehouse", null, null, null, null, null, null, 7, null);
        order.verify(service).pauseCluster("warehouse");
    }

    @Test
    void aRollbackIsNotRefusedForTheRetentionItPutsBack() {
        RedshiftService service = service();
        Cluster stored = storedClusterOfAnUpdate(service);
        stored.setAutomatedSnapshotRetentionPeriod(7);
        stored.setNodeType("ra3.large");
        when(service.modifyCluster("warehouse", null, null, null, null, null, null, 0, null)).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"),
                json(template("\"AutomatedSnapshotRetentionPeriod\":0")), replayOver(template("")));

        // Catches: a check of the form that comes before the service's own and spares no former value.
        verify(service).modifyCluster("warehouse", null, null, null, null, null, null, 0, null);
    }

    /** A rollback's provision, over the template of the update that failed. */
    private ProvisionContext replayOver(String attempted) {
        return new ProvisionContext(engine(), "us-east-1", "000000000000", "test-stack", "warehouse", event -> { },
                json(attempted), null, null, null, null, null,
                new CfnPassedRoles(CfnResourceAccesses.unchecked(), true), null);
    }

    @Test
    void aRollbackThatPutsTheOldPropertiesBackCarriesNoStepOut() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        provisioner(service).provision(cluster("Warehouse"), json(template(action("pause-cluster"))),
                replayOver(template(action("resume-cluster"))));

        // Catches: the undo of an update that resumed a cluster pausing it again, a step whose ask a replay skips.
        verifyNoPauseOrResume(service);
    }

    /** An update of {@code warehouse} by a caller whose policy allows {@code actions} on {@code resource} alone. */
    private StackResource updateAs(RedshiftService service, String before, String after, String resource,
                                   String... actions) {
        String policy = """
                {"Statement": {"Effect": "Allow", "Resource": "%s", "Action": [%s]}}""".formatted(resource,
                Stream.concat(Stream.of("redshift:ModifyCluster", "redshift:CreateTags", "redshift:DeleteTags"),
                        Stream.of(actions)).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(provisioner(service))), mock(CfnDynamicReferences.class),
                null, CfnResourceAccesses.enforcing(policy));
        return dispatcher.provision("W", "AWS::Redshift::Cluster", json(template(after)),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value),
                "us-east-1", "000000000000", "test-stack", "warehouse", Map.of(), event -> { },
                json(template(before)), null, null, null, null, null, null);
    }

    private static final String WAREHOUSE_ARN = ARN_PREFIX + "cluster:warehouse";

    private static final List<String> THE_THREE = List.of("redshift:PauseCluster", "redshift:ResumeCluster",
            "redshift:FailoverPrimaryCompute");

    /**
     * The update to {@code after} needs {@code needed} of the cluster, whichever of the other two the caller has.
     * The dispatcher names the outcome of an update CREATE_*, as the stack alone renames it.
     */
    private void assertTheStepNeeds(String needed, String before, String after, Consumer<RedshiftService> carried) {
        RedshiftService service = service();
        Cluster stored = storedClusterOfAnUpdate(service);
        stored.setMultiAZ(before.contains("MultiAZ"));
        when(service.pauseCluster("warehouse")).thenReturn(stored);
        String[] others = THE_THREE.stream().filter(action -> !action.equals(needed)).toArray(String[]::new);

        StackResource refused = updateAs(service, before, after, WAREHOUSE_ARN, others);

        // Catches: a role that may only do the other two steps taking this one: the table's row for the property
        // takes any of the three, so only the step's own ask tells them apart.
        assertEquals("CREATE_FAILED", refused.getStatus(), refused.getStatusReason());
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getStatusReason().contains(needed), refused.getStatusReason());
        verify(service, never()).modifyCluster(anyString(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verifyNoPauseOrResume(service);

        StackResource onAnotherCluster = updateAs(service, before, after, ARN_PREFIX + "cluster:other",
                THE_THREE.toArray(String[]::new));
        assertEquals("CREATE_FAILED", onAnotherCluster.getStatus(), onAnotherCluster.getStatusReason());
        verifyNoPauseOrResume(service);

        StackResource allowed = updateAs(service, before, after, WAREHOUSE_ARN, needed);
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        carried.accept(service);
    }

    @Test
    void aPauseNeedsThePauseOfTheClusterAndNoOtherStepsRight() {
        assertTheStepNeeds("redshift:PauseCluster", "", action("pause-cluster"),
                service -> verify(service).pauseCluster("warehouse"));
    }

    @Test
    void aResumeNeedsTheResumeOfTheClusterAndNoOtherStepsRight() {
        assertTheStepNeeds("redshift:ResumeCluster", action("pause-cluster"), action("resume-cluster"),
                service -> verify(service).resumeCluster("warehouse"));
    }

    @Test
    void aFailoverNeedsTheFailoverOfTheClusterAndNoOtherStepsRight() {
        assertTheStepNeeds("redshift:FailoverPrimaryCompute", "\"MultiAZ\":true",
                action("failover-primary-compute") + ",\"MultiAZ\":true",
                RedshiftClusterCfnProvisionerTest::verifyNoPauseOrResume);
    }

    @Test
    void aCallerWithNoRightToTheStepOfAnUnchangedValueIsNotAskedForIt() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        StackResource updated = updateAs(service, action("pause-cluster"), action("pause-cluster") + "," + A_TAG,
                WAREHOUSE_ARN, "redshift:ResumeCluster");

        // Catches: an unchanged pause-cluster asked for, and refusing the caller who changes a tag alone.
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        verifyNoPauseOrResume(service);
    }

    @Test
    void aSkippedFailoverAsksForNothing() {
        RedshiftService service = service();
        storedClusterOfAnUpdate(service);

        StackResource updated = updateAs(service, "", action("failover-primary-compute"), WAREHOUSE_ARN,
                "redshift:PauseCluster");

        // Catches: a step AWS's handler skips being asked for, and refused, though nothing is done.
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        verifyNoPauseOrResume(service);
    }

    @Test
    void anUpdateThatDropsTheMaintenanceTrackMovesAClusterOffCurrentBackToIt() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setMaintenanceTrackName("trailing");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        // Catches: a track an earlier template gave the cluster that stays after the template drops it.
        assertEquals("current", captor.getValue().maintenanceTrackName());
    }

    @Test
    void anUpdateThatLeavesOutTheMaintenanceTrackOfAClusterOnCurrentChangesNothing() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));

        // Catches: a settings call made for a track the cluster is already on.
        verify(service, never()).applyClusterSettings(any(), any());
    }

    @Test
    void aKmsKeyOnAnUnencryptedClusterIsRefusedBeforeACluster() {
        // Catches: KmsKeyId with Encrypted false accepted, as AWS does not.
        RedshiftService service = service();

        AwsException error = assertThrows(AwsException.class, () -> provisioner(service)
                .provision(cluster("Warehouse"), json(template("""
                        "Encrypted":false,"KmsKeyId":"alias/data\"""")), ctx(null)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        verify(service, never()).createCluster(any(), any(), any(), any(), any(), anyList());
    }

    /** An update that drops AllowVersionUpgrade or EnhancedVpcRouting returns each to its page default. */
    @Test
    void anUpdateThatDropsSettingsReturnsThemToTheirDefaults() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setAllowVersionUpgrade(false);
        stored.setEnhancedVpcRouting(true);
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.applyClusterSettings(eq("warehouse"), any())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));

        ArgumentCaptor<RedshiftClusterSettings> captor = ArgumentCaptor.forClass(RedshiftClusterSettings.class);
        verify(service).applyClusterSettings(eq("warehouse"), captor.capture());
        // Catches: a setting that stays at the value an earlier template gave it.
        assertEquals(Boolean.TRUE, captor.getValue().allowVersionUpgrade());
        assertEquals(Boolean.FALSE, captor.getValue().enhancedVpcRouting());
        assertNull(captor.getValue().encrypted());
    }

    @Test
    void iamRolesAreDiffedAgainstTheClustersRoles() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setIamRoleArns(List.of("arn:aws:iam::000000000000:role/a", "arn:aws:iam::000000000000:role/b"));
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.modifyClusterIamRoles(eq("warehouse"), anyList(), anyList())).thenReturn(stored);

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "IamRoles":["arn:aws:iam::000000000000:role/b","arn:aws:iam::000000000000:role/c"]""")),
                ctx("warehouse"));

        // Catches: a role added twice, or one that the template dropped left on the cluster.
        verify(service).modifyClusterIamRoles("warehouse", List.of("arn:aws:iam::000000000000:role/c"),
                List.of("arn:aws:iam::000000000000:role/a"));
    }

    @Test
    void anEmptyIamRolesListRemovesEveryRoleAndAMissingOneLeavesThemAlone() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        stored.setIamRoleArns(List.of("arn:aws:iam::000000000000:role/a"));
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.modifyClusterIamRoles(eq("warehouse"), anyList(), anyList())).thenReturn(stored);
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);

        provisioner.provision(cluster("Warehouse"), json(template("")), ctx("warehouse"));
        verify(service, never()).modifyClusterIamRoles(anyString(), anyList(), anyList());

        provisioner.provision(cluster("Warehouse"), json(template("\"IamRoles\":[]")), ctx("warehouse"));
        // Catches: an empty list that is read as "not given" and keeps the roles.
        verify(service).modifyClusterIamRoles("warehouse", List.of(), List.of("arn:aws:iam::000000000000:role/a"));
    }

    @Test
    void auditLoggingIsEnabledAsTheTemplateDescribesAndLeftAloneWhenItMatches() {
        RedshiftService service = serviceWithCluster();
        Cluster logging = availableCluster("warehouse");
        logging.setLoggingEnabled(true);
        logging.setLoggingBucketName("audit");
        logging.setLoggingS3KeyPrefix("redshift/");
        logging.setLoggingDestinationType("s3");
        logging.setLoggingExports(List.of());
        when(service.enableLogging("warehouse", "audit", "redshift/", null, List.of())).thenReturn(logging);
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        String properties = """
                "LoggingProperties":{"BucketName":"audit","S3KeyPrefix":"redshift/"}""";

        provisioner.provision(cluster("Warehouse"), json(template(properties)), ctx(null));
        verify(service).enableLogging("warehouse", "audit", "redshift/", null, List.of());

        when(service.describeClusters("warehouse")).thenReturn(List.of(logging));
        logging.setMasterUsername("admin");
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(logging);
        provisioner.provision(cluster("Warehouse"), json(template(properties)), ctx("warehouse"));

        // Catches: an unchanged update that enables logging again and bumps the delivery generation.
        verify(service).enableLogging("warehouse", "audit", "redshift/", null, List.of());
    }

    @Test
    void snapshotCopyIsEnabledRetargetedAndRetentionModified() {
        RedshiftService service = serviceWithCluster();
        Cluster copying = availableCluster("warehouse");
        copying.setMasterUsername("admin");
        copying.setSnapshotCopyDestinationRegion("us-west-2");
        copying.setSnapshotCopyRetentionPeriod(7);
        copying.setSnapshotCopyManualRetentionPeriod(-1);
        when(service.enableSnapshotCopy("warehouse", "us-west-2", 7, null, null)).thenReturn(copying);
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);

        provisioner.provision(cluster("Warehouse"), json(template("""
                "DestinationRegion":"us-west-2","SnapshotCopyRetentionPeriod":7""")), ctx(null));
        verify(service).enableSnapshotCopy("warehouse", "us-west-2", 7, null, null);

        when(service.describeClusters("warehouse")).thenReturn(List.of(copying));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(copying);
        when(service.modifySnapshotCopyRetentionPeriod("warehouse", 21, false)).thenReturn(copying);
        provisioner.provision(cluster("Warehouse"), json(template("""
                "DestinationRegion":"us-west-2","SnapshotCopyRetentionPeriod":21""")), ctx("warehouse"));
        // Catches: a changed retention that disables and enables the copy, or is not applied at all.
        verify(service).modifySnapshotCopyRetentionPeriod("warehouse", 21, false);

        Cluster disabled = availableCluster("warehouse");
        when(service.disableSnapshotCopy("warehouse")).thenReturn(disabled);
        when(service.enableSnapshotCopy("warehouse", "eu-west-1", 7, null, null)).thenReturn(copying);
        provisioner.provision(cluster("Warehouse"), json(template("""
                "DestinationRegion":"eu-west-1","SnapshotCopyRetentionPeriod":7""")), ctx("warehouse"));
        // Catches: a new destination Region that is enabled over the old copy, which the service refuses.
        verify(service).disableSnapshotCopy("warehouse");
        verify(service).enableSnapshotCopy("warehouse", "eu-west-1", 7, null, null);
    }

    @Test
    void snapshotCopyManualAppliesTheRetentionToManualSnapshots() {
        RedshiftService service = serviceWithCluster();
        when(service.enableSnapshotCopy("warehouse", "us-west-2", null, 30, "grant"))
                .thenReturn(availableCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "DestinationRegion":"us-west-2","SnapshotCopyRetentionPeriod":30,"SnapshotCopyManual":true,
                "SnapshotCopyGrantName":"grant\"""")), ctx(null));

        // Catches: SnapshotCopyManual ignored so the retention lands on automated snapshots.
        verify(service).enableSnapshotCopy("warehouse", "us-west-2", null, 30, "grant");
    }

    @Test
    void manualSnapshotRetentionPeriodIsTheCopiesManualRetention() {
        RedshiftService service = serviceWithCluster();
        when(service.enableSnapshotCopy("warehouse", "us-west-2", null, 90, null))
                .thenReturn(availableCluster("warehouse"));

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "DestinationRegion":"us-west-2","ManualSnapshotRetentionPeriod":90""")), ctx(null));

        // Catches: ManualSnapshotRetentionPeriod read as a cluster default instead of the copy's manual retention.
        verify(service).enableSnapshotCopy("warehouse", "us-west-2", null, 90, null);
    }

    @Test
    void snapshotCopySettingsWithoutADestinationDoNotEnableACopy() {
        RedshiftService service = serviceWithCluster();

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "SnapshotCopyRetentionPeriod":7""")), ctx(null));

        // Catches: a retention with no destination enabling a copy to a Region that was never named.
        verify(service, never()).enableSnapshotCopy(any(), any(), any(), any(), any());
    }

    @Test
    void namespaceResourcePolicyIsAttachedToTheCluster() {
        RedshiftService service = serviceWithCluster();

        provisioner(service).provision(cluster("Warehouse"), json(template("""
                "NamespaceResourcePolicy":{"Version":"2012-10-17","Statement":[]}""")), ctx(null));

        ArgumentCaptor<String> document = ArgumentCaptor.forClass(String.class);
        verify(resourcePolicies).put(eq(ARN_PREFIX + "cluster:warehouse"), document.capture());
        // Catches: the policy handed over as a quoted string, or attached to a name instead of the ARN.
        assertEquals("2012-10-17", json(document.getValue()).path("Version").asString());
    }

    @Test
    void aTemplateWithoutAResourcePolicyLeavesTheClustersPolicyAlone() {
        RedshiftService service = serviceWithCluster();

        provisioner(service).provision(cluster("Warehouse"), json(template("")), ctx(null));

        verifyNoInteractions(resourcePolicies);
    }

    @Test
    void ownerAccountAndSnapshotClusterIdentifierReachTheRestore() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot("restored", "backup", "source", "123456789012", "ra3.large", null,
                false, null, "us-east-1", null)).thenReturn(availableCluster("restored"));
        StackResource resource = cluster("Warehouse");

        provisioner(service).provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "SnapshotClusterIdentifier":"source","OwnerAccount":"123456789012"}"""), ctx(null));

        // Catches: a snapshot of another account or cluster resolved in this account's snapshots by name alone.
        verify(service).restoreFromClusterSnapshot("restored", "backup", "source", "123456789012", "ra3.large",
                null, false, null, "us-east-1", null);
        assertEquals("123456789012/source", resource.getAttributes().get("__FlociUsesRedshiftSnapshotSource"));
    }

    @Test
    void aChangedSnapshotSourceReplacesTheCluster() {
        RedshiftService service = service();
        when(service.restoreFromClusterSnapshot(anyString(), anyString(), any(), any(), anyString(), any(),
                eq(false), any(), anyString(), any()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        when(service.modifyCluster(anyString(), eq("ra3.large"), isNull(), isNull(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull()))
                .thenAnswer(invocation -> availableCluster(invocation.getArgument(0)));
        RedshiftClusterCfnProvisioner provisioner = provisioner(service);
        StackResource resource = cluster("Warehouse");
        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "SnapshotClusterIdentifier":"source"}"""), ctx(null));

        provisioner.provision(resource, json("""
                {"ClusterIdentifier":"restored","SnapshotIdentifier":"backup","NodeType":"ra3.large",
                 "SnapshotClusterIdentifier":"other"}"""), ctx("restored"));

        // Catches: a snapshot of the same name taken from another cluster treated as the snapshot already restored.
        assertNotEquals("restored", resource.getPhysicalId());
        assertEquals("restored", provisioner.updateCleanupPhysicalId(resource));
    }

    @Test
    void aFreshClusterGoesWhenASettingCannotBeApplied() {
        RedshiftService service = serviceWithCluster();
        when(service.applyClusterSettings(eq("warehouse"), any()))
                .thenThrow(new AwsException("InternalFailure", "storage failed", 500));

        assertThrows(AwsException.class, () -> provisioner(service).provision(cluster("Warehouse"),
                json(template("\"EnhancedVpcRouting\":true")), ctx(null)));

        // Catches: a cluster left behind, unnamed by the stack, when a setting fails on create.
        verify(service).deleteCreated(any());
    }

    @Test
    void anExistingClusterStaysWhenASettingCannotBeApplied() {
        RedshiftService service = service();
        Cluster stored = availableCluster("warehouse");
        stored.setMasterUsername("admin");
        when(service.describeClusters("warehouse")).thenReturn(List.of(stored));
        when(service.modifyCluster(eq("warehouse"), eq("ra3.large"), isNull(), any(), isNull(), anyList(),
                isNull(), isNull(), isNull(), isNull())).thenReturn(stored);
        when(service.applyClusterSettings(eq("warehouse"), any()))
                .thenThrow(new AwsException("InternalFailure", "storage failed", 500));

        assertThrows(AwsException.class, () -> provisioner(service).provision(cluster("Warehouse"),
                json(template("\"EnhancedVpcRouting\":true")), ctx("warehouse")));

        // Catches: a failed update deleting the cluster the stack already has.
        verify(service, never()).deleteCluster(anyString());
    }
}
