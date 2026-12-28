package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Operation;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Cloud Map namespace types and {@code AWS::ServiceDiscovery::Service} in isolation: the ids
 * back Ref and Fn::GetAtt, a textual TTL reaches the service as a number, an unchanged createOnly
 * set updates in place, a changed one replaces, a rolled back replacement puts the createOnly record
 * back, a rolled back in-place update puts the prior description, DnsConfig, health check and tags
 * back from its snapshot, a committed update drops that snapshot, and delete tolerates only the
 * not-found codes.
 */
class CloudMapCfnProvisionerTest {

    private static final String PRIVATE_DNS_NAMESPACE = "AWS::ServiceDiscovery::PrivateDnsNamespace";
    private static final String PUBLIC_DNS_NAMESPACE = "AWS::ServiceDiscovery::PublicDnsNamespace";
    private static final String HTTP_NAMESPACE = "AWS::ServiceDiscovery::HttpNamespace";
    private static final String SERVICE = "AWS::ServiceDiscovery::Service";
    private static final String SNAPSHOT_ATTR = "__FlociCloudMapUpdateSnapshot";
    private static final String NS_ARN = "arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1";
    private static final String SRV_ARN = "arn:aws:servicediscovery:us-east-1:000000000000:service/srv-1";
    private static final String SRV2_ARN = "arn:aws:servicediscovery:us-east-1:000000000000:service/srv-2";

    private final CloudMapService cloudMap = mock(CloudMapService.class);
    private final CloudMapCfnProvisioner provisioner = new CloudMapCfnProvisioner(cloudMap);

