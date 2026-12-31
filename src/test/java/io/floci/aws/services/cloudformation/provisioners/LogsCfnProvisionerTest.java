package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupKeyAuthorizer;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::Logs::LogGroup}, whose provision body is also its update path: it decides between
 * reconciling in place and replacing, from the prior physical id and the recorded name mode.
 */
class LogsCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String STACK = "my-stack";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:g";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"delivery.logs.amazonaws.com\"},"
            + "\"Action\":[\"logs:CreateLogStream\",\"logs:PutLogEvents\"],\"Resource\":\"*\"}]}";
    private static final String WITH_POLICY = "{\"LogGroupName\": \"g\", \"ResourcePolicyDocument\": " + POLICY + "}";
    private static final String WITHOUT_POLICY = "{\"LogGroupName\": \"g\"}";
    private static final String OLD_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String INDEX = "{\"Fields\":[\"RequestId\"]}";
    private static final String OLD_INDEX = "{\"FieldsV2\":{\"status\":{\"type\":\"FACET\"}}}";
    private static final String WITH_INDEX = "{\"LogGroupName\": \"g\", \"FieldIndexPolicies\": [" + INDEX + "]}";
    private static final String WITH_OLD_INDEX = "{\"LogGroupName\": \"g\", \"FieldIndexPolicies\": ["
            + OLD_INDEX + "]}";

    private CloudWatchLogsService logs;
    private LogGroupKeyAuthorizer keys;
    private LogsCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;

    @BeforeEach
    void setUp() {
        logs = mock(CloudWatchLogsService.class);
        keys = mock(LogGroupKeyAuthorizer.class);
        provisioner = new LogsCfnProvisioner(logs, keys);
        engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(engine.resolveNodeStrict(any())).thenAnswer(i -> i.getArgument(0));
        when(logs.listTagsLogGroup(anyString(), anyString())).thenReturn(Map.of());
        when(logs.buildArn("g", REGION)).thenReturn(GROUP_ARN);
    }

    /** Provisions as a create (no prior physical id) or an update (prior id and attributes). */
    private StackResource provision(String json, String priorPhysicalId, Map<String, String> attrs) {
        return provision(json, priorPhysicalId, attrs, null);
    }

    private StackResource provision(String json, String priorPhysicalId, Map<String, String> attrs,
                                    String priorJson) {
        StackResource r = resource(priorPhysicalId, attrs);
        provisioner.provision(r, props(json), new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK,
                priorPhysicalId, event -> { }, priorJson == null ? null : props(priorJson)));
        return r;
    }

    /** An update through the dispatcher, which records the replacement. */
    private StackResource provisionUpdate(String json, String id, Map<String, String> attrs, String priorJson) {
        return ProvisionContexts.provisionUpdate(provisioner, resource(id, attrs), props(json),
                new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, id, event -> { }, props(priorJson)));
    }

    private StackResource resource(String physicalId, Map<String, String> attrs) {
        StackResource r = new StackResource();
        r.setLogicalId("LogGroup");
        r.setResourceType("AWS::Logs::LogGroup");
        r.setPhysicalId(physicalId);
        r.setAttributes(new HashMap<>(attrs));
        return r;
    }

    @Test
    void createUsesTheExplicitNameAndSetsTheArn() {
        StackResource r = provision("""
                {"LogGroupName": "/aws/app"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("/aws/app"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        assertEquals("/aws/app", r.getPhysicalId(), "Ref is the log group name");
        assertEquals("arn:aws:logs:us-east-1:000000000000:log-group:/aws/app:*",
                r.getAttributes().get("Arn"));
    }

    @Test
    void anUnnamedGroupGetsAGeneratedName() {
        StackResource r = provision("{}", null, Map.of());

        assertTrue(r.getPhysicalId().startsWith("my-stack-LogGroup-"), r.getPhysicalId());
    }

    @Test
    void retentionAndTagsReachTheService() {
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);

        provision("""
                {"LogGroupName": "g", "RetentionInDays": "14",
                 "Tags": [{"Key": "env", "Value": "dev"}]}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), eq(14), tags.capture(), eq(false), isNull(), isNull(), eq(REGION));
        assertEquals(Map.of("env", "dev"), tags.getValue());
    }

    /** A non-numeric RetentionInDays leaves retention unset rather than failing the resource. */
    @Test
    void anUnparseableRetentionIsIgnored() {
        provision("""
                {"LogGroupName": "g", "RetentionInDays": "forever"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
    }

    @Test
    void theDeclaredLogGroupClassReachesTheService() {
        provision("""
                {"LogGroupName": "g", "LogGroupClass": "INFREQUENT_ACCESS"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), eq("INFREQUENT_ACCESS"),
                eq(REGION));
    }

    @Test
    void theDeclaredKmsKeyReachesTheService() {
        when(keys.requireDeclared("arn:aws:kms:us-east-1:000000000000:key/abc", null, GROUP_ARN))
                .thenReturn("arn:aws:kms:us-east-1:000000000000:key/abc");

        provision("""
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false),
                eq("arn:aws:kms:us-east-1:000000000000:key/abc"), isNull(), eq(REGION));
    }

    @Test
    void anUpdateAssociatesTheDeclaredKmsKeyInPlace() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(keys.requireDeclared("arn:aws:kms:us-east-1:000000000000:key/abc", null, GROUP_ARN))
                .thenReturn("arn:aws:kms:us-east-1:000000000000:key/abc");

        provision("""
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """, "g", Map.of());

        verify(logs).associateKmsKey("g", "arn:aws:kms:us-east-1:000000000000:key/abc", REGION);
        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
    }

    @Test
    void anUpdateDisassociatesTheKmsKeyTheTemplateDrops() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of(), """
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """);

        verify(logs).disassociateKmsKey("g", REGION);
        verify(logs, never()).associateKmsKey(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateKeepsAKmsKeyTheStackNeverDeclared() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision("""
                {"LogGroupName": "g", "RetentionInDays": 7}
                """, "g", Map.of(), """
                {"LogGroupName": "g"}
                """);

        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
        verify(logs, never()).associateKmsKey(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateKeepsADeletionProtectionTheStackNeverDeclared() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision("""
                {"LogGroupName": "g", "RetentionInDays": 7}
                """, "g", Map.of(), """
                {"LogGroupName": "g"}
                """);

        verify(logs, never()).putLogGroupDeletionProtection(anyString(), anyBoolean(), anyString());
    }

    @Test
    void aBlankLogGroupClassIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("""
                {"LogGroupName": "g", "LogGroupClass": ""}
                """, null, Map.of()));

        assertEquals("InvalidParameterException", e.getErrorCode());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
    }

    @Test
    void anUnchangedNameReconcilesInPlaceInsteadOfRecreating() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.listTagsLogGroup("g", REGION)).thenReturn(Map.of("stale", "1"));

        provision("""
                {"LogGroupName": "g", "RetentionInDays": "7"}
                """, "g", Map.of("FlociLogGroupNameMode", "explicit"));

        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
        verify(logs).putRetentionPolicy("g", 7, REGION);
        // A tag dropped from the template is removed from the live group, not just left behind.
        verify(logs).untagLogGroup("g", List.of("stale"), REGION);
    }

    @Test
    void reconcileClearsRetentionWhenTheTemplateDropsIt() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of("FlociLogGroupNameMode", "explicit"));

        verify(logs).deleteRetentionPolicy("g", REGION);
        verify(logs, never()).putRetentionPolicy(anyString(), anyInt(), anyString());
    }

    /** The old group is not deleted inline: the engine deletes it on commit, via the recorded cleanup. */
    @Test
    void aRenameCreatesTheNewGroupAndLeavesTheOldForTheEngineToDelete() {
        when(logs.logGroupExists("old", REGION)).thenReturn(true);

        StackResource r = provisionUpdate("""
                {"LogGroupName": "new"}
                """, "old", Map.of(), """
                {"LogGroupName": "old"}
                """);

        assertEquals("new", r.getPhysicalId());
        verify(logs).createLogGroup(eq("new"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        verify(logs, never()).deleteLogGroup("old", REGION);
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old", provisioner.updateCleanupPhysicalId(r));
    }

    /** If creating the replacement fails, the original is untouched and the failure propagates. */
    @Test
    void aFailedRenameLeavesTheOriginalAndThrows() {
        when(logs.logGroupExists("old", REGION)).thenReturn(true);
        doThrow(new RuntimeException("name taken"))
                .when(logs).createLogGroup(eq("new"), any(), anyMap(), anyBoolean(), any(), any(), anyString());

        assertThrows(RuntimeException.class, () -> provision("""
                {"LogGroupName": "new"}
                """, "old", Map.of(), """
                {"LogGroupName": "old"}
                """));

        verify(logs, never()).deleteLogGroup("old", REGION);
    }

    /** Dropping an explicit LogGroupName is a replacement on real AWS. */
    @Test
    void removingAnExplicitNameReplacesTheGroup() {
        when(logs.logGroupExists("chosen", REGION)).thenReturn(true);

        StackResource r = provisionUpdate("{}", "chosen", Map.of(), """
                {"LogGroupName": "chosen"}
                """);

        assertTrue(r.getPhysicalId().startsWith("my-stack-LogGroup-"), r.getPhysicalId());
        verify(logs, never()).deleteLogGroup("chosen", REGION);
        assertEquals("chosen", provisioner.updateCleanupPhysicalId(r));
    }

    /** A generated name is kept across updates so a no-op update does not churn the group. */
    @Test
    void aGeneratedNameIsKeptAcrossUpdates() {
        String generated = "my-stack-LogGroup-abc123def456";
        when(logs.logGroupExists(generated, REGION)).thenReturn(true);

        StackResource r = provision("{}", generated, Map.of("FlociLogGroupNameMode", "generated"));

        assertEquals(generated, r.getPhysicalId());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
    }

    @Test
    void aGroupTheUpdateRecreatedIsDeletedOnRollback() {
        StackResource r = provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteLogGroup("g", REGION);
        assertEquals("g", r.getPhysicalId());
    }

    @Test
    void theDeclaredKeyReachesTheServiceAsItsArn() {
        when(keys.requireDeclared("alias/logs", null, GROUP_ARN)).thenReturn("key-arn");

        provision("""
                {"LogGroupName": "g", "KmsKeyId": "alias/logs"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), eq("key-arn"), isNull(), eq(REGION));
    }

    /** Update requires: no interruption, whether the key is given, changed or taken away. */
    @Test
    void anUpdateAssociatesTheKeyTheTemplateDeclaresAndDisassociatesADroppedOne() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.logGroupKey("g", REGION)).thenReturn(null, "first-arn");
        when(keys.requireDeclared("first", null, GROUP_ARN)).thenReturn("first-arn");
        when(keys.requireDeclared("first", "first-arn", GROUP_ARN)).thenReturn("first-arn");
        when(keys.requireDeclared("second", "first-arn", GROUP_ARN)).thenReturn("second-arn");
        String first = "{\"LogGroupName\": \"g\", \"KmsKeyId\": \"first\"}";

        provision(first, "g", Map.of());
        verify(logs).associateKmsKey("g", "first-arn", REGION);
        provision(first, "g", Map.of());
        verify(logs).associateKmsKey("g", "first-arn", REGION);
        provision("{\"LogGroupName\": \"g\", \"KmsKeyId\": \"second\"}", "g", Map.of());
        verify(logs).associateKmsKey("g", "second-arn", REGION);
        // A key the template never declared, which AssociateKmsKey gave the group, stays.
        provision("{\"LogGroupName\": \"g\"}", "g", Map.of(), "{\"LogGroupName\": \"g\"}");
        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
        provision("{\"LogGroupName\": \"g\"}", "g", Map.of(), first);
        verify(logs).disassociateKmsKey("g", REGION);
    }

    @Test
    void theDeclaredDeletionProtectionReachesTheServiceOnCreate() {
        provision("""
                {"LogGroupName": "g", "DeletionProtectionEnabled": true}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(true), isNull(), isNull(), eq(REGION));
    }

    @Test
    void anUpdateAppliesDeletionProtectionAndResetsADroppedOne() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        String on = "{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": true}";

        provision(on, "g", Map.of());
        verify(logs).putLogGroupDeletionProtection("g", true, REGION);
        provision("{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": false}", "g", Map.of());
        verify(logs).putLogGroupDeletionProtection("g", false, REGION);
        // Never declared before, never declared now: the group's own setting stays.
        provision("{\"LogGroupName\": \"g\"}", "g", Map.of(), "{\"LogGroupName\": \"g\"}");
        verify(logs, times(1)).putLogGroupDeletionProtection("g", false, REGION);
        provision("{\"LogGroupName\": \"g\"}", "g", Map.of(), on);
        verify(logs, times(2)).putLogGroupDeletionProtection("g", false, REGION);
    }

    @Test
    void aCreateSetsBearerTokenAuthenticationOnlyWhereItIsOn() {
        provision("{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": false}", null, Map.of());
        provision("{\"LogGroupName\": \"g\"}", null, Map.of());
        verify(logs, never()).putBearerTokenAuthentication(anyString(), anyBoolean(), anyString());

        provision("{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": \"true\","
                + " \"ResourcePolicyDocument\": " + POLICY + "}", null, Map.of());

        // Who may send events with a token is settled before one is taken.
        InOrder order = inOrder(logs);
        order.verify(logs).putResourcePolicy(isNull(), eq(POLICY), eq(GROUP_ARN), any(), eq(REGION));
        order.verify(logs).putBearerTokenAuthentication("g", true, REGION);
    }

    @Test
    void anUpdateAppliesBearerTokenAuthenticationAndResetsADroppedOne() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        String on = "{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": true}";

        provision(on, "g", Map.of(), WITHOUT_POLICY);
        verify(logs).putBearerTokenAuthentication("g", true, REGION);
        provision("{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": false}", "g", Map.of(), on);
        verify(logs).putBearerTokenAuthentication("g", false, REGION);
        // One the template leaves as it was, or never declared, stays as the group has it.
        provision("{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": true, \"RetentionInDays\": 7}",
                "g", Map.of(), on);
        provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);
        verify(logs, times(2)).putBearerTokenAuthentication(anyString(), anyBoolean(), anyString());
        provision(WITHOUT_POLICY, "g", Map.of(), on);
        verify(logs, times(2)).putBearerTokenAuthentication("g", false, REGION);
    }

    // Catches: bearer tokens the update let in or shut out staying that way after the rollback.
    @Test
    void aFailedUpdatePutsBackTheBearerTokenAuthenticationItChanged() {
        String declared = "{\"LogGroupName\": \"g\", \"BearerTokenAuthenticationEnabled\": true}";
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(null, false)));
        StackResource on = updateOf(declared, WITHOUT_POLICY);
        LogGroup taking = group(null, false);
        taking.setBearerTokenAuthenticationEnabled(true);
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(taking));
        StackResource off = updateOf(WITHOUT_POLICY, declared);

        assertTrue(provisioner.rollbackUpdate(on));
        verify(logs).putBearerTokenAuthentication("g", false, REGION);
        assertTrue(provisioner.rollbackUpdate(off));
        verify(logs).putBearerTokenAuthentication("g", true, REGION);
    }

    @Test
    void aRefusedKeyFailsBeforeTheLogGroupIsMadeOrChanged() {
        when(keys.requireDeclared(eq("missing"), any(), eq(GROUP_ARN)))
                .thenThrow(new AwsException("InvalidParameterException", "refused", 400));
        String json = "{\"LogGroupName\": \"g\", \"KmsKeyId\": \"missing\", \"RetentionInDays\": \"7\"}";

        assertThrows(AwsException.class, () -> provision(json, null, Map.of()));
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        assertThrows(AwsException.class, () -> provision(json, "g", Map.of()));

        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
        verify(logs, never()).associateKmsKey(anyString(), any(), anyString());
        verify(logs, never()).putRetentionPolicy(anyString(), anyInt(), anyString());
    }

    private ResourcePolicy held(String document, String revisionId) {
        ResourcePolicy policy = new ResourcePolicy();
        policy.setPolicyName("ResourcePolicy-1");
        policy.setPolicyDocument(document);
        policy.setResourceArn(GROUP_ARN);
        policy.setRevisionId(revisionId);
        return policy;
    }

    @Test
    void createPutsTheDeclaredResourcePolicyOnTheNewGroup() {
        provision(WITH_POLICY, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        verify(logs).putResourcePolicy(isNull(), eq(POLICY), eq(GROUP_ARN), isNull(), eq(REGION));
    }

    @Test
    void aGroupWithoutAResourcePolicyTouchesNone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision(WITHOUT_POLICY, null, Map.of());
        provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs, never()).describeResourcePolicies(anyBoolean(), any(), anyString());
        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
        verify(logs, never()).deleteResourcePolicyByArn(anyString(), anyString(), anyString());
    }

    @Test
    void aMalformedResourcePolicyIsRefusedBeforeAnythingIsCreated() {
        AwsException e = assertThrows(AwsException.class, () -> provision(
                "{\"LogGroupName\": \"g\", \"ResourcePolicyDocument\": \"not an object\"}", null, Map.of()));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("ResourcePolicyDocument"), e.getMessage());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
    }

    /** The mocked engine hands every node back, so only a real one shows an unresolved intrinsic being refused. */
    @Test
    void anUnresolvedIntrinsicInTheResourcePolicyIsRefusedBeforeAnythingIsCreated() {
        JsonNode props = props("""
                {"LogGroupName": "g", "ResourcePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"AWS": {"Fn::GetAtt": ["NoSuchRole", "Arn"]}},
                   "Action": "logs:PutLogEvents", "Resource": "*"}]}}""");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(null, Map.of()), props, ProvisionContexts.standalone(null, null)));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("Unresolved CloudFormation intrinsics"), e.getMessage());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
    }

    @Test
    void aRefusedResourcePolicyRemovesTheGroupJustCreated() {
        when(logs.putResourcePolicy(isNull(), anyString(), eq(GROUP_ARN), isNull(), eq(REGION)))
                .thenThrow(new AwsException("InvalidParameterException", "bad policy", 400));

        AwsException e = assertThrows(AwsException.class, () -> provision(WITH_POLICY, null, Map.of()));

        assertEquals("bad policy", e.getMessage());
        verify(logs).deleteCreated(any(), eq(REGION));
    }

    @Test
    void anUpdateReplacesAChangedPolicyUnderTheRevisionTheGroupHolds() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION))
                .thenReturn(List.of(held("{\"Version\":\"2012-10-17\",\"Statement\":[]}", "rev-1")));

        provision(WITH_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs).putResourcePolicy(isNull(), eq(POLICY), eq(GROUP_ARN), eq("rev-1"), eq(REGION));
    }

    @Test
    void anUpdateLeavesAPolicyTheGroupAlreadyHolds() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION)).thenReturn(List.of(held(POLICY, "rev-1")));

        provision(WITH_POLICY, "g", Map.of(), WITH_POLICY);

        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
    }

    @Test
    void anUpdateAddsAPolicyToAGroupThatHasNone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision(WITH_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs).putResourcePolicy(isNull(), eq(POLICY), eq(GROUP_ARN), isNull(), eq(REGION));
    }

    @Test
    void anUpdateRemovesThePolicyTheTemplateDropped() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION)).thenReturn(List.of(held(POLICY, "rev-1")));

        provision(WITHOUT_POLICY, "g", Map.of(), WITH_POLICY);

        verify(logs).deleteResourcePolicyByArn(GROUP_ARN, "rev-1", REGION);
    }

    @Test
    void anUpdateKeepsAPolicyPutOutsideTheStackWhenTheTemplateNeverDeclaredOne() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION)).thenReturn(List.of(held(POLICY, "rev-1")));

        provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs, never()).deleteResourcePolicyByArn(anyString(), anyString(), anyString());
    }

    /** An in-place update that writes or drops the policy, with the group holding {@code before} when it runs. */
    private StackResource updateHolding(ResourcePolicy before, String json, String priorJson) {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION))
                .thenReturn(before == null ? List.of() : List.of(before));
        StackResource r = provision(json, "g", Map.of(), priorJson);
        clearInvocations(logs);
        return r;
    }

    /** What the group holds when the rollback runs. */
    private void groupNowHolds(ResourcePolicy policy) {
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION))
                .thenReturn(policy == null ? List.of() : List.of(policy));
    }

    // Catches: a failed stack update leaving the policy the update wrote on the group, which decides who may act on it.
    @Test
    void aFailedUpdatePutsBackThePolicyItReplaced() {
        StackResource r = updateHolding(held(OLD_POLICY, "rev-1"), WITH_POLICY, WITHOUT_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        groupNowHolds(held(POLICY, "rev-2"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putResourcePolicy(isNull(), eq(OLD_POLICY), eq(GROUP_ARN), eq("rev-2"), eq(REGION));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a policy the update added to a group that had none staying after the rollback.
    @Test
    void aFailedUpdateRemovesThePolicyItAddedToAGroupThatHadNone() {
        StackResource r = updateHolding(null, WITH_POLICY, WITHOUT_POLICY);
        groupNowHolds(held(POLICY, "rev-2"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteResourcePolicyByArn(GROUP_ARN, "rev-2", REGION);
        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
    }

    // Catches: a policy the update dropped not coming back, so the group stays open to what it had closed.
    @Test
    void aFailedUpdatePutsBackThePolicyItDropped() {
        StackResource r = updateHolding(held(POLICY, "rev-1"), WITHOUT_POLICY, WITH_POLICY);
        groupNowHolds(null);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putResourcePolicy(isNull(), eq(POLICY), eq(GROUP_ARN), isNull(), eq(REGION));
    }

    // Catches: a rollback that puts the policy back a second time, or that fails, once the group already holds it.
    @Test
    void aGroupThatAlreadyHoldsThePolicyIsLeftAsItIs() {
        StackResource r = updateHolding(held(POLICY, "rev-1"), WITH_POLICY, WITH_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        groupNowHolds(held(POLICY, "rev-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
        verify(logs, never()).deleteResourcePolicyByArn(anyString(), anyString(), anyString());
    }

    // Catches: a restore that fails being forgotten, which leaves a retry with nothing to put back.
    @Test
    void aRestoreThatFailsKeepsTheSnapshotForARetry() {
        StackResource r = updateHolding(held(OLD_POLICY, "rev-1"), WITH_POLICY, WITHOUT_POLICY);
        groupNowHolds(held(POLICY, "rev-2"));
        doThrow(new AwsException("OperationAbortedException", "conflict", 400))
                .when(logs).putResourcePolicy(isNull(), eq(OLD_POLICY), eq(GROUP_ARN), eq("rev-2"), eq(REGION));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a committed update leaving its snapshot on the resource, so a later failure puts back old state.
    @Test
    void aFinishedUpdateSpendsTheSnapshot() {
        StackResource completed = updateHolding(held(OLD_POLICY, "rev-1"), WITH_POLICY, WITHOUT_POLICY);
        StackResource cleared = updateHolding(held(OLD_POLICY, "rev-1"), WITH_POLICY, WITHOUT_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(completed));
        assertTrue(provisioner.retainsFailedUpdateState(cleared));

        provisioner.completeUpdate(completed);
        provisioner.clearUpdate(cleared);

        assertFalse(provisioner.retainsFailedUpdateState(completed));
        assertFalse(provisioner.retainsFailedUpdateState(cleared));
    }

    // Catches: an earlier update's snapshot surviving into an attempt that is refused before it changes anything.
    @Test
    void aSecondProvisionOfTheSameResourceStartsWithoutTheEarlierSnapshot() {
        StackResource r = updateHolding(held(OLD_POLICY, "rev-1"), WITH_POLICY, WITHOUT_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of());

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"LogGroupName\": \"g\", \"LogGroupClass\": \"INFREQUENT_ACCESS\"}"),
                new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, "g", event -> { }, props(WITHOUT_POLICY))));

        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /** The group as the service lists it before the update, which is what the update's record is read from. */
    private LogGroup group(Integer retentionInDays, boolean deletionProtected) {
        LogGroup group = new LogGroup();
        group.setLogGroupName("g");
        group.setRetentionInDays(retentionInDays);
        group.setDeletionProtectionEnabled(deletionProtected);
        return group;
    }

    /** An in-place update of the existing group {@code g} from {@code priorJson} to {@code json}. */
    private StackResource updateOf(String json, String priorJson) {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        StackResource r = provision(json, "g", Map.of(), priorJson);
        clearInvocations(logs);
        return r;
    }

    // Catches: a retention period the update changed staying after the rollback.
    @Test
    void aFailedUpdatePutsBackTheRetentionItChanged() {
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(30, false)));
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\"}", WITHOUT_POLICY);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putRetentionPolicy("g", 30, REGION);
    }

    // Catches: a retention period the update added to a group that kept events forever staying after the rollback.
    @Test
    void aFailedUpdateRemovesTheRetentionItAddedToAGroupThatHadNone() {
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(null, false)));
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\"}", WITHOUT_POLICY);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteRetentionPolicy("g", REGION);
        verify(logs, never()).putRetentionPolicy(anyString(), anyInt(), anyString());
    }

    /** The group drops what is too old when it is next written to, so a rollback cannot bring it back. */
    @Test
    void anUpdateThatIsRefusedHasDroppedNoEvent() {
        CloudWatchLogsService service = realLogs();
        service.createLogGroup("g", 30, Map.of(), false, null, "INFREQUENT_ACCESS", REGION);
        service.createLogStream("g", "s", REGION);
        long now = System.currentTimeMillis();
        service.putLogEvents("g", "s", List.of(event("old", now - Duration.ofDays(10).toMillis())), REGION);
        LogsCfnProvisioner groups = new LogsCfnProvisioner(service, keys);
        StackResource r = resource("g", Map.of());
        String group = "{\"LogGroupName\": \"g\", \"LogGroupClass\": \"INFREQUENT_ACCESS\", \"RetentionInDays\": ";

        assertRefused("InvalidParameterException", "Field index policies require a STANDARD log group.",
                () -> groups.provision(r, props(group + "7, \"FieldIndexPolicies\": [" + INDEX + "]}"),
                        new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, "g", event -> { },
                                props(group + "30}"))));
        service.putLogEvents("g", "s", List.of(event("new", now)), REGION);
        assertTrue(groups.rollbackUpdate(r));

        assertEquals(List.of("old", "new"), service.getLogEvents("g", "s", null, null, 10, true, null, REGION)
                .events().stream().map(LogEvent::getMessage).toList());
    }

    private static CloudWatchLogsService realLogs() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudwatchlogs().maxStoredEvents()).thenReturn(Integer.MAX_VALUE);
        when(config.services().cloudwatchlogs().maxEventsPerQuery()).thenReturn(10);
        return new CloudWatchLogsService(new InMemoryStorageFactory(ACCOUNT_ID), config,
                new RegionResolver(REGION, ACCOUNT_ID), null, null);
    }

    private static Map<String, Object> event(String message, long timestamp) {
        return Map.of("message", message, "timestamp", timestamp);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"30, 7, true", "none, 7, true", "7, 30, false", "30, none, false"})
    void onlyAShorterRetentionIsTheLastChangeOfAnUpdate(Integer held, Integer wanted, boolean last) {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(held, false)));

        provision("{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": true"
                        + (wanted == null ? "}" : ", \"RetentionInDays\": " + wanted + "}"), "g", Map.of(),
                held == null ? WITHOUT_POLICY : "{\"LogGroupName\": \"g\", \"RetentionInDays\": " + held + "}");

        InOrder order = inOrder(logs);
        if (last) {
            order.verify(logs).putLogGroupDeletionProtection("g", true, REGION);
        }
        if (wanted == null) {
            order.verify(logs).deleteRetentionPolicy("g", REGION);
        } else {
            order.verify(logs).putRetentionPolicy("g", wanted, REGION);
        }
        if (!last) {
            order.verify(logs).putLogGroupDeletionProtection("g", true, REGION);
        }
    }

    @Test
    void aRetentionLogsDoesNotOfferIsRefusedBeforeAnythingChanges() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(30, false)));
        StackResource r = resource("g", Map.of());

        assertRefused("InvalidParameterException", "Invalid retentionInDays: 8. Allowed values are [1, 3, 5, 7, 14, 30, "
                + "60, 90, 120, 150, 180, 365, 400, 545, 731, 1096, 1827, 2192, 2557, 2922, 3288, 3653].",
                () -> provisioner.provision(r,
                        props("{\"LogGroupName\": \"g\", \"RetentionInDays\": 8, \"DeletionProtectionEnabled\": true}"),
                        new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, "g", event -> { },
                                props(WITHOUT_POLICY))));

        assertFalse(provisioner.retainsFailedUpdateState(r));
        verify(logs, never()).putLogGroupDeletionProtection(anyString(), anyBoolean(), anyString());
    }

    // Catches: tags the update changed, added or removed staying that way after the rollback.
    @Test
    void aFailedUpdatePutsBackTheTagsItChangedAndRemovesTheOnesItAdded() {
        when(logs.listTagsLogGroup("g", REGION)).thenReturn(
                Map.of("env", "prod", "owner", "ops"), Map.of("env", "dev", "team", "x"));
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"Tags\": [{\"Key\": \"env\", \"Value\": \"dev\"},"
                + " {\"Key\": \"team\", \"Value\": \"x\"}]}", WITHOUT_POLICY);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).untagLogGroup("g", List.of("team"), REGION);
        verify(logs).tagLogGroup("g", Map.of("env", "prod", "owner", "ops"), REGION);
    }

    // Catches: a key the update put on the group, which encrypts what it stores, staying after the rollback.
    @Test
    void aFailedUpdatePutsBackTheKeyItReplaced() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.logGroupKey("g", REGION)).thenReturn("first-arn");
        when(keys.requireDeclared("second", "first-arn", GROUP_ARN)).thenReturn("second-arn");
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"KmsKeyId\": \"second\"}",
                "{\"LogGroupName\": \"g\", \"KmsKeyId\": \"first\"}");
        when(logs.logGroupKey("g", REGION)).thenReturn("second-arn");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).associateKmsKey("g", "first-arn", REGION);
    }

    // Catches: a key the update added to a group that had none staying after the rollback.
    @Test
    void aFailedUpdateTakesOffTheKeyItAddedToAGroupThatHadNone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.logGroupKey("g", REGION)).thenReturn(null);
        when(keys.requireDeclared("first", null, GROUP_ARN)).thenReturn("first-arn");
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"KmsKeyId\": \"first\"}", WITHOUT_POLICY);
        when(logs.logGroupKey("g", REGION)).thenReturn("first-arn");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).disassociateKmsKey("g", REGION);
        verify(logs, never()).associateKmsKey(anyString(), any(), anyString());
    }

    // Catches: a key the update dropped not coming back, so what the group stores is no longer under that key.
    @Test
    void aFailedUpdatePutsBackTheKeyItDropped() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.logGroupKey("g", REGION)).thenReturn("first-arn");
        StackResource r = updateOf(WITHOUT_POLICY, "{\"LogGroupName\": \"g\", \"KmsKeyId\": \"first\"}");
        when(logs.logGroupKey("g", REGION)).thenReturn(null);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).associateKmsKey("g", "first-arn", REGION);
    }

    // Catches: deletion protection the update switched on or off staying that way after the rollback.
    @Test
    void aFailedUpdatePutsBackTheDeletionProtectionItChanged() {
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(null, false)));
        StackResource on = updateOf("{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": true}", WITHOUT_POLICY);
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(null, true)));
        StackResource off = updateOf(WITHOUT_POLICY, "{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": true}");

        assertTrue(provisioner.rollbackUpdate(on));
        verify(logs).putLogGroupDeletionProtection("g", false, REGION);
        assertTrue(provisioner.rollbackUpdate(off));
        verify(logs).putLogGroupDeletionProtection("g", true, REGION);
    }

    // Catches: a rollback that overwrites a policy, key or protection the update never touched, which the
    // group may hold from outside the stack.
    @Test
    void aFailedUpdateLeavesWhatItNeverTouched() {
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(30, true)));
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\"}",
                "{\"LogGroupName\": \"g\", \"RetentionInDays\": \"30\"}");
        assertTrue(provisioner.retainsFailedUpdateState(r));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putRetentionPolicy("g", 30, REGION);
        verify(logs, never()).associateKmsKey(anyString(), any(), anyString());
        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
        verify(logs, never()).putLogGroupDeletionProtection(anyString(), anyBoolean(), anyString());
        verify(logs, never()).putBearerTokenAuthentication(anyString(), anyBoolean(), anyString());
        verify(logs, never()).putResourcePolicy(any(), any(), any(), any(), anyString());
        verify(logs, never()).deleteResourcePolicyByArn(anyString(), anyString(), anyString());
        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    // Catches: a policy or key put back after the settings that depend on it, or one that stays when a later
    // step is refused, which leaves who may act on the group wrong.
    @Test
    void aFailedUpdatePutsBackThePolicyAndTheKeyBeforeTheRest() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        when(logs.describeLogGroups("g", REGION)).thenReturn(List.of(group(30, false)));
        when(logs.logGroupKey("g", REGION)).thenReturn("first-arn");
        when(logs.listTagsLogGroup("g", REGION)).thenReturn(Map.of("env", "prod"), Map.of("env", "dev"));
        when(keys.requireDeclared("second", "first-arn", GROUP_ARN)).thenReturn("second-arn");
        when(logs.describeResourcePolicies(true, GROUP_ARN, REGION)).thenReturn(List.of(held(OLD_POLICY, "rev-1")));
        StackResource r = updateOf("{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\", \"KmsKeyId\": \"second\","
                + " \"DeletionProtectionEnabled\": true, \"Tags\": [{\"Key\": \"env\", \"Value\": \"dev\"}],"
                + " \"ResourcePolicyDocument\": " + POLICY + "}", WITHOUT_POLICY);
        when(logs.logGroupKey("g", REGION)).thenReturn("second-arn");
        groupNowHolds(held(POLICY, "rev-2"));

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(logs);
        order.verify(logs).putResourcePolicy(isNull(), eq(OLD_POLICY), eq(GROUP_ARN), eq("rev-2"), eq(REGION));
        order.verify(logs).associateKmsKey("g", "first-arn", REGION);
        order.verify(logs).putLogGroupDeletionProtection("g", false, REGION);
        order.verify(logs).putRetentionPolicy("g", 30, REGION);
        order.verify(logs).tagLogGroup("g", Map.of("env", "prod"), REGION);
    }

    // Catches: a group the update had to create because the one it started from was gone staying after the
    // rollback, with its deletion protection holding it.
    @Test
    void aFailedUpdateDeletesTheGroupItCreatedBecauseTheOldOneWasGone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(false);
        StackResource r = provision("{\"LogGroupName\": \"g\", \"DeletionProtectionEnabled\": true}", "g",
                Map.of(), WITHOUT_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        clearInvocations(logs);

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(logs);
        order.verify(logs).putLogGroupDeletionProtection("g", false, REGION);
        order.verify(logs).deleteLogGroup("g", REGION);
        assertEquals("g", r.getPhysicalId());
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a rollback that fails because the group it would delete is already gone.
    @Test
    void aGroupTheUpdateCreatedThatIsAlreadyGoneIsTakenAsDeleted() {
        when(logs.logGroupExists("g", REGION)).thenReturn(false);
        StackResource r = provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);
        doThrow(new AwsException("ResourceNotFoundException", "gone", 400)).when(logs).deleteLogGroup("g", REGION);

        assertTrue(provisioner.rollbackUpdate(r));

        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a refusal other than "already gone" being swallowed, which reports a rolled-back group that stays.
    @Test
    void aRefusedDeleteOfTheGroupTheUpdateCreatedKeepsTheRecordForARetry() {
        when(logs.logGroupExists("g", REGION)).thenReturn(false);
        StackResource r = provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        doThrow(new AwsException("OperationAbortedException", "busy", 400)).when(logs).deleteLogGroup("g", REGION);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(provisioner.retainsFailedUpdateState(r));
    }

    private CloudWatchLogsService.IndexPolicy indexPolicy(String document) {
        return new CloudWatchLogsService.IndexPolicy(GROUP_ARN, 5L, document);
    }

    /** What the group holds as its field index policy, none for null. */
    private void groupIndexes(String document) {
        when(logs.describeIndexPolicies("g", REGION))
                .thenReturn(document == null ? List.of() : List.of(indexPolicy(document)));
    }

    /** An in-place update of the group, which holds {@code before} as its field index policy when it runs. */
    private StackResource updateIndexing(String before, String json, String priorJson) {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(before);
        StackResource r = provision(json, "g", Map.of(), priorJson);
        clearInvocations(logs);
        return r;
    }

    @Test
    void createPutsTheDeclaredFieldIndexPolicyOnTheNewGroup() {
        provision(WITH_INDEX, null, Map.of());

        InOrder order = inOrder(logs);
        order.verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        order.verify(logs).putIndexPolicy("g", INDEX, REGION);
    }

    @Test
    void aGroupWithoutFieldIndexPoliciesTouchesNone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision(WITHOUT_POLICY, null, Map.of());
        provision("{\"LogGroupName\": \"g\", \"FieldIndexPolicies\": []}", null, Map.of());
        provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs, never()).describeIndexPolicies(anyString(), anyString());
        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"RequestId\"", "[\"RequestId\"]", "[{}]", "[{\"Fields\": []}]",
            "[{\"Fields\": [\"a\"]}, {\"Fields\": [\"b\"]}]"})
    void aFieldIndexPolicyThatIsNotOneIsRefusedBeforeAnythingIsCreated(String policies) {
        assertThrows(AwsException.class, () -> provision(
                "{\"LogGroupName\": \"g\", \"FieldIndexPolicies\": " + policies + "}", null, Map.of()));

        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedFieldIndexPolicyRemovesTheGroupJustCreated() {
        when(logs.putIndexPolicy("g", INDEX, REGION))
                .thenThrow(new AwsException("InvalidParameterException", "bad index", 400));

        AwsException e = assertThrows(AwsException.class, () -> provision(WITH_INDEX, null, Map.of()));

        assertEquals("bad index", e.getMessage());
        verify(logs).deleteCreated(any(), eq(REGION));
    }

    @Test
    void anUpdateAddsAFieldIndexPolicyToAGroupThatHasNone() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);

        provision(WITH_INDEX, "g", Map.of(), WITHOUT_POLICY);

        verify(logs).putIndexPolicy("g", INDEX, REGION);
    }

    @Test
    void anUpdateReplacesAChangedFieldIndexPolicy() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(OLD_INDEX);

        provision(WITH_INDEX, "g", Map.of(), WITH_OLD_INDEX);

        verify(logs).putIndexPolicy("g", INDEX, REGION);
        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    // Catches: a stack update that puts a field index policy again on every run, over one put outside the stack.
    @Test
    void anUpdateThatLeavesTheFieldIndexPolicyAloneLeavesWhatTheGroupHolds() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(OLD_INDEX);

        provision("{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\", \"FieldIndexPolicies\": [" + INDEX
                + "]}", "g", Map.of(), "{\"LogGroupName\": \"g\", \"RetentionInDays\": \"3\", "
                + "\"FieldIndexPolicies\": [" + INDEX + "]}");

        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    @Test
    void anUpdateLeavesAFieldIndexPolicyTheGroupAlreadyHoldsWhateverItsSpacing() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes("{ \"Fields\" : [ \"RequestId\" ] }");

        provision(WITH_INDEX, "g", Map.of(), WITH_OLD_INDEX);

        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateDeletesTheFieldIndexPolicyTheTemplateDropped() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(INDEX);

        provision(WITHOUT_POLICY, "g", Map.of(), WITH_INDEX);

        verify(logs).deleteIndexPolicy("g", REGION);
    }

    @Test
    void anUpdateDeletesTheFieldIndexPolicyTheTemplateEmptied() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(INDEX);

        provision("{\"LogGroupName\": \"g\", \"FieldIndexPolicies\": []}", "g", Map.of(), WITH_INDEX);

        verify(logs).deleteIndexPolicy("g", REGION);
        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateKeepsAFieldIndexPolicyPutOutsideTheStackWhenTheTemplateNeverDeclaredOne() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(INDEX);

        provision(WITHOUT_POLICY, "g", Map.of(), WITHOUT_POLICY);

        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    @Test
    void aDroppedFieldIndexPolicyTheGroupDoesNotHoldDeletesNothing() {
        when(logs.logGroupExists("g", REGION)).thenReturn(true);
        groupIndexes(null);

        provision(WITHOUT_POLICY, "g", Map.of(), WITH_INDEX);

        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    // Catches: a failed stack update leaving the index the update wrote, or one that the update put over another.
    @Test
    void aFailedUpdatePutsBackTheFieldIndexPolicyItReplaced() {
        StackResource r = updateIndexing(OLD_INDEX, WITH_INDEX, WITH_OLD_INDEX);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        groupIndexes(INDEX);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putIndexPolicy("g", OLD_INDEX, REGION);
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a field index policy the update added to a group that had none staying after the rollback.
    @Test
    void aFailedUpdateDeletesTheFieldIndexPolicyItAddedToAGroupThatHadNone() {
        StackResource r = updateIndexing(null, WITH_INDEX, WITHOUT_POLICY);
        groupIndexes(INDEX);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteIndexPolicy("g", REGION);
        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
    }

    // Catches: a field index policy the update dropped not coming back.
    @Test
    void aFailedUpdatePutsBackTheFieldIndexPolicyItDropped() {
        StackResource r = updateIndexing(INDEX, WITHOUT_POLICY, WITH_INDEX);
        groupIndexes(null);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).putIndexPolicy("g", INDEX, REGION);
    }

    @Test
    void aFailedUpdateLeavesAFieldIndexPolicyItNeverTouched() {
        StackResource r = updateIndexing(OLD_INDEX, "{\"LogGroupName\": \"g\", \"RetentionInDays\": \"7\"}",
                WITHOUT_POLICY);
        groupIndexes(OLD_INDEX);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs, never()).putIndexPolicy(anyString(), anyString(), anyString());
        verify(logs, never()).deleteIndexPolicy(anyString(), anyString());
    }

    // Catches: a restore that fails being forgotten, which leaves a retry with nothing to put back.
    @Test
    void aFieldIndexPolicyRestoreThatFailsKeepsTheSnapshotForARetry() {
        StackResource r = updateIndexing(OLD_INDEX, WITH_INDEX, WITH_OLD_INDEX);
        groupIndexes(INDEX);
        doThrow(new AwsException("InvalidParameterException", "refused", 400))
                .when(logs).putIndexPolicy("g", OLD_INDEX, REGION);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: an update that recorded nothing being reported as not rolled back.
    @Test
    void aRollbackOfAnUpdateThatRecordedNothingChangesNothing() {
        StackResource r = resource("g", Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs, never()).putRetentionPolicy(anyString(), anyInt(), anyString());
        verify(logs, never()).deleteLogGroup(anyString(), anyString());
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::Logs::LogGroup", "g", REGION);
        verify(logs).deleteLogGroup("g", REGION);
    }
}
