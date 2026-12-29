package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheServerlessService;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElastiCacheServerlessCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElastiCacheServerlessService serverless = mock(ElastiCacheServerlessService.class);
    private final ElastiCacheKeyAccess keyAccess = mock(ElastiCacheKeyAccess.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final ElastiCacheServerlessCfnProvisioner serverlessProvisioner =
            new ElastiCacheServerlessCfnProvisioner(serverless, keyAccess, operationCaller);

    private ProvisionContext ctx(String priorPhysicalId) {
        return new ProvisionContext(engine(), "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }

    /** A context whose rights are decided by {@code work}, for an update from {@code prior} (a create when null). */
    private ProvisionContext asking(CfnHandlerWork work, String prior, String updateReplacePolicy) {
        CloudFormationTemplateEngine engine = engine();
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", prior, event -> { },
                null, null, null, engine, null, null, null, work, updateReplacePolicy);
    }

    private CloudFormationTemplateEngine engine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(item -> values.add(item.asString()));
            }
            return values;
        });
        return engine;
    }

    private ObjectNode props(String json) throws Exception {
        return (ObjectNode) mapper.readTree(json);
    }


    @Test
    void serverlessCacheExposesEndpointAndArnAttributes() throws Exception {
        ServerlessCache created = new ServerlessCache();
        created.setServerlessCacheName("sl");
        created.setArn("arn:aws:elasticache:us-east-1:000000000000:serverlesscache:sl");
        created.setStatus("available");
        created.setFullEngineVersion("8.0");
        created.setEndpoint(new Endpoint("localhost", 6420));
        created.setReaderEndpoint(new Endpoint("localhost", 6421));
        when(serverless.createServerlessCache(any())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","SubnetIds":["subnet-1"],"UserGroupId":"team",
                 "CacheUsageLimits":{"DataStorage":{"Maximum":10,"Unit":"GB"},"ECPUPerSecond":{"Maximum":5000}}}
                """), ctx(null));

        assertEquals("sl", r.getPhysicalId());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:serverlesscache:sl", r.getAttributes().get("ARN"));
        assertEquals("6420", r.getAttributes().get("Endpoint.Port"));
        assertEquals("localhost", r.getAttributes().get("ReaderEndpoint.Address"));
        ArgumentCaptor<ElastiCacheServerlessService.CreateServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.CreateServerlessCacheRequest.class);
        verify(serverless).createServerlessCache(request.capture());
        assertEquals("team", request.getValue().userGroupId());
        assertEquals(10, request.getValue().cacheUsageLimits().dataStorage().maximum());
        assertEquals(5000, request.getValue().cacheUsageLimits().ecpuPerSecond().maximum());
    }

    // Catches: a cache made before its key is asked for, or for another caller than the stack's.
    @Test
    void aCacheUnderAKeyItsCallerMayNotUseIsNotMade() throws Exception {
        Caller caller = Caller.signer("the stack's caller");
        when(operationCaller.caller("us-east-1")).thenReturn(caller);
        doThrow(new AwsException("AccessDenied", "not authorized", 403)).when(keyAccess).require(
                "CreateServerlessCache", caller, "a-key", ElastiCacheResourceType.SERVERLESS_CACHE, "sl", "us-east-1");
        ObjectNode underAKey = props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"KmsKeyId\":\"a-key\"}");

        AwsException refusal = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(
                resource("AWS::ElastiCache::ServerlessCache", "Sl"), underAKey, ctx(null)));

        assertEquals("AccessDenied", refusal.getErrorCode());
        verify(serverless, never()).createServerlessCache(any());
    }

    @Test
    void mixedCaseServerlessNameIsReusedOnUpdateThroughItsLowercaseForm() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("mycache");
        existing.setArn("arn");
        existing.setStatus("available");
        when(serverless.getServerlessCache("mycache")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("mycache"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"MyCache\",\"Engine\":\"valkey\"}"),
                ctx("mycache"));

        verify(serverless, never()).createServerlessCache(any());
        assertEquals("mycache", r.getPhysicalId());
    }

    @Test
    void serverlessSubnetChangeIsRejectedInsteadOfIgnored() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        existing.setSubnetIds(List.of("subnet-1"));
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly", "{\"SubnetIds\":[\"subnet-1\"]}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"SubnetIds\":[\"subnet-2\"]}"), ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessKmsKeyChangeIsRejectedInsteadOfIgnored() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        existing.setKmsKeyId("key-1");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly", "{\"KmsKeyId\":\"key-1\"}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\"}"), ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessSnapshotArnsToRestoreChangeIsRejectedInsteadOfIgnored() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly", "{}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"SnapshotArnsToRestore\":[\"arn:aws:snapshot:1\"]}"),
                ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessConnectionTypeChangeIsRejectedInsteadOfIgnored() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly", "{\"ConnectionType\":\"vpc\"}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"ConnectionType\":\"public\"}"),
                ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessNetworkTypeChangeIsRejectedInsteadOfIgnored() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly", "{\"NetworkType\":\"ipv4\"}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"NetworkType\":\"ipv6\"}"),
                ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessUpdatePreservingCreateOnlySucceedsWhileChangingCreateOnlyIsRejected() throws Exception {
        ServerlessCache cache = new ServerlessCache();
        cache.setServerlessCacheName("sl");
        cache.setArn("arn:aws:elasticache:us-east-1:000000000000:serverlesscache:sl");
        cache.setStatus("available");
        cache.setDescription("initial");
        when(serverless.createServerlessCache(any())).thenReturn(cache);
        when(serverless.getServerlessCache("sl")).thenReturn(cache);
        when(serverless.modifyServerlessCache(any())).thenReturn(cache);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(cache);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","ConnectionType":"vpc","Description":"initial"}
                """), ctx(null));
        assertEquals("sl", r.getPhysicalId());
        assertEquals("{\"ConnectionType\":\"vpc\"}", r.getAttributes().get("__FlociCreateOnly"));

        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","ConnectionType":"vpc","Description":"updated"}
                """), ctx("sl"));
        verify(serverless).modifyServerlessCache(any());

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","ConnectionType":"public","Description":"updated"}
                """), ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
    }

    @Test
    void serverlessRecordedCreateOnlyPropertyChangeIsRejected() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        r.getAttributes().put("__FlociCreateOnly",
                "{\"ConnectionType\":\"vpc\",\"NetworkType\":\"ipv4\",\"SnapshotArnsToRestore\":[\"arn:aws:snap-1\"]}");

        AwsException error = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r,
                props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"ConnectionType\":\"vpc\",\"NetworkType\":\"ipv4\"}"),
                ctx("sl")));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename sl and update the stack again.", error.getMessage());
        verify(serverless, never()).modifyServerlessCache(any());
    }

    @Test
    void serverlessUpdateClearsSecurityGroupsAndDescriptionRemovedFromTheTemplate() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        existing.setSecurityGroupIds(List.of("sg-1"));
        existing.setDescription("old");
        existing.setArn("arn");
        existing.setStatus("available");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\"}"), ctx("sl"));

        ArgumentCaptor<ElastiCacheServerlessService.ModifyServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.ModifyServerlessCacheRequest.class);
        verify(serverless).modifyServerlessCache(request.capture());
        assertEquals(List.of(), request.getValue().securityGroupIds());
        assertEquals("", request.getValue().description());
    }

    @Test
    void renamedServerlessCacheReplacesAndDeletesTheOldOne() throws Exception {
        ServerlessCache created = new ServerlessCache();
        created.setServerlessCacheName("new-sl");
        created.setArn("arn");
        created.setStatus("available");
        when(serverless.createServerlessCache(any())).thenReturn(created);
        StackResource previous = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        previous.setPhysicalId("old-sl");

        StackResource r = ProvisionContexts.provisionUpdate(serverlessProvisioner, previous,
                props("{\"ServerlessCacheName\":\"new-sl\",\"Engine\":\"valkey\"}"), ctx("old-sl"));

        assertTrue(serverlessProvisioner.hasReplacementUpdate(r));
        serverlessProvisioner.completeUpdate(r);
        verify(serverless).deleteServerlessCache("old-sl", null);
    }

    @Test
    void serverlessUpdateModifiesInPlaceDropsUserGroupAndReplacesTags() throws Exception {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        existing.setUserGroupId("team");
        existing.setArn("arn");
        existing.setStatus("available");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"updated",
                 "CacheUsageLimits":{"ECPUPerSecond":{"Maximum":4000}},
                 "Tags":[{"Key":"team","Value":"x"}]}
                """), ctx("sl"));

        ArgumentCaptor<ElastiCacheServerlessService.ModifyServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.ModifyServerlessCacheRequest.class);
        verify(serverless).modifyServerlessCache(request.capture());
        assertEquals(Boolean.TRUE, request.getValue().removeUserGroup());
        assertEquals("updated", request.getValue().description());
        assertEquals(4000, request.getValue().cacheUsageLimits().ecpuPerSecond().maximum());
        verify(serverless).replaceTags(eq("sl"), any());
        verify(serverless, never()).createServerlessCache(any());
    }

    private ServerlessCache existingWithSettings() {
        ServerlessCache existing = new ServerlessCache();
        existing.setServerlessCacheName("sl");
        existing.setArn("arn");
        existing.setStatus("available");
        existing.setDescription("old");
        existing.setSecurityGroupIds(List.of("sg-1"));
        existing.setUserGroupId("team");
        existing.setSnapshotRetentionLimit(7);
        existing.setDailySnapshotTime("05:00");
        existing.setCacheUsageLimits(new ServerlessCache.CacheUsageLimits(null,
                new ServerlessCache.EcpuPerSecond(null, 4000)));
        existing.setTags(new HashMap<>(Map.of("env", "dev")));
        return existing;
    }

    @Test
    void serverlessUpdateResetsLimitsAndSnapshotSettingsRemovedFromTheTemplate() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\"}"), ctx("sl"));

        ArgumentCaptor<ElastiCacheServerlessService.ModifyServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.ModifyServerlessCacheRequest.class);
        verify(serverless).modifyServerlessCache(request.capture());
        assertTrue(request.getValue().resetUnset());
        assertEquals(null, request.getValue().cacheUsageLimits());
        assertEquals(null, request.getValue().snapshotRetentionLimit());
        assertEquals(null, request.getValue().dailySnapshotTime());
    }

    @Test
    void failedTagUpdatePutsTheSettingsBack() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any()))
                .thenThrow(new AwsException("TagQuotaPerResourceExceeded", "too many", 400))
                .thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"new",
                 "Tags":[{"Key":"team","Value":"x"}]}
                """), ctx("sl")));

        ArgumentCaptor<ElastiCacheServerlessService.ModifyServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.ModifyServerlessCacheRequest.class);
        verify(serverless, times(2)).modifyServerlessCache(request.capture());
        ElastiCacheServerlessService.ModifyServerlessCacheRequest restore = request.getAllValues().get(1);
        assertEquals("old", restore.description());
        assertEquals(List.of("sg-1"), restore.securityGroupIds());
        assertEquals("team", restore.userGroupId());
        assertEquals(7, restore.snapshotRetentionLimit());
        assertEquals("05:00", restore.dailySnapshotTime());
        assertEquals(4000, restore.cacheUsageLimits().ecpuPerSecond().maximum());
        verify(serverless).replaceTags("sl", Map.of("env", "dev", "team", "x"));
    }

    @Test
    void aTagGivenOutsideTheStackStays() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenAnswer(call -> {
            existing.setTags(call.getArgument(1));
            return existing;
        });
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        String template = "{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"Tags\":[%s]}";

        serverlessProvisioner.provision(r, props(template.formatted("{\"Key\":\"team\",\"Value\":\"x\"}")), ctx("sl"));
        assertEquals(Map.of("env", "dev", "team", "x"), existing.getTags());
        serverlessProvisioner.completeUpdate(r);

        serverlessProvisioner.provision(r, props(template.formatted("")), ctx("sl"));
        assertEquals(Map.of("env", "dev"), existing.getTags());

        assertTrue(serverlessProvisioner.rollbackUpdate(r));
        assertEquals(Map.of("env", "dev", "team", "x"), existing.getTags());
    }

    @Test
    void settingsTheirCallerMayNotPutBackAreLeftToTheStack() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any()))
                .thenThrow(new AwsException("TagQuotaPerResourceExceeded", "too many", 400)).thenReturn(existing);

        ProvisionContexts.assertUndoIsLeftToTheStack(serverlessProvisioner,
                resource("AWS::ElastiCache::ServerlessCache", "Sl"), props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"new",
                 "Tags":[{"Key":"team","Value":"x"}]}
                """), ctx("sl"), calls -> verify(serverless, calls).modifyServerlessCache(
                        argThat(request -> "old".equals(request.description()))));
    }

    @Test
    void settingsThatCannotBePutBackAreLeftToTheStack() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing)
                .thenThrow(new AwsException("InvalidServerlessCacheStateFault", "not available", 400))
                .thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any()))
                .thenThrow(new AwsException("TagQuotaPerResourceExceeded", "too many", 400)).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");

        AwsException failure = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"new",
                 "Tags":[{"Key":"team","Value":"x"}]}
                """), ctx("sl")));

        assertEquals("too many", failure.getMessage());
        assertTrue(CfnHandlerWork.owesUndo(r));
        assertTrue(serverlessProvisioner.rollbackUpdate(r));
        verify(serverless, times(2)).modifyServerlessCache(argThat(request -> "old".equals(request.description())));
    }

    @Test
    void aCommittedInPlaceServerlessUpdateLeavesNoSnapshotForALaterRollback() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"new"}
                """), ctx("sl"));

        serverlessProvisioner.completeUpdate(r);
        r.getAttributes().remove(MovedTags.SNAPSHOT_ATTR);

        assertFalse(serverlessProvisioner.rollbackUpdate(r),
                "the commit spent the snapshot, so a later rollback has nothing to undo");
        verify(serverless, times(1)).modifyServerlessCache(any());
    }

    @Test
    void rollbackOfAnInPlaceServerlessUpdateRestoresThePriorSettings() throws Exception {
        ServerlessCache existing = existingWithSettings();
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ServerlessCache", "Sl");
        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","Description":"new"}
                """), ctx("sl"));

        assertTrue(serverlessProvisioner.rollbackUpdate(r));

        ArgumentCaptor<ElastiCacheServerlessService.ModifyServerlessCacheRequest> request =
                ArgumentCaptor.forClass(ElastiCacheServerlessService.ModifyServerlessCacheRequest.class);
        verify(serverless, times(2)).modifyServerlessCache(request.capture());
        assertEquals("old", request.getAllValues().get(1).description());
        serverlessProvisioner.clearUpdate(r);
        assertTrue(r.getAttributes().keySet().stream().noneMatch(k -> k.contains("ServerlessCacheUpdateSnapshot")));
    }

    private static final String SERVERLESS = "AWS::ElastiCache::ServerlessCache";
    private static final String CREATE_SNAPSHOT = "elasticache:CreateServerlessCacheSnapshot";

    private ServerlessCache named(String name) {
        ServerlessCache cache = new ServerlessCache();
        cache.setServerlessCacheName(name);
        cache.setArn("arn");
        cache.setStatus("available");
        return cache;
    }

    private StackResource createdWithFinalSnapshot(String name, String finalSnapshotName) throws Exception {
        when(serverless.createServerlessCache(any())).thenReturn(named(name));
        StackResource r = resource(SERVERLESS, "Sl");
        String snapshot = finalSnapshotName == null ? "" : ",\"FinalSnapshotName\":\"" + finalSnapshotName + "\"";
        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"" + name
                + "\",\"Engine\":\"valkey\"" + snapshot + "}"), ctx(null));
        return r;
    }

    @Test
    void theStackDeleteTakesTheFinalSnapshotTheTemplateNames() throws Exception {
        // Catches: the cache deleted by the stack with no snapshot, though the template asked for one.
        StackResource r = createdWithFinalSnapshot("sl", "Final-One");

        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("sl", "final-one");
    }

    @Test
    void aStackDeleteWithoutAFinalSnapshotNameTakesNone() throws Exception {
        StackResource r = createdWithFinalSnapshot("sl", null);

        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("sl", null);
        assertEquals(Map.of(), serverlessProvisioner.deleteRequests(r, "us-east-1"));
    }

    @Test
    void aBlankFinalSnapshotNameTakesNone() throws Exception {
        StackResource r = createdWithFinalSnapshot("sl", "  ");

        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("sl", null);
    }

    @Test
    void theStackDeleteAsksToCreateTheSnapshotItWillTake() throws Exception {
        // Catches: a role that may delete the cache but not create a snapshot deleting it anyway.
        StackResource r = createdWithFinalSnapshot("sl", "Final-One");

        Map<String, JsonNode> asks = serverlessProvisioner.deleteRequests(r, "us-east-1");

        assertEquals(List.of(CREATE_SNAPSHOT), List.copyOf(asks.keySet()));
        assertEquals("sl", asks.get(CREATE_SNAPSHOT).path("ServerlessCacheName").asString());
        assertEquals("final-one", asks.get(CREATE_SNAPSHOT).path("ServerlessCacheSnapshotName").asString());
    }

    @Test
    void aFinalSnapshotThatCannotBeTakenFailsTheDeleteAndTheCacheStays() throws Exception {
        // Catches: a failed snapshot treated as an already-deleted cache, so the stack reports the cache gone.
        StackResource r = createdWithFinalSnapshot("sl", "final-one");
        when(serverless.deleteServerlessCache("sl", "final-one")).thenThrow(
                new AwsException("InvalidServerlessCacheStateFault", "cannot snapshot", 400));

        AwsException failure = assertThrows(AwsException.class, () -> serverlessProvisioner.delete(r, "us-east-1"));

        assertEquals("InvalidServerlessCacheStateFault", failure.getErrorCode());
        assertEquals("sl", r.getPhysicalId());
    }

    @Test
    void aCacheAlreadyGoneIsStillToleratedByTheStackDelete() throws Exception {
        StackResource r = createdWithFinalSnapshot("sl", "final-one");
        when(serverless.deleteServerlessCache("sl", "final-one")).thenThrow(
                new AwsException("ServerlessCacheNotFoundFault", "gone", 404));

        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("sl", "final-one");
    }

    @Test
    void aFinalSnapshotNameOverTheLimitIsRefusedBeforeTheCacheIsMade() throws Exception {
        StackResource r = resource(SERVERLESS, "Sl");

        AwsException refused = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r, props(
                "{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"FinalSnapshotName\":\""
                        + "x".repeat(256) + "\"}"), ctx(null)));

        assertEquals("ValidationException", refused.getErrorCode());
        verify(serverless, never()).createServerlessCache(any());
    }

    @Test
    void theUndoOfACreateOrReplacementTakesNoFinalSnapshot() throws Exception {
        // The rollback and the cleanup after a failed replacement delete by id alone.
        createdWithFinalSnapshot("sl", "final-one");

        serverlessProvisioner.delete(SERVERLESS, "sl", "us-east-1");

        verify(serverless).deleteServerlessCache("sl", null);
    }

    @Test
    void aReplacementAsksForTheDisplacedCachesSnapshotBeforeMakingTheNewCache() throws Exception {
        // Catches: the displaced cache snapshotted in the cleanup for a role that may not create a snapshot.
        StackResource r = createdWithFinalSnapshot("old-sl", "Old-Final");
        clearInvocations(serverless);
        when(serverless.createServerlessCache(any())).thenReturn(named("new-sl"));
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        ProvisionContext update = asking(work, "old-sl", null);

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"new-sl\",\"Engine\":\"valkey\"}"),
                update);

        ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(work, serverless);
        order.verify(work).requireCall(eq(r), eq(CREATE_SNAPSHOT), body.capture(), any(ProvisionContext.class),
                eq(false));
        order.verify(serverless).createServerlessCache(any());
        assertEquals("old-sl", body.getValue().path("ServerlessCacheName").asString());
        assertEquals("old-final", body.getValue().path("ServerlessCacheSnapshotName").asString());
    }

    @Test
    void aReplacementWhoseSnapshotIsRefusedMakesNoNewCache() throws Exception {
        StackResource r = createdWithFinalSnapshot("old-sl", "old-final");
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        doThrow(new AwsException("AccessDenied", "not allowed", 403)).when(work)
                .requireCall(any(), eq(CREATE_SNAPSHOT), any(), any(), eq(false));

        AwsException refused = assertThrows(AwsException.class, () -> serverlessProvisioner.provision(r, props(
                "{\"ServerlessCacheName\":\"new-sl\",\"Engine\":\"valkey\"}"), asking(work, "old-sl", null)));

        assertEquals("AccessDenied", refused.getErrorCode());
        verify(serverless, times(1)).createServerlessCache(any());
        assertEquals("old-sl", r.getPhysicalId());
    }

    @Test
    void aReplacementThatRetainsTheOldCacheAsksNoSnapshot() throws Exception {
        StackResource r = createdWithFinalSnapshot("old-sl", "old-final");
        when(serverless.createServerlessCache(any())).thenReturn(named("new-sl"));
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"new-sl\",\"Engine\":\"valkey\"}"),
                asking(work, "old-sl", "Retain"));

        verify(work, never()).requireCall(any(), any(), any(), any(), eq(false));
    }

    @Test
    void aFirstCreateAsksNoSnapshot() throws Exception {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        when(serverless.createServerlessCache(any())).thenReturn(named("sl"));

        serverlessProvisioner.provision(resource(SERVERLESS, "Sl"), props(
                "{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\",\"FinalSnapshotName\":\"f\"}"),
                asking(work, null, null));

        verify(work, never()).requireCall(any(), any(), any(), any(), eq(false));
    }

    @Test
    void aReplacedCacheIsDeletedWithItsOwnFinalSnapshotAndTheNewOneWithItsOwn() throws Exception {
        // Catches: the displaced cache deleted with the new cache's snapshot name, or with none.
        StackResource previous = createdWithFinalSnapshot("old-sl", "Old-Final");
        when(serverless.createServerlessCache(any())).thenReturn(named("new-sl"));

        StackResource r = ProvisionContexts.provisionUpdate(serverlessProvisioner, previous, props("""
                {"ServerlessCacheName":"new-sl","Engine":"valkey","FinalSnapshotName":"New-Final"}
                """), ctx("old-sl"));
        assertTrue(serverlessProvisioner.hasReplacementUpdate(r));
        serverlessProvisioner.completeUpdate(r);
        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("old-sl", "old-final");
        verify(serverless).deleteServerlessCache("new-sl", "new-final");
    }

    @Test
    void anInPlaceUpdateChangesAndRemovesTheFinalSnapshotName() throws Exception {
        StackResource r = createdWithFinalSnapshot("sl", "first");
        ServerlessCache existing = named("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);

        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","FinalSnapshotName":"Second"}
                """), ctx("sl"));
        serverlessProvisioner.delete(r, "us-east-1");
        verify(serverless).deleteServerlessCache("sl", "second");

        serverlessProvisioner.provision(r, props("{\"ServerlessCacheName\":\"sl\",\"Engine\":\"valkey\"}"),
                ctx("sl"));
        serverlessProvisioner.delete(r, "us-east-1");
        verify(serverless).deleteServerlessCache("sl", null);
        assertEquals(Map.of(), serverlessProvisioner.deleteRequests(r, "us-east-1"));
        assertTrue(r.getAttributes().keySet().stream().noneMatch(k -> k.contains("FinalSnapshots")));
    }

    @Test
    void rollbackOfAnInPlaceUpdateRestoresThePriorFinalSnapshotName() throws Exception {
        // Catches: a rolled-back update leaving the new name, so the delete takes a snapshot the old template never named.
        StackResource r = createdWithFinalSnapshot("sl", "first");
        ServerlessCache existing = named("sl");
        when(serverless.getServerlessCache("sl")).thenReturn(existing);
        when(serverless.modifyServerlessCache(any())).thenReturn(existing);
        when(serverless.replaceTags(eq("sl"), any())).thenReturn(existing);
        serverlessProvisioner.provision(r, props("""
                {"ServerlessCacheName":"sl","Engine":"valkey","FinalSnapshotName":"Second"}
                """), ctx("sl"));

        assertTrue(serverlessProvisioner.rollbackUpdate(r));
        serverlessProvisioner.delete(r, "us-east-1");

        verify(serverless).deleteServerlessCache("sl", "first");
        assertTrue(r.getAttributes().keySet().stream().noneMatch(k -> k.contains("ServerlessCacheUpdateSnapshot")));
    }
}
