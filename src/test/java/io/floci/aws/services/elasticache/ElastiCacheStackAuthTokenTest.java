package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnReplacement;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Which AUTH tokens a replication group takes after a stack has changed its {@code AuthToken}, asked of what
 * the group's proxy asks for each client:
 * https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-elasticache-replicationgroup.html
 */
class ElastiCacheStackAuthTokenTest {

    private static final String GROUP = "AWS::ElastiCache::ReplicationGroup";
    private static final String FIRST = "first-token-0123456789";
    private static final String SECOND = "second-token-0123456789";
    private static final String THIRD = "third-token-0123456789";
    private static final String NAMED = "\"ReplicationGroupId\":\"sessions\",";
    private static final String ENCRYPTED = "\"TransitEncryptionEnabled\":true";
    private static final String ALLOW = """
            {"Statement": {"Effect": "Allow", "Resource": "*", "Action": "%s"%s}}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElastiCacheServiceFixture fixture = new ElastiCacheServiceFixture();
    private final ElastiCacheCfnProvisioner provisioner =
            new ElastiCacheCfnProvisioner(fixture.service, mock(ElastiCacheMemcachedService.class),
                    mock(ElastiCacheKeyAccess.class), mock(CfnOperationCaller.class));

    // Catches: a stack that reports another token while the group goes on taking the former one alone.
    @Test
    void theTokenOfTheNewTemplateIsTakenBesideTheOneBeforeIt() {
        String id = create("", token(FIRST));

        done(update(id, token(FIRST), token(SECOND)));
        requireTokens(id, List.of(FIRST, SECOND), List.of(THIRD));

        done(update(id, token(SECOND), token(THIRD)));
        requireTokens(id, List.of(SECOND, THIRD), List.of(FIRST));
    }

    // Catches: a token of an update that failed and still opens the group afterwards.
    @Test
    void anUpdateThatIsRolledBackLeavesTheFormerTokenAlone() {
        String id = create("", token(FIRST));
        StackResource resource = done(update(id, token(FIRST), token(SECOND)));
        requireTokens(id, List.of(FIRST, SECOND), List.of());

        assertTrue(provisioner.rollbackUpdate(resource));
        requireTokens(id, List.of(FIRST), List.of(SECOND));
        assertTrue(provisioner.rollbackUpdate(resource));
        requireTokens(id, List.of(FIRST), List.of(SECOND));
    }

    @Test
    void aRotationThatWasUnderWayIsPutBackToo() {
        String id = create("", token(FIRST));
        fixture.service.modifyReplicationGroup(id, null, null, false, AuthTokenUpdate.of(SECOND, "ROTATE"),
                ReplicationGroupSettings.unchanged(), null, null);

        StackResource resource = done(update(id, token(FIRST), token(THIRD)));
        requireTokens(id, List.of(SECOND, THIRD), List.of(FIRST));

        assertTrue(provisioner.rollbackUpdate(resource));
        requireTokens(id, List.of(FIRST, SECOND), List.of(THIRD));
    }

    @Test
    void aTokenThatTheUpdateLeavesIsNotWritten() {
        String id = create("", token(FIRST));
        fixture.service.modifyReplicationGroup(id, null, null, false, AuthTokenUpdate.of(SECOND, "ROTATE"),
                ReplicationGroupSettings.unchanged(), null, null);

        StackResource resource = done(update(id, token(FIRST), token(FIRST) + ",\"SnapshotRetentionLimit\":3"));
        assertEquals(3, fixture.service.getReplicationGroup(id).getSnapshotRetentionLimit());
        requireTokens(id, List.of(FIRST, SECOND), List.of(THIRD));

        assertTrue(provisioner.rollbackUpdate(resource));
        requireTokens(id, List.of(FIRST, SECOND), List.of(THIRD));
    }

    // Catches: a group that loses its data, or is open to everyone, once its template drops the token.
    @ParameterizedTest
    @ValueSource(strings = {ENCRYPTED, ENCRYPTED + ",\"AuthToken\":\"\""})
    void aGroupWhoseTemplateDropsTheTokenKeepsItWithAWarning(String after) {
        for (String name : List.of(NAMED, "")) {
            String id = create(name, token(FIRST));

            List<String> warnings = LogCapture.formattedFromThisThread(ElastiCacheCfnProvisioner.class, () -> {
                StackResource resource = done(update(id, name + token(FIRST),
                        name + after + ",\"SnapshotRetentionLimit\":3"));
                assertEquals(id, resource.getPhysicalId());
                assertFalse(provisioner.hasReplacementUpdate(resource));
                requireTokens(id, List.of(FIRST), List.of(SECOND));
                assertEquals(3, fixture.service.getReplicationGroup(id).getSnapshotRetentionLimit());

                assertTrue(provisioner.rollbackUpdate(resource));
                requireTokens(id, List.of(FIRST), List.of(SECOND));
            });

            assertEquals(List.of("ElastiCache replication group " + id + ": in-place modification is not supported, "
                    + "changes to AuthToken are ignored"), warnings);
        }
    }

    @Test
    void aTokenForAGroupWithoutOneReplacesIt() {
        String id = create("", ENCRYPTED);
        StackResource replaced = done(update(id, ENCRYPTED, token(FIRST)));
        assertNotEquals(id, replaced.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        requireTokens(replaced.getPhysicalId(), List.of(FIRST), List.of(SECOND));

        String named = create(NAMED, ENCRYPTED);
        StackResource refused = update(named, NAMED + ENCRYPTED, NAMED + token(FIRST));
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("requires a new ReplicationGroupId"), refused.getStatusReason());
    }

    /** The parameters of the two templates are resolved by then, and a blank token is none. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"-, a-token, true", "'', a-token, true", "a-token, -, false",
        "a-token, '', false", "a-token, another-token, false", "'', -, false", "-, '', false"})
    void onlyATokenThatIsAddedReplacesTheGroup(String before, String after, boolean replaces) {
        Map<String, CfnReplacement> replacements = provisioner.conditionalReplacements(GROUP, properties(before),
                properties(after));

        assertEquals(replaces ? CfnReplacement.ALWAYS : null, replacements.get("AuthToken"));
    }

    // Catches: a group that never had a token and loses its data once its template no longer says so with a blank one.
    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "{\"Fn::Join\":[\"\",[]]}"})
    void aGroupWithoutATokenStaysWhenItsTemplateDropsABlankOne(String blank) {
        String template = ENCRYPTED + ",\"AuthToken\":" + blank;
        for (String name : List.of(NAMED, "")) {
            String id = create(name, template);

            StackResource dropped = done(update(id, name + template, name + ENCRYPTED));
            StackResource added = done(update(id, name + ENCRYPTED, name + template));

            assertEquals(List.of(id, id), List.of(dropped.getPhysicalId(), added.getPhysicalId()));
            assertFalse(provisioner.hasReplacementUpdate(dropped) || provisioner.hasReplacementUpdate(added));
        }
    }

    @Test
    void aChangeThatTheGroupCannotTakeFailsAndChangesNothing() {
        String id = create("", token(FIRST));

        for (String after : List.of(token("too-short"), token(SECOND) + ",\"TransitEncryptionMode\":\"preferred\"")) {
            StackResource refused = update(id, token(FIRST), after + ",\"SnapshotRetentionLimit\":3");
            assertEquals("CREATE_FAILED", refused.getStatus());
            requireTokens(id, List.of(FIRST), List.of(SECOND, "too-short"));
            assertEquals(0, fixture.service.getReplicationGroup(id).getSnapshotRetentionLimit());
        }
    }

    /** What a policy says of the requests with a token holds for the one of the stack. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        "elasticache:ModifyReplicationGroup | true | true", "elasticache:ModifyReplicationGroup | - | true",
        "elasticache:ModifyReplicationGroup | false | false", "elasticache:CreateReplicationGroup | - | false"})
    void onlyACallerWhoMayChangeTheTokenDoes(String action, String withToken, boolean allowed) {
        String id = create("", token(FIRST));
        CfnResourceAccess access = CfnResourceAccesses.enforcing(ALLOW.formatted(action, withToken == null ? ""
                : ", \"Condition\": {\"Bool\": {\"elasticache:AuthTokenEnabled\": \"" + withToken + "\"}}"));

        StackResource resource = update(access, id, Map.of(), token(FIRST), token(SECOND), null);

        if (allowed) {
            done(resource);
            requireTokens(id, List.of(FIRST, SECOND), List.of());
        } else {
            assertEquals("AccessDenied", resource.getErrorCode(), resource.getStatusReason());
            requireTokens(id, List.of(FIRST), List.of(SECOND));
        }
    }

    // Catches: a group that loses its data, or cannot be updated any more, once an update that failed to add the token
    // is given up. The engine names what that update left beside what the group had before.
    @Test
    void theUpdateAfterOneThatFailedToAddTheTokenLeavesTheGroup() {
        String id = create(NAMED, ENCRYPTED);
        String before = NAMED + token(FIRST);

        StackResource resource = done(update(CfnResourceAccesses.unchecked(), id,
                Map.of("__FlociHandlerUndoOwed", "true"), before, NAMED + ENCRYPTED,
                PropertyChanges.between(GROUP, true, group(before), group(NAMED + ENCRYPTED))
                        .withMoved(change -> true)));

        assertEquals(id, resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
        requireTokens(id, List.of(), List.of(FIRST));
    }

    private static String token(String token) {
        return ENCRYPTED + ",\"AuthToken\":\"" + token + "\"";
    }

    private JsonNode group(String properties) {
        return mapper.readTree("{\"ReplicationGroupDescription\":\"sessions\"," + properties + "}");
    }

    private JsonNode properties(String token) {
        return token == null ? mapper.createObjectNode() : mapper.createObjectNode().put("AuthToken", token);
    }

    /** Creates the group and returns its id. */
    private String create(String name, String properties) {
        return done(provision(CfnResourceAccesses.unchecked(), null, Map.of(), null, name + properties, null))
                .getPhysicalId();
    }

    private StackResource update(String id, String before, String after) {
        return update(CfnResourceAccesses.unchecked(), id, Map.of(), before, after, null);
    }

    private StackResource update(CfnResourceAccess access, String id, Map<String, String> attributes, String before,
                                 String after, PropertyChanges changes) {
        return provision(access, id, attributes, group(before), after, changes);
    }

    private StackResource provision(CfnResourceAccess access, String id, Map<String, String> attributes,
                                    JsonNode before, String after, PropertyChanges changes) {
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(provisioner)), mock(CfnDynamicReferences.class), null,
                access);
        return dispatcher.provision("Cache", GROUP, group(after), CloudFormationTemplateEngine.standalone(
                "000000000000", "us-east-1", "my-stack", mapper, value -> value), "us-east-1", "000000000000",
                "my-stack", id, attributes, event -> { }, before, changes);
    }

    private static StackResource done(StackResource resource) {
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        return resource;
    }

    private void requireTokens(String id, List<String> taken, List<String> refused) {
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> asked =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(fixture.proxyManager).startProxy(eq(id), any(), anyInt(), anyString(), anyInt(), asked.capture());
        for (String token : taken) {
            assertTrue(asked.getValue().validatePassword(null, token), token);
        }
        for (String token : refused) {
            assertFalse(asked.getValue().validatePassword(null, token), token);
        }
    }
}
