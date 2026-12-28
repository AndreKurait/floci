package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.CacheParameterGroup;
import software.amazon.awssdk.services.elasticache.model.CacheParameterGroupNotFoundException;
import software.amazon.awssdk.services.elasticache.model.Parameter;
import software.amazon.awssdk.services.elasticache.model.ParameterNameValue;
import software.amazon.awssdk.services.elasticache.model.Tag;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Cache parameter groups in a stack, read through the AWS SDK. */
@QuarkusTest
class CloudFormationElastiCacheParameterGroupIntegrationTest {

    private static final String BEFORE = "\"Description\": \"before\", \"Properties\": {\"timeout\": \"10\","
            + "\"maxmemory-policy\": \"allkeys-lru\"}, \"Tags\": [{\"Key\": \"stage\", \"Value\": \"old\"},"
            + "{\"Key\": \"dropped\", \"Value\": \"x\"}]";
    private static final String AFTER = "\"Description\": \"after\", \"Properties\": {\"timeout\": \"20\","
            + "\"tcp-keepalive\": \"60\"}, \"Tags\": [{\"Key\": \"stage\", \"Value\": \"new\"}]";

    // Two hyphens in a row, which a stack name may have and a parameter group's name may not.
    private final String stackName = "Cfn--params-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private ElastiCacheClient elastiCache;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        elastiCache = AwsTestClients.create(ElastiCacheClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        elastiCache.close();
        cfn.close();
    }

    @Test
    void aParameterGroupIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template("redis7", BEFORE, ""), "CREATE_COMPLETE");
        String name = CfnStackWaits.output(stack, "Ref");
        assertThat(name, startsWith("cfn-params-"));
        assertEquals(name, CfnStackWaits.output(stack, "Name"));
        assertGroup(name, "before", Map.of("timeout", "10", "maxmemory-policy", "allkeys-lru"),
                Map.of("stage", "old", "dropped", "x"));
        elastiCache.modifyCacheParameterGroup(request -> request.cacheParameterGroupName(name).parameterNameValues(
                ParameterNameValue.builder().parameterName("databases").parameterValue("4").build()));
        Map<String, String> before = Map.of("timeout", "10", "maxmemory-policy", "allkeys-lru", "databases", "4");

        CfnStackWaits.updateStack(cfn, stackName, template("redis7", AFTER, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertGroup(name, "before", before, Map.of("stage", "old", "dropped", "x"));

        CfnStackWaits.updateStack(cfn, stackName, template("redis7", AFTER, ""), "UPDATE_COMPLETE");
        assertGroup(name, "after", Map.of("timeout", "20", "tcp-keepalive", "60", "databases", "4"),
                Map.of("stage", "new"));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                template("valkey8", AFTER, ""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(name, replacement);
        assertEquals("valkey8", group(replacement).cacheParameterGroupFamily());
        assertThrows(CacheParameterGroupNotFoundException.class, () -> group(name));

        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(CacheParameterGroupNotFoundException.class, () -> group(replacement));
    }

    @Test
    void anUpdateOfAnotherPropertyLeavesTheTags() {
        String name = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template("redis7", BEFORE, ""),
                "CREATE_COMPLETE"), "Ref");
        String arn = group(name).arn();
        elastiCache.addTagsToResource(request -> request.resourceName(arn)
                .tags(Tag.builder().key("stage").value("outside").build()));
        elastiCache.removeTagsFromResource(request -> request.resourceName(arn).tagKeys("dropped"));
        Map<String, String> parameters = Map.of("timeout", "10", "maxmemory-policy", "allkeys-lru");
        String described = BEFORE.replace("before", "described");

        CfnStackWaits.updateStack(cfn, stackName,
                template("redis7", described, CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertGroup(name, "before", parameters, Map.of("stage", "outside"));

        CfnStackWaits.updateStack(cfn, stackName, template("redis7", described, ""), "UPDATE_COMPLETE");
        assertGroup(name, "described", parameters, Map.of("stage", "outside"));

        CfnStackWaits.updateStack(cfn, stackName, template("redis7", AFTER, ""), "UPDATE_COMPLETE");
        assertGroup(name, "after", Map.of("timeout", "20", "tcp-keepalive", "60"), Map.of("stage", "new"));
        CfnStackWaits.deleteStack(cfn, stackName);
    }

    @Test
    void anUpdateOfTheTagsLeavesTheParameters() {
        String name = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template("redis7", BEFORE, ""),
                "CREATE_COMPLETE"), "Ref");
        elastiCache.modifyCacheParameterGroup(request -> request.cacheParameterGroupName(name).parameterNameValues(
                ParameterNameValue.builder().parameterName("timeout").parameterValue("30").build()));
        Map<String, String> parameters = Map.of("timeout", "30", "maxmemory-policy", "allkeys-lru");
        String tagged = BEFORE.replace("old", "new");

        CfnStackWaits.updateStack(cfn, stackName,
                template("redis7", tagged, CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertGroup(name, "before", parameters, Map.of("stage", "old", "dropped", "x"));

        CfnStackWaits.updateStack(cfn, stackName, template("redis7", tagged, ""), "UPDATE_COMPLETE");
        assertGroup(name, "before", parameters, Map.of("stage", "new", "dropped", "x"));
        CfnStackWaits.deleteStack(cfn, stackName);
    }

    private void assertGroup(String name, String description, Map<String, String> parameters,
                             Map<String, String> tags) {
        CacheParameterGroup group = group(name);
        assertEquals("redis7", group.cacheParameterGroupFamily());
        assertEquals(description, group.description());
        assertEquals(parameters, elastiCache.describeCacheParameters(request -> request.cacheParameterGroupName(name))
                .parameters().stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue)));
        assertEquals(tags, elastiCache.listTagsForResource(request -> request.resourceName(group.arn())).tagList()
                .stream().collect(Collectors.toMap(Tag::key, Tag::value)));
    }

    private CacheParameterGroup group(String name) {
        return elastiCache.describeCacheParameterGroups(request -> request.cacheParameterGroupName(name))
                .cacheParameterGroups().getFirst();
    }

    private static String template(String family, String properties, String more) {
        return """
                {"Resources": {"It": {"Type": "AWS::ElastiCache::ParameterGroup",
                    "Properties": {"CacheParameterGroupFamily": "%s", %s}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "It"}},
                    "Name": {"Value": {"Fn::GetAtt": ["It", "CacheParameterGroupName"]}}}}"""
                .formatted(family, properties, more);
    }
}
