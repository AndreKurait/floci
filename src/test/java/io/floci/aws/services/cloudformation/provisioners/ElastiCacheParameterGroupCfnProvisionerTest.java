package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The calls {@code AWS::ElastiCache::ParameterGroup} makes to ElastiCache. */
class ElastiCacheParameterGroupCfnProvisionerTest {

    private static final String TYPE = "AWS::ElastiCache::ParameterGroup";

    private final ElastiCacheService cache = mock(ElastiCacheService.class);
    private final ElastiCacheParameterGroupCfnProvisioner provisioner =
            new ElastiCacheParameterGroupCfnProvisioner(cache);

    @Test
    void parameterGroupIsCreatedUnderAGeneratedNameWithItsParameters() {
        StackResource r = ProvisionContexts.resource(TYPE, "Params");

        provisioner.provision(r, props("""
                {"CacheParameterGroupFamily":"valkey8","Description":"d",
                 "Properties":{"maxmemory-policy":"allkeys-lru","timeout":30},
                 "Tags":[{"Key":"env","Value":"test"}]}
                """), ProvisionContexts.standalone(null, null));

        String name = r.getPhysicalId();
        assertTrue(name.startsWith("my-stack-params-"), name);
        assertEquals(name, r.getAttributes().get("CacheParameterGroupName"));
        verify(cache).createCacheParameterGroup(name, "valkey8", "d", Map.of("env", "test"));
        verify(cache).modifyCacheParameterGroup(name, Map.of("maxmemory-policy", "allkeys-lru", "timeout", "30"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Description\":\"d\"}", "{\"CacheParameterGroupFamily\":\"valkey8\"}"})
    void parameterGroupWithoutItsRequiredPropertiesIsRejected(String json) {
        StackResource r = ProvisionContexts.resource(TYPE, "Params");

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props(json), ProvisionContexts.standalone(null, null)));

        assertEquals("ValidationException", error.getErrorCode());
        verify(cache, never()).createCacheParameterGroup(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"timeout\"", "{\"timeout\":[30]}"})
    void parameterGroupPropertiesThatAreNotAMapOfStringsAreRejected(String properties) {
        StackResource r = ProvisionContexts.resource(TYPE, "Params");
        JsonNode template = props("{\"CacheParameterGroupFamily\":\"valkey8\",\"Description\":\"d\",\"Properties\":"
                + properties + "}");

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(r, template, ProvisionContexts.standalone(null, null)));

        assertEquals("AWS::ElastiCache::ParameterGroup Properties must be a map of strings", error.getMessage());
        verify(cache, never()).createCacheParameterGroup(any(), any(), any(), any());
    }

    // Catches: a stack that was taken with such a value and can no longer be updated.
    @Test
    void parametersThatAreNoMapOfStringsAreRefusedOnlyWhereTheUpdateChangesThem() {
        String held = "{\"CacheParameterGroupFamily\":\"valkey8\",\"Description\":\"old\",\"Properties\":\"timeout\"}";
        when(cache.requireParameterGroup("pg")).thenReturn(new CacheParameterGroup("pg", "valkey8", "old"));

        update(held, held.replace("old", "new"));

        verify(cache).updateCacheParameterGroup("pg", "new", Map.of(), Set.of());

        assertEquals("AWS::ElastiCache::ParameterGroup Properties must be a map of strings",
                assertThrows(AwsException.class, () -> update(held, held.replace("timeout", "databases"))).getMessage());
    }

    @Test
    void parameterGroupUpdateIsInPlaceAndRollsBackToThePriorSettings() {
        CacheParameterGroup existing = new CacheParameterGroup("pg", "valkey8", "old");
        existing.setParameters(Map.of("timeout", "30"));
        existing.setTags(Map.of("env", "old"));
        when(cache.requireParameterGroup("pg")).thenReturn(existing);

        StackResource r = update("""
                {"CacheParameterGroupFamily":"valkey8","Description":"old","Properties":{"timeout":30}}""",
                "{\"CacheParameterGroupFamily\":\"valkey8\",\"Description\":\"new\"}");

        assertEquals("pg", r.getPhysicalId());
        verify(cache, never()).createCacheParameterGroup(any(), any(), any(), any());
        verify(cache).updateCacheParameterGroup("pg", "new", Map.of(), Set.of("timeout"));

        doThrow(new AwsException("InternalFailure", "not now", 500)).doNothing().when(cache)
                .updateCacheParameterGroup("pg", "old", Map.of("timeout", "30"), Set.of());
        assertEquals("not now", assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)).getMessage());
        assertTrue(provisioner.rollbackUpdate(r), "a retry still has the prior settings");
        verify(cache, times(2)).updateCacheParameterGroup("pg", "old", Map.of("timeout", "30"), Set.of());
    }

    @Test
    void parameterGroupThatWasAStubIsCreatedOnTheNextUpdate() {
        String template = "{\"CacheParameterGroupFamily\":\"valkey8\",\"Description\":\"d\"}";
        String stubId = "Params-01234567";
        StackResource stub = ProvisionContexts.resource(TYPE, "Params");
        stub.setPhysicalId(stubId);
        stub.getAttributes().put("Arn", "arn:aws:stub:::Params");

        StackResource r = ProvisionContexts.provisionUpdate(provisioner, stub, props(template),
                ProvisionContexts.changing(TYPE, stubId, props(template), props(template)));

        String name = r.getPhysicalId();
        assertTrue(name.startsWith("my-stack-params-"), name);
        assertEquals(name, r.getAttributes().get("CacheParameterGroupName"));
        verify(cache).createCacheParameterGroup(name, "valkey8", "d", Map.of());
        provisioner.completeUpdate(r);
        verify(cache, never()).deleteCacheParameterGroup(any());
    }

    @Test
    void changedParameterGroupFamilyReplacesTheGroup() {
        String before = "{\"CacheParameterGroupFamily\":\"valkey7\",\"Description\":\"d\"}";
        String after = "{\"CacheParameterGroupFamily\":\"valkey8\",\"Description\":\"d\"}";
        StackResource old = ProvisionContexts.resource(TYPE, "Params");
        old.setPhysicalId("old-pg");

        StackResource r = ProvisionContexts.provisionUpdate(provisioner, old, props(after),
                ProvisionContexts.changing(TYPE, "old-pg", props(before), props(after)));

        assertNotEquals("old-pg", r.getPhysicalId());
        verify(cache).createCacheParameterGroup(r.getPhysicalId(), "valkey8", "d", Map.of());
        assertEquals("old-pg", provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r);
        verify(cache).deleteCacheParameterGroup("old-pg");
    }

    private StackResource update(String before, String after) {
        StackResource r = ProvisionContexts.resource(TYPE, "Params");
        r.setPhysicalId("pg");
        provisioner.provision(r, props(after),
                ProvisionContexts.changing(TYPE, "pg", props(before), props(after)));
        return r;
    }
}