    @Test
    void namespaceCreatePublishesIdArnAndHostedZoneId() throws Exception {
        stubNamespaceCreate();
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");

        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d1",
                 "Tags": [{"Key": "k1", "Value": "v1"}]}"""), ctx(null));

        verify(cloudMap).createPrivateDnsNamespace("svc.internal", "vpc-1", null, "d1",
                Map.of("k1", "v1"), "us-east-1", null);
        assertEquals("ns-1", r.getPhysicalId());
        assertEquals("ns-1", r.getAttributes().get("Id"));
        assertEquals(NS_ARN, r.getAttributes().get("Arn"));
        assertEquals("Z0123456789ABC", r.getAttributes().get("HostedZoneId"));
    }

    @Test
    void httpNamespaceCreatePublishesIdAndArn() throws Exception {
        Operation op = stubNamespace(null);
        when(cloudMap.createHttpNamespace(any(), any(), any(), any(), any())).thenReturn(op);
        StackResource r = resource(HTTP_NAMESPACE, "Http");

        provisioner.provision(r, props("""
                {"Name": "svc-http", "Description": "d1"}"""), ctx(null));

        verify(cloudMap).createHttpNamespace("svc-http", null, "d1", Map.of(), "us-east-1");
        assertEquals("ns-1", r.getPhysicalId());
        assertEquals("ns-1", r.getAttributes().get("Id"));
        assertEquals(NS_ARN, r.getAttributes().get("Arn"));
        assertFalse(r.getAttributes().containsKey("HostedZoneId"));
    }

    @Test
    void publicDnsNamespaceCreatePublishesIdArnAndHostedZoneId() throws Exception {
        Operation op = stubNamespace("Z0123456789ABC");
        when(cloudMap.createPublicDnsNamespace(any(), any(), any(), any(), any(), any())).thenReturn(op);
        StackResource r = resource(PUBLIC_DNS_NAMESPACE, "Pub");

        provisioner.provision(r, props("""
                {"Name": "example.com"}"""), ctx(null));

        verify(cloudMap).createPublicDnsNamespace("example.com", null, null, Map.of(), "us-east-1", null);
        assertEquals("ns-1", r.getPhysicalId());
        assertEquals("ns-1", r.getAttributes().get("Id"));
        assertEquals(NS_ARN, r.getAttributes().get("Arn"));
        assertEquals("Z0123456789ABC", r.getAttributes().get("HostedZoneId"));
    }

    @Test
    void serviceCreatePassesATextualTtlAsANumber() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "svc",
                 "DnsConfig": {"NamespaceId": "ns-1", "RoutingPolicy": "MULTIVALUE",
                               "DnsRecords": [{"Type": "A", "TTL": "60"}]},
                 "HealthCheckCustomConfig": {"FailureThreshold": "1"}}"""), ctx(null));

        ArgumentCaptor<String> dnsConfig = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> customConfig = ArgumentCaptor.forClass(String.class);
        verify(cloudMap).createService(any(), any(), any(), any(), dnsConfig.capture(), any(),
                customConfig.capture(), any(), any(), any());
        assertEquals("{\"NamespaceId\":\"ns-1\",\"RoutingPolicy\":\"MULTIVALUE\","
                + "\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}", dnsConfig.getValue());
        assertEquals("{\"FailureThreshold\":1}", customConfig.getValue());
        assertEquals("srv-1", r.getPhysicalId());
        assertEquals("srv-1", r.getAttributes().get("Id"));
        assertEquals(SRV_ARN, r.getAttributes().get("Arn"));
        assertEquals("main", r.getAttributes().get("Name"));
    }

    @Test
    void serviceWithoutNameGetsALogicalIdBasedName() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "SvcNoName");

        provisioner.provision(r, props("""
                {"DnsConfig": {"NamespaceId": "ns-1", "DnsRecords": [{"Type": "A", "TTL": 30}]}}"""), ctx(null));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> namespaceId = ArgumentCaptor.forClass(String.class);
        verify(cloudMap).createService(name.capture(), namespaceId.capture(), any(), any(), any(), any(),
                any(), any(), any(), any());
        assertThat(name.getValue(), matchesPattern("SvcNoName-[0-9a-f]{12}"));
        assertEquals("ns-1", namespaceId.getValue());
        assertEquals(name.getValue(), r.getAttributes().get("Name"));
    }

    @Test
    void namespaceUpdateWithUnchangedNameAndVpcUpdatesInPlace() throws Exception {
        stubNamespaceCreate();
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");
        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d1",
                 "Tags": [{"Key": "k1", "Value": "v1"}]}"""), ctx(null));
        Map<String, String> stored = new LinkedHashMap<>();
        stored.put("k1", "v1");
        stored.put("stale", "x");
        when(cloudMap.listTagsForResource(NS_ARN, "us-east-1")).thenReturn(stored);

        TagFixtures.gave(r, "stale");
        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d2",
                 "Tags": [{"Key": "k1", "Value": "v2"}]}"""), ctx("ns-1"));

        verify(cloudMap, times(1)).createPrivateDnsNamespace(any(), any(), any(), any(), any(), any(), any());
        verify(cloudMap).updateNamespace("ns-1", "d2", null, "us-east-1");
        verify(cloudMap).untagResource(NS_ARN, List.of("stale"), "us-east-1");
        verify(cloudMap).tagResource(NS_ARN, Map.of("k1", "v2"), "us-east-1");
        assertEquals("ns-1", r.getPhysicalId());
        assertEquals("ns-1", r.getAttributes().get("Id"));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void serviceUpdateWithUnchangedCreateOnlyPropertiesUpdatesInPlace() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "d1",
                 "DnsConfig": {"DnsRecords": [{"Type": "A", "TTL": 60}]}}"""), ctx(null));

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "d2",
                 "DnsConfig": {"DnsRecords": [{"Type": "A", "TTL": "120"}]},
                 "HealthCheckConfig": {"Type": "HTTP", "FailureThreshold": "1"}}"""),
                ctx("srv-1"));

        verify(cloudMap, times(1)).createService(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(cloudMap).updateService("srv-1", "d2", "{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":120}]}",
                "{\"Type\":\"HTTP\",\"FailureThreshold\":1}", "us-east-1");
        verify(cloudMap, never()).tagResource(any(), any(), any());
        assertEquals("srv-1", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void serviceUpdateWithAChangedNameReplacesTheService() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        stubServiceCreate("srv-2", SRV2_ARN);

        r = ProvisionContexts.provisionUpdate(provisioner, r, props("""
                {"Name": "main2", "NamespaceId": "ns-1"}"""), ctx("srv-1"));

        verify(cloudMap, times(2)).createService(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(cloudMap, never()).updateService(anyString(), any(), any(), any(), anyString());
        assertEquals("srv-2", r.getPhysicalId());
        assertEquals("main2", r.getAttributes().get("Name"));
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("srv-1", provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void rolledBackReplacementRestoresTheCreateOnlyRecordSoARetryReplacesAgain() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        String createdRecord = r.getAttributes().get("__FlociCreateOnly");
        stubServiceCreate("srv-2", SRV2_ARN);
        r = ProvisionContexts.provisionUpdate(provisioner, r, props("""
                {"Name": "main2", "NamespaceId": "ns-1"}"""), ctx("srv-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(cloudMap).deleteService("srv-2", "us-east-1");
        assertEquals("srv-1", r.getPhysicalId());
        assertEquals(createdRecord, r.getAttributes().get("__FlociCreateOnly"));
        assertFalse(r.getAttributes().containsKey("__FlociCreateOnlyPrior"));

        r = ProvisionContexts.provisionUpdate(provisioner, r, props("""
                {"Name": "main2", "NamespaceId": "ns-1"}"""), ctx("srv-1"));

        verify(cloudMap, times(2)).createService(eq("main2"), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(cloudMap, never()).updateService(anyString(), any(), any(), any(), anyString());
        assertEquals("srv-2", r.getPhysicalId());
    }

    @Test
    void serviceInPlaceUpdateRollsBackToTheSnapshot() throws Exception {
        Service stored = stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        stored.setDescription("d1");
        stored.setDnsConfig("{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}");
        stored.setHealthCheckConfig("{\"Type\":\"HTTP\",\"ResourcePath\":\"/\",\"FailureThreshold\":1}");
        stored.setTags(new HashMap<>(Map.of("k1", "v1")));
        when(cloudMap.listTagsForResource(SRV_ARN, "us-east-1")).thenReturn(Map.of("k1", "v1"), Map.of("k1", "v2"));

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "d2",
                 "DnsConfig": {"DnsRecords": [{"Type": "A", "TTL": "120"}]},
                 "HealthCheckConfig": {"Type": "HTTP", "ResourcePath": "/health", "FailureThreshold": 2},
                 "Tags": [{"Key": "k1", "Value": "v2"}]}"""), ctx("srv-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(cloudMap).updateService("srv-1", "d1", "{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}",
                "{\"Type\":\"HTTP\",\"ResourcePath\":\"/\",\"FailureThreshold\":1}", "us-east-1");
        verify(cloudMap).tagResource(SRV_ARN, Map.of("k1", "v1"), "us-east-1");
        assertFalse(r.getAttributes().containsKey(SNAPSHOT_ATTR));
        assertEquals("srv-1", r.getPhysicalId());
    }

    @Test
    void serviceCreateWritesTheDeclaredServiceAttributesAsText() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "ServiceAttributes": {"a": "1", "b": 2}}"""), ctx(null));

        verify(cloudMap).updateServiceAttributes("srv-1", Map.of("a", "1", "b", "2"), "us-east-1");
        assertEquals("srv-1", r.getPhysicalId());
    }

    @Test
    void serviceCreateWithoutServiceAttributesWritesNone() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);

        provisioner.provision(resource(SERVICE, "Svc"), props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));

        verify(cloudMap, never()).updateServiceAttributes(anyString(), any(), any());
    }

    @Test
    void serviceCreateDeletesTheServiceWhenItsAttributesAreRefused() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        doThrow(new AwsException("ServiceAttributesLimitExceededException", "too many", 400))
                .when(cloudMap).updateServiceAttributes(anyString(), any(), any());
        StackResource r = resource(SERVICE, "Svc");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "ServiceAttributes": {"a": "1"}}"""), ctx(null)));

        assertEquals("ServiceAttributesLimitExceededException", failure.getErrorCode());
        verify(cloudMap).deleteService("srv-1", "us-east-1");
    }

    @Test
    void serviceInPlaceUpdateReplacesTheServiceAttributes() throws Exception {
        Service stored = stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "ServiceAttributes": {"kept": "1", "dropped": "x"}}"""),
                ctx(null));
        stored.setRegion("us-east-1");
        stored.setAttributes(new LinkedHashMap<>(Map.of("kept", "1", "dropped", "x")));

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "ServiceAttributes": {"kept": "1", "added": "y"}}"""),
                ctx("srv-1"));

        verify(cloudMap).deleteServiceAttributes("srv-1", List.of("dropped"), "us-east-1");
        verify(cloudMap).updateServiceAttributes("srv-1", Map.of("kept", "1", "added", "y"), "us-east-1");
        assertEquals("srv-1", r.getPhysicalId());
    }

    @Test
    void serviceInPlaceUpdateThatDeclaresNoServiceAttributesLeavesTheStoredOnes() throws Exception {
        Service stored = stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        stored.setRegion("us-east-1");
        stored.setAttributes(new LinkedHashMap<>(Map.of("kept", "1")));

        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "changed"}"""), ctx("srv-1"));

        verify(cloudMap, never()).deleteServiceAttributes(anyString(), any(), any());
        verify(cloudMap, never()).updateServiceAttributes(anyString(), any(), any());
    }

    @Test
    void serviceInPlaceUpdateRollsBackTheServiceAttributes() throws Exception {
        Service stored = stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        stored.setRegion("us-east-1");
        stored.setAttributes(new LinkedHashMap<>(Map.of("kept", "1", "dropped", "x")));
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "ServiceAttributes": {"kept": "1", "added": "y"}}"""),
                ctx("srv-1"));
        stored.setAttributes(new LinkedHashMap<>(Map.of("kept", "1", "added", "y")));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(cloudMap).deleteServiceAttributes("srv-1", List.of("added"), "us-east-1");
        verify(cloudMap).updateServiceAttributes("srv-1", Map.of("kept", "1", "dropped", "x"), "us-east-1");
        assertFalse(r.getAttributes().containsKey(SNAPSHOT_ATTR));
    }

    @Test
    void namespaceInPlaceUpdateRollsBackToTheSnapshot() throws Exception {
        stubNamespaceCreate();
        Namespace stored = new Namespace();
        stored.setId("ns-1");
        stored.setArn(NS_ARN);
        stored.setDescription("d1");
        stored.setTags(new HashMap<>(Map.of("k1", "v1")));
        when(cloudMap.getNamespace("ns-1", "us-east-1")).thenReturn(stored);
        when(cloudMap.listTagsForResource(NS_ARN, "us-east-1")).thenReturn(Map.of("k1", "v1"), Map.of("k1", "v2"));
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");
        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d1",
                 "Tags": [{"Key": "k1", "Value": "v1"}]}"""), ctx(null));

        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d2",
                 "Tags": [{"Key": "k1", "Value": "v2"}]}"""), ctx("ns-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(cloudMap).updateNamespace("ns-1", "d2", null, "us-east-1");
        verify(cloudMap).restoreNamespace("ns-1", "d1", null, null, "us-east-1");
        verify(cloudMap).tagResource(NS_ARN, Map.of("k1", "v1"), "us-east-1");
        assertFalse(r.getAttributes().containsKey(SNAPSHOT_ATTR));
        assertEquals("ns-1", r.getPhysicalId());
    }

    @Test
    void privateNamespaceCarriesItsSoaTtlThroughAnUpdateAndItsRollback() throws Exception {
        stubNamespaceCreate();
        Namespace stored = new Namespace();
        stored.setId("ns-1");
        stored.setArn(NS_ARN);
        stored.setSoaTtl(60L);
        when(cloudMap.getNamespace("ns-1", "us-east-1")).thenReturn(stored);
        when(cloudMap.zoneSoaTtl("ns-1", "us-east-1")).thenReturn(Optional.of(60L));
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");

        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1",
                 "Properties": {"DnsProperties": {"SOA": {"TTL": 60}}}}"""), ctx(null));
        provisioner.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1",
                 "Properties": {"DnsProperties": {"SOA": {"TTL": "90"}}}}"""), ctx("ns-1"));
        assertTrue(provisioner.rollbackUpdate(r));

        verify(cloudMap).createPrivateDnsNamespace("svc.internal", "vpc-1", null, null, Map.of(), "us-east-1", 60);
        verify(cloudMap).updateNamespace("ns-1", null, 90, "us-east-1");
        verify(cloudMap).restoreNamespace("ns-1", null, 60L, 60L, "us-east-1");
    }

    @Test
    void aRollbackLeavesTheZonesSoaTtlAloneUnlessTheFailedUpdateSetOne() throws Exception {
        Route53Service route53 = route53();
        CloudMapService namespaces = namespaces(route53);
        CloudMapCfnProvisioner onZone = new CloudMapCfnProvisioner(namespaces);
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");
        onZone.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d1"}"""), ctx(null));
        String id = r.getPhysicalId();
        String zoneId = r.getAttributes().get("HostedZoneId");
        assertEquals(Namespace.DEFAULT_SOA_TTL, soa(route53, zoneId).getTtl());
        // As the record is in the zone of a namespace an earlier Floci created.
        writeSoaTtl(route53, zoneId, 900);

        onZone.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d2"}"""), ctx(id));
        writeSoaTtl(route53, zoneId, 600);
        assertTrue(onZone.rollbackUpdate(r));

        assertEquals("d1", namespaces.getNamespace(id, "us-east-1").getDescription());
        assertNull(namespaces.getNamespace(id, "us-east-1").getSoaTtl());
        assertEquals(600, soa(route53, zoneId).getTtl());

        onZone.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d1",
                 "Properties": {"DnsProperties": {"SOA": {"TTL": 90}}}}"""), ctx(id));
        assertEquals(90L, namespaces.getNamespace(id, "us-east-1").getSoaTtl());
        assertEquals(90, soa(route53, zoneId).getTtl());
        assertTrue(onZone.rollbackUpdate(r));

        assertNull(namespaces.getNamespace(id, "us-east-1").getSoaTtl());
        assertEquals(600, soa(route53, zoneId).getTtl());
    }

    @Test
    void aCreatedNamespaceHasTheSoaTtlOfAnUpdatedOne() throws Exception {
        Route53Service route53 = route53();
        CloudMapCfnProvisioner onZone = new CloudMapCfnProvisioner(namespaces(route53));
        StackResource created = resource(PUBLIC_DNS_NAMESPACE, "Created");
        onZone.provision(created, props("""
                {"Name": "created.example.com", "Properties": {"DnsProperties": {"SOA": {"TTL": 20}}}}"""), ctx(null));
        StackResource updated = resource(PUBLIC_DNS_NAMESPACE, "Updated");
        onZone.provision(updated, props("""
                {"Name": "updated.example.com", "Properties": {"DnsProperties": {"SOA": {"TTL": 30}}}}"""), ctx(null));
        onZone.provision(updated, props("""
                {"Name": "updated.example.com", "Properties": {"DnsProperties": {"SOA": {"TTL": 20}}}}"""),
                ctx(updated.getPhysicalId()));

        assertEquals(20, soa(route53, created.getAttributes().get("HostedZoneId")).getTtl());
        assertEquals(20, soa(route53, updated.getAttributes().get("HostedZoneId")).getTtl());
    }

    @Test
    void theSnapshotOfAnEarlierUpdateLeavesTheRecordThatUpdateDidNotWrite() throws Exception {
        Route53Service route53 = route53();
        CloudMapService namespaces = namespaces(route53);
        CloudMapCfnProvisioner onZone = new CloudMapCfnProvisioner(namespaces);
        StackResource r = resource(PRIVATE_DNS_NAMESPACE, "Ns");
        onZone.provision(r, props("""
                {"Name": "svc.internal", "Vpc": "vpc-1", "Description": "d2",
                 "Properties": {"DnsProperties": {"SOA": {"TTL": 90}}}}"""), ctx(null));
        String zoneId = r.getAttributes().get("HostedZoneId");
        writeSoaTtl(route53, zoneId, 900);
        r.getAttributes().put(SNAPSHOT_ATTR, """
                {"Region": "us-east-1", "Description": "d1", "SoaTtl": 60, "DnsConfig": null,
                 "HealthCheckConfig": null, "Tags": {}}""");

        assertTrue(onZone.rollbackUpdate(r));

        Namespace restored = namespaces.getNamespace(r.getPhysicalId(), "us-east-1");
        assertEquals("d1", restored.getDescription());
        assertEquals(60L, restored.getSoaTtl());
        assertEquals(900, soa(route53, zoneId).getTtl());
    }

    private static CloudMapService namespaces(Route53Service route53) {
        return new CloudMapService(new InMemoryStorageFactory("000000000000"),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new RegionResolver("us-east-1", "000000000000"),
                JacksonConfig.jsonMapper(), route53);
    }

    private static Route53Service route53() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        EmulatorConfig.Route53ServiceConfig nameServers = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.services().route53()).thenReturn(nameServers);
        return new Route53Service(new InMemoryStorageFactory("000000000000"), config,
                new RegionResolver("us-east-1", "000000000000"), mock(Ec2Service.class));
    }

    private static ResourceRecordSet soa(Route53Service route53, String zoneId) {
        return route53.listResourceRecordSets(zoneId, null, null, 10).stream()
                .filter(record -> "SOA".equals(record.getType())).findFirst().orElseThrow();
    }

    private static void writeSoaTtl(Route53Service route53, String zoneId, long ttl) {
        ResourceRecordSet record = new ResourceRecordSet(soa(route53, zoneId));
        record.setTtl(ttl);
        route53.changeResourceRecordSets(zoneId, List.of(Map.of("action", "UPSERT", "rrs", record)), null);
    }

    @Test
    void publicNamespaceCreatePassesATextualSoaTtlAsANumber() throws Exception {
        Operation op = stubNamespace("Z0123456789ABC");
        when(cloudMap.createPublicDnsNamespace(any(), any(), any(), any(), any(), any())).thenReturn(op);

        provisioner.provision(resource(PUBLIC_DNS_NAMESPACE, "Pub"), props("""
                {"Name": "example.com", "Properties": {"DnsProperties": {"SOA": {"TTL": "45"}}}}"""), ctx(null));

        verify(cloudMap).createPublicDnsNamespace("example.com", null, null, Map.of(), "us-east-1", 45);
    }

    @Test
    void namespaceSoaTtlThatIsNoIntegerIsRefusedBeforeAnythingIsCreated() {
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(PRIVATE_DNS_NAMESPACE, "Ns"), props("""
                        {"Name": "svc.internal", "Vpc": "vpc-1",
                         "Properties": {"DnsProperties": {"SOA": {"TTL": "soon"}}}}"""), ctx(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(cloudMap, never()).createPrivateDnsNamespace(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void committedUpdateDropsTheSnapshot() throws Exception {
        stubServiceCreate("srv-1", SRV_ARN);
        StackResource r = resource(SERVICE, "Svc");
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1"}"""), ctx(null));
        provisioner.provision(r, props("""
                {"Name": "main", "NamespaceId": "ns-1", "Description": "d2"}"""), ctx("srv-1"));
        assertTrue(r.getAttributes().containsKey(SNAPSHOT_ATTR));

        provisioner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(SNAPSHOT_ATTR));
    }

    @Test
    void deleteNamespaceToleratesNamespaceNotFound() {
        doThrow(new AwsException("NamespaceNotFound", "gone", 404))
                .when(cloudMap).deleteNamespace("ns-1", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete(PRIVATE_DNS_NAMESPACE, "ns-1", "us-east-1"));
        verify(cloudMap).deleteNamespace("ns-1", "us-east-1");
    }

    @Test
    void deleteServiceToleratesServiceNotFound() {
        doThrow(new AwsException("ServiceNotFound", "gone", 404)).when(cloudMap).deleteService("srv-1", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete(SERVICE, "srv-1", "us-east-1"));
        verify(cloudMap).deleteService("srv-1", "us-east-1");
    }

    @Test
    void deleteServiceWithInstancesPropagatesResourceInUse() {
        doThrow(new AwsException("ResourceInUse", "has instances", 400)).when(cloudMap).deleteService("srv-1", "us-east-1");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(SERVICE, "srv-1", "us-east-1"));
        assertEquals("ResourceInUse", failure.getErrorCode());
    }

    private void stubNamespaceCreate() {
        Operation op = stubNamespace("Z0123456789ABC");
        when(cloudMap.createPrivateDnsNamespace(any(), any(), any(), any(), any(), any(), any())).thenReturn(op);
    }

    /** Stubs the lookup of namespace ns-1 and returns the create operation that targets it. */
    private Operation stubNamespace(String hostedZoneId) {
        Operation op = new Operation();
        op.getTargets().put("NAMESPACE", "ns-1");
        Namespace ns = new Namespace();
        ns.setId("ns-1");
        ns.setArn(NS_ARN);
        ns.setHostedZoneId(hostedZoneId);
        when(cloudMap.getNamespace("ns-1", "us-east-1")).thenReturn(ns);
        return op;
    }

    /** Stubs the create and the lookup of one service, returning the instance both hand out. */
    private Service stubServiceCreate(String id, String arn) {
        Service service = new Service();
        service.setId(id);
        service.setArn(arn);
        when(cloudMap.createService(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    service.setName(inv.getArgument(0));
                    return service;
                });
        when(cloudMap.getService(id, "us-east-1")).thenReturn(service);
        return service;
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        // The engine rebuilds plain objects, and a Ref to a Number parameter resolves to text such as
        // "60", which the templates above write literally.
        when(engine.resolveNode(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.deepCopy();
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }

    @Test
    void rollbackWithoutARecordedRegionOrResourceArnPreservesTheSnapshot() {
        StackResource resource = resource(SERVICE, "Svc");
        resource.setPhysicalId("srv-1");
        resource.getAttributes().put(SNAPSHOT_ATTR, "{\"Description\":\"original\",\"Tags\":{}}");
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT_ATTR));
        verifyNoInteractions(cloudMap);
    }
}
