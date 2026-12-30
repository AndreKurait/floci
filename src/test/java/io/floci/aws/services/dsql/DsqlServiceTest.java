package io.floci.aws.services.dsql;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dsql.DsqlService.ClusterSettings;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.testing.StateResets;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The control plane in isolation, with the answers measured on AWS (eu-west-1, 2026-10-20):
 * policy versions and refusals, the lockout check, tag calls on what is no cluster of the Region,
 * multi-Region peering, and updates that leave out a member.
 */
class DsqlServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String ROOT = "arn:aws:iam::" + ACCOUNT + ":root";
    private static final String FIRST_KEY = "arn:aws:kms:eu-west-1:" + ACCOUNT + ":key/first";

    private final DsqlPrincipals principals = mock(DsqlPrincipals.class);
    private final DsqlDataPlane dataPlane = mock(DsqlDataPlane.class);
    private final DsqlClusterKeys keys = mock(DsqlClusterKeys.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final DsqlService service = new DsqlService(
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), "localhost.floci.io", dataPlane, principals,
            new IamPolicyEvaluator(mapper), mapper, keys, true);

    @BeforeEach
    void caller() {
        // A database that is ready at once and gone at once, as with floci.services.dsql.mock.
        readyAtOnce(dataPlane);
        doAnswer(call -> {
            call.<Runnable>getArgument(3).run();
            return null;
        }).when(dataPlane).deprovision(any(), anyBoolean(), any(), any());
        when(principals.caller()).thenReturn(CallerArns.accountRoot(ROOT, ACCOUNT));
        when(principals.exists(anyString())).thenAnswer(call -> call.getArgument(0, String.class).endsWith(":root"));
    }

    @Test
    void aPolicyVersionIsWhenThePolicyWasSet() {
        String id = cluster().getIdentifier();
        long before = Instant.now().toEpochMilli();

        String first = service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), null, false);
        String second = service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), first, false);

        assertTrue(Long.parseLong(first) >= before);
        assertTrue(Long.parseLong(second) > Long.parseLong(first));
        assertEquals(second, service.getClusterPolicy(REGION, id).getPolicyVersion());
        assertEquals(second, service.deleteClusterPolicy(REGION, id, null));
        AwsException none = assertThrows(AwsException.class, () -> service.getClusterPolicy(REGION, id));
        assertEquals("ResourceNotFoundException", none.getErrorCode());
        assertEquals("Aurora DSQL can't find the policy for the resource " + id + ". Verify that the policy exists.",
                none.getMessage());
        assertEquals(Map.of("resourceId", id, "resourceType", "policy"), none.getExtendedData());
    }

    @Test
    void aVersionThatIsNotTheCurrentPolicysIsRefused() {
        String id = cluster().getIdentifier();
        String noVersion = "Aurora DSQL can't find policy version 1 for resource " + id
                + ". Verify that the policy exists and that the version is correct.";

        AwsException noPolicy = assertThrows(AwsException.class,
                () -> service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), "1", false));
        assertEquals("ResourceNotFoundException", noPolicy.getErrorCode());
        assertEquals(noVersion, noPolicy.getMessage());
        service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), null, false);
        AwsException conflict = assertThrows(AwsException.class,
                () -> service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), "1", false));
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(noVersion, conflict.getMessage());
        assertEquals("cluster", conflict.getExtendedData().get("resourceType"));
        AwsException delete = assertThrows(AwsException.class, () -> service.deleteClusterPolicy(REGION, id, "1"));
        assertEquals("ResourceNotFoundException", delete.getErrorCode());
        assertEquals("policy", delete.getExtendedData().get("resourceType"));

        String current = service.getClusterPolicy(REGION, id).getPolicyVersion();
        service.deleteClusterPolicy(REGION, id, current);
        AwsException deleted = assertThrows(AwsException.class,
                () -> service.putClusterPolicy(REGION, id, deny("dsql:DbConnect"), current, false));
        assertEquals("ResourceNotFoundException", deleted.getErrorCode());
        assertEquals("Aurora DSQL can't find policy version " + current + " for resource " + id
                + ". Verify that the policy exists and that the version is correct.", deleted.getMessage());
    }

    @Test
    void aPolicyThatLocksTheCallerOutOfBothPolicyActionsIsRefused() {
        String id = cluster().getIdentifier();

        AwsException lockout = assertThrows(AwsException.class, () -> service.putClusterPolicy(REGION, id,
                deny("[\"dsql:PutClusterPolicy\",\"dsql:DeleteClusterPolicy\"]"), null, false));
        assertEquals(DsqlService.LOCKOUT, lockout.getMessage());
        service.putClusterPolicy(REGION, id, deny("\"dsql:PutClusterPolicy\""), null, false);
        service.putClusterPolicy(REGION, id, deny("\"*\""), null, true);
        AwsException onCreate = assertThrows(AwsException.class, () -> service.createCluster(REGION, false, null,
                null, null, null, null, deny("\"*\""), false));
        assertEquals(DsqlService.LOCKOUT, onCreate.getMessage());
    }

    @Test
    void aPublicPolicyIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> service.createCluster(REGION, false, null, null,
                null, null, null, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                        + "\"Action\":\"dsql:DbConnect\",\"Resource\":\"*\"}]}", false));

        assertEquals(DsqlClusterPolicies.PUBLIC, refused.getMessage());
        assertEquals(0, service.listClusters(REGION, null, null).clusters().size());
    }

    @Test
    void iamReadsTheTagsTheClusterItsArnNamesHoldsInTheRequestsAccount() {
        DsqlStoredResourceArns stored = new DsqlStoredResourceArns(service);
        DsqlCluster cluster = service.createCluster(REGION, false, null, Map.of("team", "data"), null, null, null,
                null, false);
        String arn = cluster.getArn();
        assertEquals(Map.of("team", "data"), stored.storedTags(arn));

        service.tagResource(REGION, arn, Map.of("env", "test"));
        service.untagResource(REGION, arn, List.of("team"));
        assertEquals(Map.of("env", "test"), stored.storedTags(arn));
        // Another account's cluster, another Region's, a stream of the cluster or a cluster Floci does not hold
        // names no tags Floci holds.
        String id = cluster.getIdentifier();
        assertEquals(Map.of(), stored.storedTags("arn:aws:dsql:" + REGION + ":444455556666:cluster/" + id));
        assertEquals(Map.of(), stored.storedTags("arn:aws:dsql:eu-west-2:" + ACCOUNT + ":cluster/" + id));
        assertEquals(Map.of(), stored.storedTags(arn + "/stream/s1"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:dsql:" + REGION + ":" + ACCOUNT
                + ":cluster/aaaaaaaaaaaaaaaaaaaaaaaaaa"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":cluster/" + id));
    }

    @Test
    void aTagCallRefusesWhatIsNoClusterOfTheRegion() {
        DsqlCluster cluster = cluster();
        String missing = "arn:aws:dsql:" + REGION + ":" + ACCOUNT + ":cluster/aaaaaaaaaaaaaaaaaaaaaaaaaa";

        AwsException invalid = assertThrows(AwsException.class,
                () -> service.listTags(REGION, "arn:aws:dsql:" + REGION + ":" + ACCOUNT + ":cluster/abc"));
        assertEquals("AccessDeniedException", invalid.getErrorCode());
        assertEquals(403, invalid.getHttpStatus());
        assertEquals("Invalid input for 'resourceArn'. The cluster ARN that you specified isn't valid. Provide the"
                + " cluster ARN in the format 'arn:partition:dsql:region:account-id:cluster/cluster-id' and try"
                + " again.User: " + ROOT + " is not authorized to perform: dsql:ListTagsForResource on resource: *"
                + " with an explicit deny in a resource-based policy", invalid.getMessage());
        AwsException otherRegion = assertThrows(AwsException.class,
                () -> service.tagResource("us-east-1", cluster.getArn(), Map.of("k", "v")));
        assertEquals("BadRequestException", otherRegion.getErrorCode());
        assertEquals("Invalid input resource arn: expected region us-east-1", otherRegion.getMessage());
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.untagResource(REGION, missing, List.of("k")));
        assertEquals("NotFoundException", notFound.getErrorCode());
        assertEquals("Resource was not found", notFound.getMessage());
    }

    @Test
    void multiRegionClustersWaitUntilEachNamesTheOther() {
        DsqlCluster first = service.createCluster(REGION, false, null, null, null, "eu-west-2", null, null, false);
        DsqlCluster second = service.createCluster("eu-west-3", false, null, null, null, "eu-west-2", null, null, false);
        assertEquals(DsqlService.PENDING_SETUP, first.getStatus());
        assertEquals(List.of(first.getArn()), first.getLinkedClusterArns());

        service.updateCluster(REGION, first.getIdentifier(), null, null, null, List.of(second.getArn()));
        assertEquals(List.of(second.getArn(), first.getArn()),
                service.getCluster(REGION, first.getIdentifier()).getLinkedClusterArns());
        assertEquals(DsqlService.PENDING_SETUP, service.getCluster(REGION, first.getIdentifier()).getStatus());

        service.updateCluster("eu-west-3", second.getIdentifier(), null, null, null, List.of(first.getArn()));
        assertEquals(DsqlService.ACTIVE, service.getCluster(REGION, first.getIdentifier()).getStatus());
        assertEquals(DsqlService.ACTIVE, service.getCluster("eu-west-3", second.getIdentifier()).getStatus());
        assertEquals(List.of(first.getArn(), second.getArn()),
                service.getCluster("eu-west-3", second.getIdentifier()).getLinkedClusterArns());
    }

    /**
     * Peering makes a cluster ACTIVE only once its database answers: until then it is CREATING, and
     * one whose database failed is FAILED, not left waiting.
     */
    @Test
    void aPeerIsActiveOnlyOnceItsDatabaseAnswers() {
        DsqlDataPlane slow = mock(DsqlDataPlane.class);
        Map<String, Consumer<Boolean>> starting = new HashMap<>();
        doAnswer(call -> {
            starting.put(call.<DsqlCluster>getArgument(0).getIdentifier(), call.getArgument(1));
            return null;
        }).when(slow).provision(any(), any());
        DsqlService peers = service(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT), slow);
        DsqlCluster first = peers.createCluster(REGION, false, null, null, null, "eu-west-2", null, null, false);
        DsqlCluster second = peers.createCluster("eu-west-3", false, null, null, null, "eu-west-2", null, null, false);
        DsqlCluster failing = peers.createCluster(REGION, false, null, null, null, "eu-west-2", null, null, false);

        starting.get(first.getIdentifier()).accept(true);
        starting.get(failing.getIdentifier()).accept(false);
        assertEquals(DsqlService.PENDING_SETUP, peers.getCluster(REGION, first.getIdentifier()).getStatus());
        assertEquals(DsqlService.FAILED, peers.getCluster(REGION, failing.getIdentifier()).getStatus());

        peers.updateCluster(REGION, first.getIdentifier(), null, null, null, List.of(second.getArn()));
        peers.updateCluster("eu-west-3", second.getIdentifier(), null, null, null, List.of(first.getArn()));
        assertEquals(DsqlService.ACTIVE, peers.getCluster(REGION, first.getIdentifier()).getStatus());
        assertEquals(DsqlService.CREATING, peers.getCluster("eu-west-3", second.getIdentifier()).getStatus());

        starting.get(second.getIdentifier()).accept(true);
        assertEquals(DsqlService.ACTIVE, peers.getCluster("eu-west-3", second.getIdentifier()).getStatus());
    }

    @Test
    void anUpdateLeavesWhatItDoesNotNameAsItWas() {
        when(keys.use(eq("CreateCluster"), any(), eq("alias/first"), anyString())).thenReturn(FIRST_KEY);
        DsqlCluster cluster = service.createCluster(REGION, false, "alias/first", null, null, "eu-west-2", null, null,
                false);

        service.updateCluster(REGION, cluster.getIdentifier(), null, null, null, null);

        DsqlCluster updated = service.getCluster(REGION, cluster.getIdentifier());
        assertEquals(false, updated.isDeletionProtectionEnabled());
        assertEquals(FIRST_KEY, updated.getKmsEncryptionKey());
        assertEquals("eu-west-2", updated.getWitnessRegion());
        assertEquals(List.of(cluster.getArn()), updated.getLinkedClusterArns());
    }

    @Test
    void aClusterHoldsTheKeyItsNameLedToForWhoeverAskedForIt() {
        Caller creator = Caller.role("arn:aws:iam::" + ACCOUNT + ":role/creator");
        Caller updater = Caller.role("arn:aws:iam::" + ACCOUNT + ":role/updater");
        String secondKey = FIRST_KEY.replace("first", "second");
        when(keys.use(eq("CreateCluster"), eq(creator), eq("alias/first"), anyString())).thenReturn(FIRST_KEY);
        String id = service.createCluster(REGION, false, "alias/first", null, null, null, null, null, false,
                ClusterSettings.NONE, creator).getIdentifier();
        String arn = service.getCluster(REGION, id).getArn();
        verify(keys).use("CreateCluster", creator, "alias/first", arn);
        assertEquals(FIRST_KEY, service.getCluster(REGION, id).getKmsEncryptionKey());

        when(keys.use("UpdateCluster", updater, "alias/second", arn)).thenReturn(secondKey);
        service.updateCluster(REGION, id, null, "alias/second", null, null, ClusterSettings.NONE, updater);
        verify(keys).use("UpdateCluster", updater, "alias/second", arn);
        assertEquals(secondKey, service.getCluster(REGION, id).getKmsEncryptionKey());

        service.updateCluster(REGION, id, null, "AWS_OWNED_KMS_KEY", null, null, ClusterSettings.NONE, updater);
        assertNull(service.getCluster(REGION, id).getKmsEncryptionKey());
        verifyNoMoreInteractions(keys);
    }

    @Test
    void aRefusedKeyMakesNoClusterAndChangesNothingOfOneThatIsThere() {
        String id = cluster().getIdentifier();
        AwsException refusal = new AwsException("AccessDeniedException", "not this key", 403);
        when(keys.use(anyString(), any(), anyString(), anyString())).thenThrow(refusal);

        assertSame(refusal, assertThrows(AwsException.class, () -> service.createCluster(REGION, false, "alias/first",
                null, null, null, null, null, false)));
        assertSame(refusal, assertThrows(AwsException.class, () -> service.updateCluster(REGION, id, true,
                "alias/first", "eu-west-2", null, new ClusterSettings(null, 7), null)));

        assertEquals(1, service.listClusters(REGION, null, null).clusters().size());
        DsqlCluster kept = service.getCluster(REGION, id);
        assertNull(kept.getKmsEncryptionKey());
        assertEquals(false, kept.isDeletionProtectionEnabled());
        assertNull(kept.getWitnessRegion());
        assertEquals(0, kept.getRecoveryPeriodInDays());
    }

    @Test
    void aClusterKeepsTheMetricGroupsAndTheRecoveryPeriodItWasCreatedWith() {
        DsqlCluster created = service.createCluster(REGION, false, null, null, null, null, null, null, false,
                new ClusterSettings(List.of("STATEMENT_STATISTICS"), 14), null);

        DsqlCluster stored = service.getCluster(REGION, created.getIdentifier());
        assertEquals(List.of("STATEMENT_STATISTICS"), stored.getMetricGroups());
        assertEquals(14, stored.getRecoveryPeriodInDays());
        assertNull(cluster().getMetricGroups());
        assertEquals(0, cluster().getRecoveryPeriodInDays());
    }

    @Test
    void anUpdateReplacesTheMetricGroupsAndLeavesWhatItDoesNotName() {
        DsqlCluster created = service.createCluster(REGION, false, null, null, null, null, null, null, false,
                new ClusterSettings(List.of("STATEMENT_STATISTICS"), 14), null);
        String id = created.getIdentifier();

        service.updateCluster(REGION, id, null, null, null, null, new ClusterSettings(null, 3), null);
        assertEquals(List.of("STATEMENT_STATISTICS"), service.getCluster(REGION, id).getMetricGroups());
        assertEquals(3, service.getCluster(REGION, id).getRecoveryPeriodInDays());

        service.updateCluster(REGION, id, null, null, null, null, new ClusterSettings(List.of(), null), null);
        assertNull(service.getCluster(REGION, id).getMetricGroups());
        assertEquals(3, service.getCluster(REGION, id).getRecoveryPeriodInDays());

        service.updateCluster(REGION, id, null, null, null, null, ClusterSettings.NONE, null);
        assertEquals(3, service.getCluster(REGION, id).getRecoveryPeriodInDays());
        service.updateCluster(REGION, id, null, null, null, null, new ClusterSettings(null, 0), null);
        assertEquals(0, service.getCluster(REGION, id).getRecoveryPeriodInDays());
    }

    @Test
    void aMetricGroupOrRecoveryPeriodDsqlHasNoValueForIsRefusedAndNothingIsChanged() {
        DsqlCluster created = service.createCluster(REGION, false, null, null, null, null, null, null, false,
                new ClusterSettings(List.of("STATEMENT_STATISTICS"), 14), null);
        String id = created.getIdentifier();
        List<ClusterSettings> refused = List.of(
                new ClusterSettings(List.of("OTHER"), null),
                new ClusterSettings(Collections.nCopies(21, "STATEMENT_STATISTICS"), null),
                new ClusterSettings(null, -1),
                new ClusterSettings(null, 36));

        for (ClusterSettings settings : refused) {
            AwsException createRefused = assertThrows(AwsException.class, () -> service.createCluster(REGION, false,
                    null, null, null, null, null, null, false, settings, null));
            assertEquals("ValidationException", createRefused.getErrorCode());
            AwsException updateRefused = assertThrows(AwsException.class,
                    () -> service.updateCluster(REGION, id, true, null, null, null, settings, null));
            assertEquals("ValidationException", updateRefused.getErrorCode());
        }

        assertEquals(1, service.listClusters(REGION, null, null).clusters().size());
        DsqlCluster stored = service.getCluster(REGION, id);
        assertEquals(false, stored.isDeletionProtectionEnabled());
        assertEquals(List.of("STATEMENT_STATISTICS"), stored.getMetricGroups());
        assertEquals(14, stored.getRecoveryPeriodInDays());
        service.createCluster(REGION, false, null, null, null, null, null, null, false,
                new ClusterSettings(Collections.nCopies(20, "STATEMENT_STATISTICS"), 35), null);
    }

    @Test
    void aClientTokenRepeatedWithOtherRecoverySettingsIsAConflict() {
        DsqlCluster first = service.createCluster(REGION, false, null, null, "token", null, null, null, false,
                new ClusterSettings(null, 7), null);

        DsqlCluster again = service.createCluster(REGION, false, null, null, "token", null, null, null, false,
                new ClusterSettings(null, 7), null);
        AwsException conflict = assertThrows(AwsException.class, () -> service.createCluster(REGION, false, null,
                null, "token", null, null, null, false, new ClusterSettings(null, 8), null));

        assertEquals(first.getIdentifier(), again.getIdentifier());
        assertEquals("ConflictException", conflict.getErrorCode());
    }

    @Test
    void aCloudFormationUpdateKeepsAPolicyItAlreadyHas() {
        String id = cluster().getIdentifier();
        String version = service.putClusterPolicy(REGION, id, deny("\"dsql:DbConnect\""), null, false);

        service.replaceClusterPolicy(REGION, id, deny("[\"dsql:DbConnect\"]"));
        assertEquals(version, service.getCluster(REGION, id).getPolicyVersion());
        service.replaceClusterPolicy(REGION, id, null);
        assertNull(service.getCluster(REGION, id).getPolicy());
    }

    @Test
    void listingRefusesWhatItCannotPage() {
        AwsException token = assertThrows(AwsException.class, () -> service.listClusters(REGION, null, "garbage"));
        assertEquals("Invalid pagination token. Request a new token and try again.", token.getMessage());
        assertEquals(Map.of("reason", "fieldValidationFailed", "fieldList", List.of(Map.of("name", "next-token",
                "message", "Invalid pagination token. Request a new token and try again."))), token.getExtendedData());
        AwsException tooMany = assertThrows(AwsException.class, () -> service.listClusters(REGION, 101, null));
        assertEquals("1 validation error detected: Value at 'maxResults' failed to satisfy constraint: Member must"
                + " have value less than or equal to 100", tooMany.getMessage());
        assertNull(tooMany.getExtendedData());
    }

    /**
     * A restart over the same storage starts every cluster's database again, and finishes a
     * deletion the stop interrupted.
     */
    @Test
    void aRestartBringsEveryClusterBackAndFinishesAnInterruptedDeletion() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlDataPlane stopping = mock(DsqlDataPlane.class);
        readyAtOnce(stopping);
        DsqlService before = service(storage, stopping);
        DsqlCluster kept = before.createCluster(REGION, false, null, null, null, null, null, null, false);
        DsqlCluster deleting = before.createCluster(REGION, false, null, null, null, null, null, null, false);
        // The stop comes before the database is gone, so the cluster stays DELETING.
        before.deleteCluster(REGION, deleting.getIdentifier());

        DsqlService after = service(storage, dataPlane);
        after.onStart(null);

        // Before the deletion goes on, which asks whether the cluster was there at the start.
        InOrder order = inOrder(dataPlane);
        order.verify(dataPlane).foundAtStart(named(deleting.getIdentifier()));
        order.verify(dataPlane).deprovision(named(deleting.getIdentifier()), anyBoolean(), any(), any());
        verify(dataPlane).foundAtStart(named(kept.getIdentifier()));
        verify(dataPlane).provision(argThat(cluster -> kept.getIdentifier().equals(cluster.getIdentifier())), any());
        assertEquals(DsqlService.ACTIVE, after.getCluster(REGION, kept.getIdentifier()).getStatus());
        assertThrows(AwsException.class, () -> after.getCluster(REGION, deleting.getIdentifier()));
    }

    @Test
    void getClusterResponseNeverCarriesTheBackendSecret() throws Exception {
        DsqlCluster cluster = cluster();
        cluster.setBackendSecret("c2VjcmV0");
        cluster.setPendingBackendRoles(List.of("dabc_admin"));
        DsqlController controller = new DsqlController(service, new RegionResolver(REGION, ACCOUNT));

        String got = mapper.writeValueAsString(controller.getCluster(null, cluster.getIdentifier()).getEntity());
        String listed = mapper.writeValueAsString(controller.listClusters(null, null, null).getEntity());

        for (String json : List.of(got, listed)) {
            assertTrue(json.contains(cluster.getIdentifier()), json);
            assertFalse(json.contains("backendSecret"), json);
            assertFalse(json.contains("c2VjcmV0"), json);
            assertFalse(json.contains("pendingBackendRoles"), json);
            assertFalse(json.contains("dabc_admin"), json);
        }
    }

    /**
     * Deleting a cluster saves the roles its deletion drops before any is dropped, so a deletion
     * the stop interrupts drops the same roles on the next start.
     */
    @Test
    void aDeletionKeepsTheRolesItDropsInStorage() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlDataPlane stopping = mock(DsqlDataPlane.class);
        readyAtOnce(stopping);
        doAnswer(call -> {
            call.<Consumer<List<String>>>getArgument(2).accept(List.of("dabc_app", "dabc_admin", "dsqlowner_abc"));
            return null;
        }).when(stopping).deprovision(any(), anyBoolean(), any(), any());
        DsqlService before = service(storage, stopping);
        DsqlCluster cluster = before.createCluster(REGION, false, null, null, null, null, null, null, false);

        before.deleteCluster(REGION, cluster.getIdentifier());

        DsqlCluster stored = storage.getForAccount(ACCOUNT, REGION + "::" + cluster.getIdentifier()).orElseThrow();
        assertEquals(List.of("dabc_app", "dabc_admin", "dsqlowner_abc"), stored.getPendingBackendRoles());
        assertEquals(DsqlService.DELETING, stored.getStatus());
    }

    @Test
    void purgingAnAccountRemovesTheDatabasesOfItsClustersAloneAndFailsWhileOneIsLeft() {
        String closed = "111111111111";
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlService service = service(storage, dataPlane);
        DsqlCluster open = service.createCluster(REGION, false, null, null, null, null, null, null, false);
        storeCluster(storage, closed, "first");
        storeCluster(storage, closed, "second");
        when(dataPlane.deprovisionNow(named("first"), anyBoolean(), any())).thenReturn(true);

        IllegalStateException left = assertThrows(IllegalStateException.class, () -> service.purgeAccount(closed));

        assertEquals("Could not remove the databases of DSQL clusters [second]", left.getMessage());
        when(dataPlane.deprovisionNow(any(), anyBoolean(), any())).thenReturn(true);
        service.purgeAccount(closed);
        verify(dataPlane, times(2)).deprovisionNow(named("first"), anyBoolean(), any());
        verify(dataPlane, times(2)).deprovisionNow(named("second"), anyBoolean(), any());
        verify(dataPlane, never()).deprovisionNow(named(open.getIdentifier()), anyBoolean(), any());
    }

    // Catches: a reset that wipes the clusters and leaves their containers, volumes or databases behind.
    @Test
    void aResetRemovesTheDatabasesOfEveryAccountWhileTheirClustersAreOnRecord() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlService service = service(storage, dataPlane);
        DsqlCluster created = service.createCluster(REGION, false, null, null, null, null, null, null, false);
        String own = created.getIdentifier();
        String arn = created.getArn();
        storeCluster(storage, "111111111111", "other");
        storage.getForAccount("111111111111", REGION + "::other").orElseThrow().setStatus(DsqlService.FAILED);
        List<String> removed = new CopyOnWriteArrayList<>();
        when(dataPlane.deprovisionForReset(any(), anyBoolean(), any())).thenAnswer(call -> {
            DsqlCluster cluster = call.getArgument(0);
            assertTrue(storage.getForAccount(cluster.getAccountId(), REGION + "::" + cluster.getIdentifier())
                    .isPresent());
            for (Runnable change : List.<Runnable>of(
                    () -> service.createCluster(REGION, false, null, null, null, null, null, null, false),
                    () -> service.deleteCluster(REGION, own),
                    () -> service.updateCluster(REGION, own, true, null, null, null),
                    () -> service.putClusterPolicy(REGION, own, "{}", null, false),
                    () -> service.deleteClusterPolicy(REGION, own, null),
                    () -> service.tagResource(REGION, arn, Map.of("team", "data")),
                    () -> service.untagResource(REGION, arn, List.of("team")))) {
                assertAwsError("ServiceUnavailable", 503, change);
            }
            removed.add(cluster.getIdentifier() + " failed=" + call.getArgument(1));
            return true;
        });

        StateResets.reset(wiping(storage), service);

        assertEquals(Set.of(own + " failed=false", "other failed=true"), Set.copyOf(removed));
        assertEquals(List.of(), storage.scanAllAccounts());
        assertEquals(DsqlService.ACTIVE, service.createCluster(REGION, false, null, null, null, null, null, null,
                false).getStatus());
    }

    // Catches: a cluster forgotten although its database is still there.
    @Test
    void aResetThatCannotRemoveADatabaseKeepsItsClusterAndTheStorageForTheNextOne() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlService service = service(storage, dataPlane);
        storeCluster(storage, ACCOUNT, "first");
        storeCluster(storage, ACCOUNT, "stuck");
        when(dataPlane.deprovisionForReset(named("first"), anyBoolean(), any())).thenReturn(true);
        StorageFactory factory = wiping(storage);

        assertThrows(IllegalStateException.class, () -> StateResets.reset(factory, service));

        verify(factory, never()).clearAll(anySet());
        assertEquals(List.of("stuck"),
                storage.scanAllAccounts().stream().map(DsqlCluster::getIdentifier).toList());
        when(dataPlane.deprovisionForReset(any(), anyBoolean(), any())).thenReturn(true);
        StateResets.reset(factory, service);
        verify(dataPlane, times(1)).deprovisionForReset(named("first"), anyBoolean(), any());
        assertEquals(List.of(), storage.scanAllAccounts());
    }

    // Catches: a database that comes up after the reset has read which there are.
    @Test
    void aResetIsRefusedWhileADatabaseStillStartsAndChangesNothing() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlService service = service(storage, dataPlane);
        when(dataPlane.awaitWork(any())).thenReturn(List.of(new Thread("dsql-start")));
        storeCluster(storage, ACCOUNT, "starting");

        assertAwsError("ServiceUnavailable", 503, () -> StateResets.reset(wiping(storage), service));

        verify(dataPlane, never()).deprovisionForReset(any(), anyBoolean(), any());
        assertEquals(1, storage.scanAllAccounts().size());
        service.createCluster(REGION, false, null, null, null, null, null, null, false);
    }

    private static StorageFactory wiping(AccountAwareStorageBackend<DsqlCluster> storage) {
        StorageFactory factory = mock(StorageFactory.class);
        doAnswer(call -> {
            storage.clear();
            return null;
        }).when(factory).clearAll(anySet());
        return factory;
    }

    private static void assertAwsError(String code, int status, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals(code, refused.getErrorCode());
        assertEquals(status, refused.getHttpStatus());
    }

    private static DsqlCluster named(String identifier) {
        return argThat(cluster -> cluster != null && identifier.equals(cluster.getIdentifier()));
    }

    private static void storeCluster(AccountAwareStorageBackend<DsqlCluster> storage, String account,
                                     String identifier) {
        DsqlCluster cluster = new DsqlCluster();
        cluster.setIdentifier(identifier);
        cluster.setRegion(REGION);
        cluster.setAccountId(account);
        cluster.setArn("arn:aws:dsql:" + REGION + ":" + account + ":cluster/" + identifier);
        cluster.setStatus(DsqlService.ACTIVE);
        storage.putForAccount(account, REGION + "::" + identifier, cluster);
    }

    /** The secret the backend generated while it started is saved with the cluster. */
    @Test
    void theBackendSecretIsSavedOnceTheDatabaseStarts() {
        AccountAwareStorageBackend<DsqlCluster> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        DsqlDataPlane starting = mock(DsqlDataPlane.class);
        doAnswer(call -> {
            // A copy, as storage that serializes would hand back, so only an explicit save keeps it.
            storage.putForAccount(ACCOUNT, REGION + "::" + call.<DsqlCluster>getArgument(0).getIdentifier(),
                    copy(call.getArgument(0)));
            call.<DsqlCluster>getArgument(0).setBackendSecret("c2VjcmV0");
            call.<Consumer<Boolean>>getArgument(1).accept(true);
            return null;
        }).when(starting).provision(any(), any());
        DsqlService started = service(storage, starting);

        DsqlCluster cluster = started.createCluster(REGION, false, null, null, null, null, null, null, false);

        assertEquals("c2VjcmV0", storage.getForAccount(ACCOUNT, REGION + "::" + cluster.getIdentifier())
                .orElseThrow().getBackendSecret());
    }

    private DsqlCluster copy(DsqlCluster cluster) {
        return JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build().convertValue(cluster, DsqlCluster.class);
    }

    /** Makes {@code plane} start every cluster's database at once. */
    private static void readyAtOnce(DsqlDataPlane plane) {
        doAnswer(call -> {
            call.<Consumer<Boolean>>getArgument(1).accept(true);
            return null;
        }).when(plane).provision(any(), any());
    }

    private DsqlService service(AccountAwareStorageBackend<DsqlCluster> storage, DsqlDataPlane plane) {
        return new DsqlService(storage, new RegionResolver(REGION, ACCOUNT), "localhost.floci.io", plane, principals,
                new IamPolicyEvaluator(mapper), mapper, keys, true);
    }

    private DsqlCluster cluster() {
        return service.createCluster(REGION, false, null, null, null, null, null, null, false);
    }

    /** A Deny to everyone outside one VPC, which the caller is not in. */
    private static String deny(String action) {
        String actions = action.startsWith("[") || action.startsWith("\"") ? action : "\"" + action + "\"";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"*\"},"
                + "\"Action\":" + actions + ",\"Resource\":\"*\",\"Condition\":{\"StringNotEquals\":"
                + "{\"aws:SourceVpc\":\"vpc-0123456789abcdef0\"}}}]}";
    }
}
