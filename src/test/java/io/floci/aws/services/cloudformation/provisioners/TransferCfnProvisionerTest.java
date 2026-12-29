package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.transfer.TransferService;
import io.floci.aws.services.transfer.model.HomeDirectoryMapping;
import io.floci.aws.services.transfer.model.PosixProfile;
import io.floci.aws.services.transfer.model.Server;
import io.floci.aws.services.transfer.model.ServerSettings;
import io.floci.aws.services.transfer.model.SshPublicKey;
import io.floci.aws.services.transfer.model.User;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TransferCfnProvisionerTest {

    private static final String SERVER_ID = "s-12345678901234567";

    private final TransferService transfer = mock(TransferService.class);
    private final TransferCfnProvisioner provisioner = new TransferCfnProvisioner(transfer);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void createUsesTransferDefaultsAndRecordsExactAttributes() throws Exception {
        Server server = server();
        when(transfer.createServer(eq("us-east-1"), eq("S3"), eq(List.of("SFTP")), eq("PUBLIC"),
                eq(null), eq("SERVICE_MANAGED"), eq(null), eq(null),
                eq("TransferSecurityPolicy-2020-06"), eq(Map.of()), eq(ServerSettings.NONE))).thenReturn(server);
        StackResource resource = resource();

        provisioner.provision(resource, mapper.readTree("{}"), context(null));

        assertEquals(server.getArn(), resource.getPhysicalId());
        assertEquals(server.getServerId(), resource.getAttributes().get("ServerId"));
        assertEquals(server.getArn(), resource.getAttributes().get("Arn"));
        assertEquals("ONLINE", resource.getAttributes().get("State"));
    }

    @Test
    void updateUsesArnAndClearsRemovedOptionalProperties() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), eq(List.of("SFTP")),
                eq("PUBLIC"), eq(null), eq("SERVICE_MANAGED"), eq(null), eq(null),
                eq("TransferSecurityPolicy-2020-06"), eq(ServerSettings.NONE))).thenReturn(server);
        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of("stale", "value"));
        StackResource resource = resource();
        resource.getAttributes().put("__FlociTransferServerTemplateTagKeys", "[\"stale\"]");

        provisioner.provision(resource, mapper.readTree("{}"), context(server.getArn()));

        assertEquals(server.getArn(), resource.getPhysicalId());
        verify(transfer).untagResource(server.getArn(), List.of("stale"));
    }

    @Test
    void updateLegacyServerIdMigratesRefWithoutCreatingAnotherServer() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        server.setState("OFFLINE");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any()))
                .thenReturn(server);
        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of());
        StackResource resource = resource();
        resource.setPhysicalId(server.getServerId());

        provisioner.provision(resource, mapper.readTree("{}"), context(server.getServerId()));

        assertEquals(server.getArn(), resource.getPhysicalId());
        assertEquals(server.getServerId(), resource.getAttributes().get("ServerId"));
        assertEquals("OFFLINE", resource.getAttributes().get("State"));
        verify(transfer, never()).createServer(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void committedUpdateClearsRollbackSnapshot() {
        StackResource resource = resource();
        resource.getAttributes().put("__FlociTransferServerUpdateSnapshot", "previous-state");
        resource.setStatus("UPDATE_COMPLETE");

        UpdateCleanupResult result = provisioner.completeUpdate(resource);

        assertFalse(result.applicable());
        assertNull(resource.getAttributes().get("__FlociTransferServerUpdateSnapshot"));
    }

    @Test
    void updatePreservesTagsAddedOutsideTheTemplate() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any()))
                .thenReturn(server);
        when(transfer.listTagsForResource(server.getArn()))
                .thenReturn(Map.of("managed", "old", "external", "keep"));
        StackResource resource = resource();
        resource.getAttributes().put("__FlociTransferServerTemplateTagKeys", "[\"managed\"]");

        provisioner.provision(resource, mapper.readTree("{}"), context(server.getServerId()));

        verify(transfer).untagResource(server.getArn(), List.of("managed"));
        verify(transfer, never()).untagResource(server.getArn(), List.of("external"));
        assertEquals("[]", resource.getAttributes().get("__FlociTransferServerTemplateTagKeys"));
    }

    @Test
    void structuredEndpointDetailsRetainBooleanAndListTypes() throws Exception {
        Server server = server();
        when(transfer.createServer(eq("us-east-1"), eq("S3"), eq(List.of("SFTP")), eq("VPC"),
                any(), eq("SERVICE_MANAGED"), eq(null), eq(null),
                eq("TransferSecurityPolicy-2020-06"), eq(Map.of()), eq(ServerSettings.NONE))).thenReturn(server);
        JsonNode props = mapper.readTree("""
                {"EndpointType":"VPC","EndpointDetails":{"SubnetIds":["subnet-1"],"AddressAllocationIds":[],"DualStack":true}}
                """);

        provisioner.provision(resource(), props, context(null));

        verify(transfer).createServer(eq("us-east-1"), eq("S3"), eq(List.of("SFTP")), eq("VPC"),
                eq(Map.of("SubnetIds", List.of("subnet-1"), "AddressAllocationIds", List.of(), "DualStack", true)),
                eq("SERVICE_MANAGED"), eq(null), eq(null), eq("TransferSecurityPolicy-2020-06"), eq(Map.of()),
                eq(ServerSettings.NONE));
    }

    @Test
    void anotherDomainMakesAnotherServerAndARollbackDeletesIt() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        Server other = new Server();
        other.setServerId("s-22222222222222222");
        other.setArn(server.getArn().replace(server.getServerId(), other.getServerId()));
        when(transfer.createServer(any(), eq("EFS"), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(other);
        StackResource resource = resource();
        resource.setPhysicalId(server.getArn());

        provisioner.provision(resource, mapper.readTree("{\"Domain\":\"EFS\"}"), context(server.getArn()));

        assertEquals(other.getArn(), resource.getPhysicalId());
        verify(transfer, never()).replaceServerConfiguration(any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(transfer, never()).deleteServer(any());

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(transfer).deleteServer(other.getServerId());
        verify(transfer, never()).deleteServer(server.getServerId());
        assertEquals(server.getArn(), resource.getPhysicalId());
    }

    @Test
    void identityProviderTypeChangesInPlaceAndIsPutBack() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        when(transfer.getServer(server.getServerId())).thenReturn(server);

        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of());
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any())).thenReturn(server);
        StackResource resource = resource();

        provisioner.provision(resource,
                mapper.readTree("{\"IdentityProviderType\":\"AWS_LAMBDA\"}"), context(server.getArn()));
        verify(transfer).replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), eq("AWS_LAMBDA"),
                any(), any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(transfer).replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(),
                eq("SERVICE_MANAGED"), any(), any(), any(), any());
    }

    @Test
    void failedTagUpdateRestoresPriorServerConfiguration() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        server.setProtocols(List.of("SFTP"));
        server.setEndpointType("PUBLIC");
        server.setLoggingRole("original-role");
        server.setSecurityPolicyName("TransferSecurityPolicy-2020-06");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any()))
                .thenReturn(server);
        when(transfer.listTagsForResource(server.getArn()))
                .thenReturn(Map.of("old", "value"), Map.of("new", "value"));
        doThrow(new AwsException("InvalidRequestException", "tag rejected", 400))
                .when(transfer).tagResource(server.getArn(), Map.of("new", "value"));
        StackResource resource = resource();
        resource.setPhysicalId(server.getArn());
        JsonNode props = mapper.readTree("""
                {"LoggingRole":"new-role", "Tags":[{"Key":"new", "Value":"value"}]}
                """);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props, context(server.getArn())));

        assertEquals("InvalidRequestException", failure.getErrorCode());
        verify(transfer).replaceServerConfiguration(server.getServerId(), List.of("SFTP"), "PUBLIC", null,
                "SERVICE_MANAGED", null, "new-role", "TransferSecurityPolicy-2020-06", ServerSettings.NONE);
        verify(transfer).replaceServerConfiguration(server.getServerId(), List.of("SFTP"), "PUBLIC", null,
                "SERVICE_MANAGED", null, "original-role", "TransferSecurityPolicy-2020-06", ServerSettings.NONE);
        verify(transfer).tagResource(server.getArn(), Map.of("old", "value"));
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        assertEquals(server.getArn(), resource.getPhysicalId());
        assertEquals("ONLINE", resource.getAttributes().get("State"));
    }

    @Test
    void aServerItsCallerMayNotPutBackIsLeftToTheStack() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        server.setLoggingRole("original-role");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(server);
        doThrow(new AwsException("InvalidRequestException", "tag rejected", 400))
                .when(transfer).tagResource(server.getArn(), Map.of("new", "value"));
        StackResource resource = resource();
        resource.setPhysicalId(server.getArn());

        ProvisionContexts.assertUndoIsLeftToTheStack(provisioner, resource, mapper.readTree("""
                {"LoggingRole":"new-role", "Tags":[{"Key":"new", "Value":"value"}]}
                """), context(server.getArn()), calls -> verify(transfer, calls).replaceServerConfiguration(
                        eq(server.getServerId()), any(), any(), any(), any(), any(), eq("original-role"), any(),
                        any()));
    }

    @Test
    void rollbackHookRestoresPriorConfigurationAfterLaterResourceFails() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        server.setProtocols(List.of("SFTP"));
        server.setEndpointType("PUBLIC");
        server.setLoggingRole("original-role");
        server.setSecurityPolicyName("TransferSecurityPolicy-2020-06");
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any()))
                .thenReturn(server);
        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of());
        StackResource resource = resource();

        provisioner.provision(resource, mapper.readTree("{\"LoggingRole\":\"new-role\"}"),
                context(server.getArn()));
        provisioner.rollbackUpdate(resource);

        verify(transfer).replaceServerConfiguration(server.getServerId(), List.of("SFTP"), "PUBLIC", null,
                "SERVICE_MANAGED", null, "original-role", "TransferSecurityPolicy-2020-06", ServerSettings.NONE);
        assertNull(resource.getAttributes().get("__FlociTransferServerUpdateSnapshot"));
        assertEquals(server.getArn(), resource.getPhysicalId());
        assertEquals(server.getServerId(), resource.getAttributes().get("ServerId"));
        assertEquals("ONLINE", resource.getAttributes().get("State"));
    }

    @Test
    void unsupportedPropertyAndEmptyProtocolsFailExplicitly() throws Exception {
        AwsException unsupported = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                mapper.readTree("{\"CreateWithHostKey\":\"key\"}"), context(null)));
        assertEquals("ValidationError", unsupported.getErrorCode());

        AwsException empty = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                mapper.readTree("{\"Protocols\":[]}"), context(null)));
        assertEquals("ValidationError", empty.getErrorCode());
    }

    @Test
    void nullProtocolPropertyUsesDefault() throws Exception {
        Server server = server();
        when(transfer.createServer(eq("us-east-1"), eq("S3"), eq(List.of("SFTP")), eq("PUBLIC"),
                eq(null), eq("SERVICE_MANAGED"), eq(null), eq(null),
                eq("TransferSecurityPolicy-2020-06"), eq(Map.of()), eq(ServerSettings.NONE))).thenReturn(server);

        provisioner.provision(resource(), mapper.readTree("{\"Protocols\":null}"), context(null));

        verify(transfer).createServer(eq("us-east-1"), eq("S3"), eq(List.of("SFTP")), eq("PUBLIC"),
                eq(null), eq("SERVICE_MANAGED"), eq(null), eq(null),
                eq("TransferSecurityPolicy-2020-06"), eq(Map.of()), eq(ServerSettings.NONE));
    }

    @Test
    void createStoresCertificateBannersAndTheOtherSettings() throws Exception {
        Server server = server();
        when(transfer.createServer(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(server);
        JsonNode props = mapper.readTree("""
                {"Certificate":"arn:aws:acm:us-east-1:000000000000:certificate/c-1","IpAddressType":"DUALSTACK",
                 "PreAuthenticationLoginBanner":"before","PostAuthenticationLoginBanner":"after",
                 "ProtocolDetails":{"PassiveIp":"10.0.0.7","TlsSessionResumptionMode":"ENFORCED",
                                    "SetStatOption":"ENABLE_NO_OP","Unknown":"dropped"},
                 "S3StorageOptions":{"DirectoryListingOptimization":"ENABLED"},
                 "StructuredLogDestinations":["arn:aws:logs:us-east-1:000000000000:log-group:transfer"],
                 "WorkflowDetails":{"OnUpload":[{"WorkflowId":"w-1","ExecutionRole":"arn:aws:iam::0:role/r"}]}}
                """);

        provisioner.provision(resource(), props, context(null));

        ArgumentCaptor<ServerSettings> stored = ArgumentCaptor.forClass(ServerSettings.class);
        verify(transfer).createServer(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                stored.capture());
        ServerSettings settings = stored.getValue();
        assertEquals("arn:aws:acm:us-east-1:000000000000:certificate/c-1", settings.certificate());
        assertEquals("DUALSTACK", settings.ipAddressType());
        assertEquals("before", settings.preAuthenticationLoginBanner());
        assertEquals("after", settings.postAuthenticationLoginBanner());
        assertEquals(Map.of("PassiveIp", "10.0.0.7", "TlsSessionResumptionMode", "ENFORCED",
                "SetStatOption", "ENABLE_NO_OP"), settings.protocolDetails());
        assertEquals(Map.of("DirectoryListingOptimization", "ENABLED"), settings.s3StorageOptions());
        assertEquals(List.of("arn:aws:logs:us-east-1:000000000000:log-group:transfer"),
                settings.structuredLogDestinations());
        assertEquals(Map.of("OnUpload", List.of(Map.of("WorkflowId", "w-1", "ExecutionRole",
                "arn:aws:iam::0:role/r"))), settings.workflowDetails());
    }

    @Test
    void invalidSettingFailsBeforeAnythingIsCreated() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                mapper.readTree("{\"IpAddressType\":\"IPV6\"}"), context(null)));

        assertEquals("InvalidRequestException", failure.getErrorCode());
        verify(transfer, never()).createServer(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void updateReplacesTheGivenSettingsAndClearsOrLeavesTheOnesTheTemplateOmitsAsAwsDoes() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        server.setSecurityPolicyName("TransferSecurityPolicy-2024-01");
        server.setIdentityProviderDetails(Map.of("DirectoryId", "d-1"));
        server.setSettings(new ServerSettings("cert-1", "IPV4", "old banner", "after banner",
                Map.of("PassiveIp", "AUTO"), Map.of("DirectoryListingOptimization", "ENABLED"),
                List.of("log-group-1"), Map.of("OnUpload", List.of())));
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any())).thenReturn(server);
        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of());

        provisioner.provision(resource(), mapper.readTree("{\"PreAuthenticationLoginBanner\":\"new banner\"}"),
                context(server.getArn()));

        verify(transfer).replaceServerConfiguration(server.getServerId(), List.of("SFTP"), "PUBLIC", null,
                "SERVICE_MANAGED", Map.of("DirectoryId", "d-1"), null, "TransferSecurityPolicy-2024-01",
                new ServerSettings("cert-1", "IPV4", "new banner", null, Map.of("PassiveIp", "AUTO"),
                        Map.of("DirectoryListingOptimization", "ENABLED"), null, null));
    }

    @Test
    void rollbackHookRestoresThePriorSettings() throws Exception {
        Server server = server();
        server.setDomain("S3");
        server.setIdentityProviderType("SERVICE_MANAGED");
        ServerSettings before = new ServerSettings("cert-1", null, "old banner", null, null, null, null, null);
        server.setSettings(before);
        when(transfer.getServer(server.getServerId())).thenReturn(server);
        when(transfer.replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(), any(), any(),
                any(), any())).thenReturn(server);
        when(transfer.listTagsForResource(server.getArn())).thenReturn(Map.of());
        StackResource resource = resource();

        provisioner.provision(resource, mapper.readTree("{\"Certificate\":\"cert-2\"}"), context(server.getArn()));
        provisioner.rollbackUpdate(resource);

        ArgumentCaptor<ServerSettings> applied = ArgumentCaptor.forClass(ServerSettings.class);
        verify(transfer, times(2)).replaceServerConfiguration(eq(server.getServerId()), any(), any(), any(), any(),
                any(), any(), any(), applied.capture());
        assertEquals("cert-2", applied.getAllValues().get(0).certificate());
        assertEquals(before, applied.getAllValues().get(1));
    }

    @Test
    void deleteToleratesOnlyMissingServer() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(transfer).deleteServer("s-123");
        doThrow(new AwsException("ConflictException", "busy", 409))
                .when(transfer).deleteServer("s-456");

        provisioner.delete("AWS::Transfer::Server", "s-123", "us-east-1");
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Transfer::Server", "s-456", "us-east-1"));
        assertEquals("ConflictException", failure.getErrorCode());
    }

    @Test
    void deleteArnResolvesServerIdAcrossPartitions() {
        provisioner.delete("AWS::Transfer::Server",
                "arn:aws-cn:transfer:cn-north-1:000000000000:server/s-123", "cn-north-1");

        verify(transfer).deleteServer("s-123");
    }

    @Test
    void deleteRejectsArnForAnotherResourceType() {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete("AWS::Transfer::Server",
                "arn:aws:transfer:us-east-1:000000000000:user/s-123/user", "us-east-1"));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(transfer, never()).deleteServer(any());
    }

    @Test
    void userCreateRecordsArnRefAndExactAttributes() throws Exception {
        User user = user("alice");
        when(transfer.createUser("s-12345678901234567", "us-east-1", "alice", "role-arn", "/b/home", null,
                List.of(), Map.of(), null, null, List.of("ssh-rsa AAAA"))).thenReturn(user);
        StackResource resource = userResource();

        provisioner.provision(resource, mapper.readTree("""
                {"ServerId":"s-12345678901234567","UserName":"alice","Role":"role-arn","HomeDirectory":"/b/home",
                 "SshPublicKeys":["ssh-rsa AAAA"]}"""), context(null));

        assertEquals(user.getArn(), resource.getPhysicalId());
        assertEquals(Map.of("Arn", user.getArn(),
                "__FlociTransferServerTemplateTagKeys", "[]",
                "__FlociTransferUserTemplateSshKeys", "[\"ssh-rsa AAAA\"]"), resource.getAttributes());
        verify(transfer).createUser("s-12345678901234567", "us-east-1", "alice", "role-arn", "/b/home", null,
                List.of(), Map.of(), null, null, List.of("ssh-rsa AAAA"));
    }

    @Test
    void userUpdateWithSameKeyUpdatesInPlace() throws Exception {
        User user = user("alice");
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(eq(SERVER_ID), eq("alice"), eq("role-2"), eq("/"), eq("PATH"), any(),
                any(), any())).thenReturn(user);
        StackResource resource = userResource();

        provisioner.provision(resource, mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"role-2\"}"),
                context(user.getArn()));

        assertEquals(user.getArn(), resource.getPhysicalId());
        verify(transfer, never()).createUser(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void userUpdateClearsHomeDirectoryMappingsRemovedFromTemplate() throws Exception {
        User user = user("alice");
        user.setHomeDirectoryType("LOGICAL");
        user.setHomeDirectoryMappings(List.of(new HomeDirectoryMapping("/a", "/b/a")));
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);

        provisioner.provision(userResource(), mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"role-2\"}"),
                context(user.getArn()));

        verify(transfer).updateUser(SERVER_ID, "alice", "role-2", "/", "PATH", List.of(), null, null);
    }

    @Test
    void userUpdateKeepsSshKeysAddedOutsideTheStack() throws Exception {
        User user = user("alice");
        user.setSshPublicKeys(List.of(new SshPublicKey("key-managed", "ssh-rsa OLD", null),
                new SshPublicKey("key-manual", "ssh-rsa MANUAL", null)));
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);
        StackResource resource = userResource();
        resource.getAttributes().put("__FlociTransferUserTemplateSshKeys", "[\"ssh-rsa OLD\"]");

        provisioner.provision(resource, mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"r\","
                        + "\"SshPublicKeys\":[\"ssh-rsa NEW\"]}"), context(user.getArn()));

        verify(transfer).deleteSshPublicKey(SERVER_ID, "alice", "key-managed");
        verify(transfer, never()).deleteSshPublicKey(SERVER_ID, "alice", "key-manual");
        verify(transfer).importSshPublicKey(SERVER_ID, "alice", "ssh-rsa NEW");
        assertEquals("[\"ssh-rsa NEW\"]", resource.getAttributes().get("__FlociTransferUserTemplateSshKeys"));
    }

    @Test
    void userUpdateWithoutPriorKeyRecordDeletesNoKeys() throws Exception {
        User user = user("alice");
        user.setSshPublicKeys(List.of(new SshPublicKey("key-1", "ssh-rsa ANY", null)));
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);

        provisioner.provision(userResource(), mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"r\"}"),
                context(user.getArn()));

        verify(transfer, never()).deleteSshPublicKey(any(), any(), any());
    }

    @Test
    void userRollbackHookRestoresPriorStateAfterLaterResourceFails() throws Exception {
        User user = user("alice");
        user.setRole("role-1");
        user.setHomeDirectory("/b/old");
        user.setHomeDirectoryType("LOGICAL");
        user.setHomeDirectoryMappings(List.of(new HomeDirectoryMapping("/a", "/b/a")));
        Instant imported = Instant.parse("2026-01-02T03:04:05Z");
        user.setSshPublicKeys(List.of(new SshPublicKey("key-old", "ssh-rsa OLD", imported)));
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of("env", "old"));
        User updated = user("alice");
        updated.setSshPublicKeys(List.of(new SshPublicKey("key-new", "ssh-rsa NEW", null),
                new SshPublicKey("key-outside", "ssh-rsa OUTSIDE", null)));
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(updated);
        StackResource resource = userResource();
        resource.getAttributes().put("__FlociTransferUserTemplateSshKeys", "[\"ssh-rsa OLD\"]");
        resource.getAttributes().put("__FlociTransferServerTemplateTagKeys", "[\"env\"]");

        provisioner.provision(resource, mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"role-2\","
                        + "\"SshPublicKeys\":[\"ssh-rsa NEW\"],\"Tags\":[{\"Key\":\"team\",\"Value\":\"x\"}]}"),
                context(user.getArn()));
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<List<HomeDirectoryMapping>> restored = ArgumentCaptor.forClass(List.class);
        verify(transfer).updateUser(eq(SERVER_ID), eq("alice"), eq("role-1"), eq("/b/old"), eq("LOGICAL"),
                restored.capture(), isNull(), isNull());
        assertEquals("/a", restored.getValue().get(0).getEntry());
        verify(transfer, atLeastOnce()).deleteSshPublicKey(SERVER_ID, "alice", "key-new");
        verify(transfer, never()).deleteSshPublicKey(SERVER_ID, "alice", "key-outside");
        verify(transfer, never()).importSshPublicKey(SERVER_ID, "alice", "ssh-rsa OLD");
        ArgumentCaptor<SshPublicKey> restoredKey = ArgumentCaptor.forClass(SshPublicKey.class);
        verify(transfer).restoreSshPublicKey(eq(SERVER_ID), eq("alice"), restoredKey.capture());
        assertEquals("key-old", restoredKey.getValue().getSshPublicKeyId());
        assertEquals("ssh-rsa OLD", restoredKey.getValue().getSshPublicKeyBody());
        assertEquals(imported, restoredKey.getValue().getDateImported());
        verify(transfer).untagResource(user.getArn(), List.of("team"));
        assertNull(resource.getAttributes().get("__FlociTransferUserUpdateSnapshot"));
        assertEquals("[\"ssh-rsa OLD\"]", resource.getAttributes().get("__FlociTransferUserTemplateSshKeys"));
        assertEquals("[\"env\"]", resource.getAttributes().get("__FlociTransferServerTemplateTagKeys"));
    }

    @Test
    void userUpdateFailureRestoresPriorStateEagerly() throws Exception {
        User user = user("alice");
        user.setRole("role-1");
        user.setHomeDirectory("/");
        user.setHomeDirectoryType("PATH");
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);
        doThrow(new AwsException("InvalidRequestException", "tag rejected", 400))
                .when(transfer).tagResource(user.getArn(), Map.of("new", "v"));
        StackResource resource = userResource();

        assertThrows(AwsException.class, () -> provisioner.provision(resource, mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"role-2\","
                        + "\"Tags\":[{\"Key\":\"new\",\"Value\":\"v\"}]}"), context(user.getArn())));

        verify(transfer).updateUser(eq(SERVER_ID), eq("alice"), eq("role-1"), eq("/"), eq("PATH"), any(), any(),
                any());
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    @Test
    void aUserItsCallerMayNotPutBackIsLeftToTheStack() throws Exception {
        User user = user("alice");
        user.setRole("role-1");
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);
        doThrow(new AwsException("InvalidRequestException", "tag rejected", 400))
                .when(transfer).tagResource(user.getArn(), Map.of("new", "v"));

        ProvisionContexts.assertUndoIsLeftToTheStack(provisioner, userResource(), mapper.readTree("""
                {"ServerId":"s-12345678901234567","UserName":"alice","Role":"role-2",
                 "Tags":[{"Key":"new","Value":"v"}]}"""), context(user.getArn()),
                calls -> verify(transfer, calls).updateUser(eq(SERVER_ID), eq("alice"), eq("role-1"), any(), any(),
                        any(), any(), any()));
    }

    @Test
    void userUserNameChangeCreatesReplacement() throws Exception {
        User replacement = user("bob");
        when(transfer.createUser("s-12345678901234567", "us-east-1", "bob", "role-arn", null, null, List.of(),
                Map.of(), null, null, List.of())).thenReturn(replacement);
        StackResource resource = userResource();

        provisioner.provision(resource, mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"bob\",\"Role\":\"role-arn\"}"),
                context(user("alice").getArn()));

        assertEquals(replacement.getArn(), resource.getPhysicalId());
        verify(transfer, never()).updateUser(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsUnsupportedPropertyAndMissingRole() throws Exception {
        assertThrows(AwsException.class, () -> provisioner.provision(userResource(), mapper.readTree(
                "{\"ServerId\":\"s-1\",\"UserName\":\"a\",\"Role\":\"r\",\"Unsupported\":\"{}\"}"), context(null)));
        assertThrows(AwsException.class, () -> provisioner.provision(userResource(), mapper.readTree(
                "{\"ServerId\":\"s-1\",\"UserName\":\"a\"}"), context(null)));
    }

    @Test
    void userCreateHandsItsSessionPolicyAndPosixProfileToTheService() throws Exception {
        User user = user("alice");
        PosixProfile profile = new PosixProfile(1000L, 1001L, List.of(2000L, 2001L));
        when(transfer.createUser(SERVER_ID, "us-east-1", "alice", "role-arn", null, null, List.of(), Map.of(),
                "{}", profile, List.of())).thenReturn(user);
        StackResource resource = userResource();

        provisioner.provision(resource, mapper.readTree("""
                {"ServerId":"s-12345678901234567","UserName":"alice","Role":"role-arn",
                 "Policy":"{}",
                 "PosixProfile":{"Uid":1000,"Gid":"1001","SecondaryGids":[2000,"2001"]}}"""), context(null));

        assertEquals(user.getArn(), resource.getPhysicalId());
        verify(transfer).createUser(SERVER_ID, "us-east-1", "alice", "role-arn", null, null, List.of(), Map.of(),
                "{}", profile, List.of());
    }

    @Test
    void userUpdateHandsTheChangedSettingsAndLeavesADroppedOneUnchanged() throws Exception {
        User user = user("alice");
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);
        PosixProfile profile = new PosixProfile(7L, 8L, null);

        provisioner.provision(userResource(), mapper.readTree("""
                {"ServerId":"s-12345678901234567","UserName":"alice","Role":"r","Policy":"new",
                 "PosixProfile":{"Uid":7,"Gid":8}}"""), context(user.getArn()));
        provisioner.provision(userResource(), mapper.readTree(
                "{\"ServerId\":\"s-12345678901234567\",\"UserName\":\"alice\",\"Role\":\"r\"}"),
                context(user.getArn()));

        verify(transfer).updateUser(SERVER_ID, "alice", "r", "/", "PATH", List.of(), "new", profile);
        verify(transfer).updateUser(SERVER_ID, "alice", "r", "/", "PATH", List.of(), null, null);
    }

    @Test
    void userRollbackHookPutsTheSessionPolicyAndPosixProfileBack() throws Exception {
        User user = user("alice");
        user.setRole("role-1");
        user.setHomeDirectory("/");
        user.setHomeDirectoryType("PATH");
        user.setPolicy("old");
        PosixProfile before = new PosixProfile(1L, 2L, List.of(3L));
        user.setPosixProfile(before);
        when(transfer.getUser(SERVER_ID, "alice")).thenReturn(user);
        when(transfer.listTagsForResource(user.getArn())).thenReturn(Map.of());
        when(transfer.updateUser(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(user);
        StackResource resource = userResource();

        provisioner.provision(resource, mapper.readTree("""
                {"ServerId":"s-12345678901234567","UserName":"alice","Role":"role-2","Policy":"new",
                 "PosixProfile":{"Uid":7,"Gid":8}}"""), context(user.getArn()));
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(transfer).restoreUserSettings(SERVER_ID, "alice", "old", before);
    }

    @Test
    void userRefusesAPosixProfileThatIsNotAnObject() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(userResource(),
                mapper.readTree("{\"ServerId\":\"s-1\",\"UserName\":\"a\",\"Role\":\"r\","
                        + "\"PosixProfile\":\"1000\"}"), context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(transfer, never()).createUser(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void userDeleteToleratesAlreadyGoneOnly() {
        User user = user("alice");
        provisioner.delete("AWS::Transfer::User", user.getArn(), "us-east-1");
        verify(transfer).deleteUser("s-12345678901234567", "alice");

        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(transfer).deleteUser("s-12345678901234567", "alice");
        provisioner.delete("AWS::Transfer::User", user.getArn(), "us-east-1");

        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(transfer).deleteUser("s-12345678901234567", "alice");
        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Transfer::User", user.getArn(), "us-east-1"));
    }

    private StackResource userResource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("User");
        resource.setResourceType("AWS::Transfer::User");
        return resource;
    }

    private User user(String name) {
        User user = new User();
        user.setUserName(name);
        user.setArn("arn:aws:transfer:us-east-1:000000000000:user/s-12345678901234567/" + name);
        return user;
    }

    private ProvisionContext context(String priorId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(0)).asString());
        when(engine.resolveNode(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(invocation -> {
            JsonNode node = invocation.getArgument(0);
            List<String> values = new ArrayList<>();
            for (JsonNode item : node) {
                values.add(item.asString());
            }
            return values;
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "stack", priorId);
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Server");
        resource.setResourceType("AWS::Transfer::Server");
        return resource;
    }

    private Server server() {
        Server server = new Server();
        server.setServerId("s-12345678901234567");
        server.setArn("arn:aws:transfer:us-east-1:000000000000:server/s-12345678901234567");
        server.setState("ONLINE");
        return server;
    }
}
