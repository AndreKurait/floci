package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.S3CfnProvisioner;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A stack update that moved a bucket policy onto the bucket another policy resource wrote to, and then failed, through
 * the real stack engine and the bucket policy provisioner, while the policy of the other resource could not be written
 * back. The rollback puts back everything else and reports that one resource; a rollback of it that is skipped, and a
 * later update, must not take the policy off the bucket either. Then the same for policies the failed update itself had
 * written: none of them is on a bucket once the rollback is through.
 */
class CloudFormationBucketPolicyPutBackFailureTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MOVED_POLICY = "{\"Version\":\"2012-10-17\"}";
    private static final String OTHERS_POLICY = "{\"Version\":\"2008-10-17\"}";
    private static final String ALLOWED = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*BucketPolicy","Resource":"*"}]}""";

    private final Map<String, String> held = new ConcurrentHashMap<>();
    private volatile boolean otherPolicyCannotBeWritten;
    /** The policies that cannot be written from when the update has failed. */
    private volatile Set<String> refusedInTheRollback = Set.of();
    private volatile boolean updateFailed;
    private volatile String movedBucket;
    /** What the deployer may do, while access is enforced. */
    private volatile String deployer = ALLOWED;
    private S3Service s3;
    private CloudFormationService cfn;
    private int changeSets;

    @BeforeEach
    void setUp() {
        s3 = mock(S3Service.class);
        doAnswer(i -> {
            String bucket = i.getArgument(0);
            String policy = i.getArgument(1);
            updateFailed |= "bad".equals(bucket);
            boolean refused = "bad".equals(bucket) || updateFailed && refusedInTheRollback.contains(policy)
                    || otherPolicyCannotBeWritten && "b".equals(bucket) && OTHERS_POLICY.equals(policy);
            if (refused) {
                throw new AwsException("AccessDenied", "cannot write the policy of " + bucket, 403);
            }
            held.put(bucket, policy);
            return null;
        }).when(s3).putBucketPolicy(anyString(), anyString());
        doAnswer(i -> {
            held.remove(i.<String>getArgument(0));
            return null;
        }).when(s3).deleteBucketPolicy(anyString());
        when(s3.getBucketPolicy(anyString())).thenAnswer(i -> {
            String stored = held.get(i.<String>getArgument(0));
            if (stored == null) {
                throw new AwsException("NoSuchBucketPolicy", "The bucket policy does not exist", 404);
            }
            return stored;
        });
        start(CfnResourceAccesses.unchecked());
    }

    private void start(CfnResourceAccess access) {
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(new S3CfnProvisioner(s3))), null, null, access);
        CfnReadAccess reads = mock(CfnReadAccess.class);
        when(reads.secretString(eq("moved-bucket"), any(), any(), eq(REGION))).thenAnswer(i -> movedBucket);
        cfn = CloudFormationServiceFixture.create(dispatcher, reads);
    }

    @AfterEach
    void close() {
        cfn.stop();
    }

    // Guard, passes without the fix too: the rollback already puts back every other resource before it reports.
    @Test
    void aPolicyThatCannotBePutBackIsTheOnlyResourceTheRollbackReports() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();

        Stack stack = stack();
        assertEquals("UPDATE_ROLLBACK_FAILED", stack.getStatus());
        assertEquals("The following resource(s) failed to roll back: [Moved].", stack.getStatusReason());
        assertEquals("UPDATE_FAILED", statusOf("Moved"));
        assertEquals("UPDATE_COMPLETE", statusOf("Later"));
        assertEquals("{\"Version\":\"2013-01-01\"}", held.get("c"));
        assertEquals(MOVED_POLICY, held.get("a"));
    }

    // Catches: a cleanup after a skipped rollback taking the policy off the bucket of the resource that owns it.
    @Test
    void aSkippedRollbackAndALaterUpdateDoNotTakeThePolicyOffTheOtherResourcesBucket() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack().getStatus());
        otherPolicyCannotBeWritten = false;

        deploy(template("a", MOVED_POLICY, "2013-03-01", "d"));

        assertEquals("UPDATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(OTHERS_POLICY, held.get("b"));
    }

    // Catches: the put-back being lost when the later update also edits the resource whose rollback was skipped.
    @Test
    void aLaterUpdateOfTheSkippedPolicyStillPutsTheOtherResourcesPolicyBack() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        otherPolicyCannotBeWritten = false;

        deploy(template("a", "{\"Version\":\"2012-11-17\"}", "2013-01-01", "d"));

        assertEquals("UPDATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(OTHERS_POLICY, held.get("b"));
        assertEquals("{\"Version\":\"2012-11-17\"}", held.get("a"));
    }

    // Catches: a cleanup that cannot put the policy back taking the policy off instead.
    @Test
    void aLaterUpdateThatStillCannotPutThePolicyBackLeavesTheBucketAsItIs() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);

        deploy(template("a", MOVED_POLICY, "2013-03-01", "d"));

        assertEquals(MOVED_POLICY, held.get("b"), "the bucket must keep the policy it holds");
    }

    // Catches: the same move tried again after a skipped rollback, and rolled back too, clearing the bucket. The stack
    // reports the policy, as what the secret had is not known, but both buckets have the policy they had.
    @Test
    void aSecondAttemptOfTheMoveThatIsRolledBackPutsTheOtherResourcesPolicyBack() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        otherPolicyCannotBeWritten = false;

        deploy(template("b", MOVED_POLICY, "2013-02-01", "bad"));

        assertReportsOnlyTheMovedPolicy(", and it is not known what value it had.");
        assertEquals(OTHERS_POLICY, held.get("b"));
        assertEquals(MOVED_POLICY, held.get("a"));
    }

    // Guard, passes without the fix too: the policy of a failed update, which a skipped rollback left on the bucket, is
    // reported when a later update that moves it off is rolled back, as the previous template's cannot be written.
    @Test
    void aPolicyThatASkippedRollbackLeftIsReportedAfterAMove() throws Exception {
        String failed = text("2012-11-17");
        deploy(template("a", MOVED_POLICY, "2013-01-01", "d"));
        refusedInTheRollback = Set.of(MOVED_POLICY);
        deploy(template("a", failed, "2013-02-01", "bad"));
        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus(), stack().getStatusReason());
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(failed, held.get("a"));
        refusedInTheRollback = Set.of();

        deploy(template("b", MOVED_POLICY, "2013-02-01", "bad"));

        assertReportsOnlyTheMovedPolicy(", and it is not known what value it had.");
        assertEquals(OTHERS_POLICY, held.get("b"));
        assertEquals(failed, held.get("a"));
    }

    // Guard: the same move tried again after a skipped rollback and completing keeps the policy it writes.
    @Test
    void aSecondAttemptOfTheMoveThatCompletesKeepsThePolicyItWrote() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        otherPolicyCannotBeWritten = false;

        deploy(template("b", MOVED_POLICY, "2013-02-01", "d"));

        assertEquals("UPDATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(MOVED_POLICY, held.get("b"));
    }

    // Catches: a retry that fails though the policy can be written now, as the bucket's former name is not known.
    @Test
    void aRetriedRollbackPutsTheOtherResourcesPolicyBackOnceItCanBeWritten() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        otherPolicyCannotBeWritten = false;

        cfn.continueUpdateRollback("stack", List.of(), false, REGION).get(30, TimeUnit.SECONDS);

        assertMovedBack();
    }

    // Guard, passes without the fix too: the stack reports the policy where the bucket it left does not have it any
    // more, as the previous one is to be written again and what the secret had is not known.
    @Test
    void aPolicyThatIsNotOnTheBucketItLeftIsReported() throws Exception {
        deploy(template("a", MOVED_POLICY, "2013-01-01", "d"));
        held.remove("a");

        deploy(template("b", MOVED_POLICY, "2013-02-01", "bad"));

        assertReportsOnlyTheMovedPolicy(" and no longer resolves to the value it was last written with.");
        assertEquals(OTHERS_POLICY, held.get("b"));
    }

    // Catches: the policy of the failed update, which no resource has then, coming back with the continued rollback of
    // the one written over it, also where that one is the policy the bucket had before the update.
    @ParameterizedTest
    @ValueSource(strings = {"2010-01-03", "2010-01-01"})
    void aPolicyThatWasChangedAndWrittenOverInOneUpdateIsAsItWas(String second) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01")));

        failWhereCannotBePutBack(Set.of("2010-01-02"), policy("First", "b", "2010-01-02"),
                policy("Second", "b", second, "First"), policy("Fail", "bad", "2010-01-09", "Second"));

        assertRollsBackBut("Second", Map.of("b", text("2010-01-01")));
        continueRollback();
        assertRolledBack(Map.of("b", text("2010-01-01")));
    }

    // Catches: the same for a policy the update moved to a bucket that had none.
    @Test
    void aBucketThatAPolicyMovedToAndAnotherWasWrittenOverHasNone() throws Exception {
        deploy(policies(policy("Moved", "a", "2010-01-01")));

        failWhereCannotBePutBack(Set.of("2010-01-02"), policy("Moved", "b", "2010-01-02"),
                policy("New", "b", "2010-01-03", "Moved"), policy("Fail", "bad", "2010-01-09", "New"));

        assertRollsBackBut("New", Map.of("a", text("2010-01-01")));
        continueRollback();
        assertRolledBack(Map.of("a", text("2010-01-01")));
    }

    // Catches: the same for a policy the update added.
    @Test
    void aBucketThatGotTwoPoliciesInTheFailedUpdateHasNone() throws Exception {
        deploy(policies(policy("Kept", "a", "2010-01-01")));

        failWhereCannotBePutBack(Set.of("2010-01-02"), policy("Kept", "a", "2010-01-01"),
                policy("New", "b", "2010-01-02"), policy("Newer", "b", "2010-01-03", "New"),
                policy("Fail", "bad", "2010-01-09", "Newer"));

        assertRollsBackBut("Newer", Map.of("a", text("2010-01-01")));
        assertFalse(stack().getResources().containsKey("New"));
        continueRollback();
        assertRolledBack(Map.of("a", text("2010-01-01")));
    }

    // Catches: a rollback that looks no further than the policy written over its own, where two were written over it.
    @ParameterizedTest
    @CsvSource({"2010-01-03, Third", "2010-01-02;2010-01-03, 'Second, Third'"})
    void aPolicyThatWasChangedAndTwiceWrittenOverIsAsItWas(String refused, String failing) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01")));

        failWhereCannotBePutBack(Set.of(refused.split(";")), policy("First", "b", "2010-01-02"),
                policy("Second", "b", "2010-01-03", "First"), policy("Third", "b", "2010-01-04", "Second"),
                policy("Fail", "bad", "2010-01-09", "Third"));

        assertRollsBackBut(failing, Map.of("b", text("2010-01-01")));
        continueRollback();
        assertRolledBack(Map.of("b", text("2010-01-01")));
    }

    // Catches: the same where both policies were there before, and the one the update wrote last cannot be undone. The
    // continued rollback must not take the policy the other has again for the one it wrote, and write over it.
    @ParameterizedTest
    @ValueSource(strings = {"2010-01-02", "2010-01-03"})
    void aPolicyThatWasChangedUnderAnotherOneIsAsItWas(String first) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Last", "b", "2010-01-03", "First")));

        failWhereCannotBePutBack(Set.of("2010-01-04"), policy("Last", "b", "2010-01-04"),
                policy("First", "b", first, "Last"), policy("Fail", "bad", "2010-01-09", "First"));

        assertRollsBackBut("First", Map.of("b", text("2010-01-03")));
        continueRollback();
        assertRolledBack(Map.of("b", text("2010-01-03")));
    }

    // Catches: a rollback to the last stable template that takes the policy it has just written back for one that is
    // still to undo, as it was written over that of a new resource, and puts back the policy of the failed update.
    @ParameterizedTest
    @ValueSource(strings = {"2010-01-03", "2010-01-01"})
    void aRollbackStackAfterADisabledRollbackLeavesTheStablePolicy(String added) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("New", "b", added, "First"),
                policy("Fail", "bad", "2010-01-09", "New"));
        assertEquals(Map.of("b", text(added)), held);

        rollbackStack();

        assertRolledBack(Map.of("b", text("2010-01-01")));
        assertFalse(stack().getResources().containsKey("New"));
    }

    // Catches: a rollback to the last stable template that writes the policy it takes back over the one the bucket had,
    // so that a Deny which only that one has is missing while the stack is said to be rolled back.
    @ParameterizedTest
    @CsvSource({
        "2010-01-02, 2010-01-03", // First alone is changed
        "2010-01-01, 2010-01-04", // Second alone
        "2010-01-02, 2010-01-04", // both
        "2010-01-03, 2010-01-04", // both, and First has what Second had
    })
    void aRollbackStackAfterADisabledRollbackLeavesThePolicyThatWasLast(String first, String second) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        assertEquals(Map.of("b", text("2010-01-03")), held);
        failAndKeep(policy("First", "b", first), policy("Second", "b", second, "First"),
                policy("Fail", "bad", "2010-01-09", "Second"));
        rollbackStack();
        assertRolledBack(Map.of("b", text("2010-01-03")));

        // The same with the other order of the writes, and with the older one written last.
        failAndKeep(policy("Second", "b", second), policy("First", "b", first, "Second"),
                policy("Fail", "bad", "2010-01-09", "First"));
        rollbackStack();
        assertRolledBack(Map.of("b", text("2010-01-03")));
        deploy(policies(policy("First", "b", "2010-01-05"), policy("Second", "b", "2010-01-03", "First")));
        assertEquals(Map.of("b", text("2010-01-05")), held);
        failAndKeep(policy("First", "b", first), policy("Second", "b", second, "First"),
                policy("Fail", "bad", "2010-01-09", "Second"));
        rollbackStack();
        assertRolledBack(Map.of("b", text("2010-01-05")));
    }

    // Catches: the policy of the last stable state forgotten, or taken from the first of two failed updates, and one
    // not put back as the second gave the older policy its former text again: with access enforced, a resource that did
    // not change is not provisioned.
    @ParameterizedTest
    @CsvSource({"2010-01-05, false", "2010-01-01, false", "2010-01-05, true", "2010-01-01, true"})
    void aRollbackStackAfterTwoFailedUpdatesLeavesThePolicyThatWasLast(String second, boolean enforced)
            throws Exception {
        if (enforced) {
            enforceAccess();
        }
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-09", "First"));
        failAndKeep(policy("First", "b", second), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-08", "First"));
        assertEquals(Map.of("b", text(second)), held);

        rollbackStack();

        assertRolledBack(Map.of("b", text("2010-01-03")));
    }

    // Catches: a bucket that keeps the policy of an earlier failed update, or one from outside the stack, where a later
    // update could not write its own: the rollback writes that of the template then.
    @ParameterizedTest
    @ValueSource(strings = {"rollback skipped", "changed outside", "removed outside"})
    void aPolicyThatCannotBeWrittenIsThatOfTheTemplateAgain(String before) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01")));
        leaveAnotherPolicy(before, "2010-01-01", policy("First", "b", "2010-01-02"));
        updateFailed = true;
        refusedInTheRollback = Set.of(text("2010-01-03"));

        deploy(policies(policy("First", "b", "2010-01-03")));

        assertRolledBack(Map.of("b", text("2010-01-01")));
    }

    // Catches: the older of two policies back on a bucket that had neither of the two when a later update began: that
    // of an update whose rollback was skipped, one from outside the stack, or none.
    @ParameterizedTest
    @CsvSource({
            "rollback skipped, rolled back, 2010-01-02", "rollback skipped, not written, 2010-01-02",
            "rollback skipped, RollbackStack, 2010-01-03",
            "rollback skipped, RollbackStack not written, 2010-01-03",
            "rollback skipped, RollbackStack written again, 2010-01-03",
            "changed outside, rolled back, 2011-11-11", "changed outside, not written, 2011-11-11",
            "changed outside, RollbackStack, 2011-11-11",
            "changed outside, RollbackStack not written, 2011-11-11",
            "changed outside, RollbackStack written again, 2011-11-11",
            "removed outside, rolled back,", "removed outside, not written,", "removed outside, RollbackStack,",
            "removed outside, RollbackStack not written,", "removed outside, RollbackStack written again,"})
    void aBucketOfTwoPoliciesHasWhatTheFailedUpdateFound(String before, String way, String left) throws Exception {
        String second = policy("Second", "b", "2010-01-03", "First");
        deploy(policies(policy("First", "b", "2010-01-01"), second));
        leaveAnotherPolicy(before, "2010-01-03", policy("First", "b", "2010-01-02"), second);
        updateFailed = way.contains("written");
        refusedInTheRollback = way.contains("written") ? Set.of(text("2010-01-04")) : Set.of();
        String fail = policy("Fail", "bad", "2010-01-09", "First");
        String[] update = {policy("First", "b", "2010-01-04"), second, fail};

        if (way.startsWith("RollbackStack")) {
            failAndKeep(update);
            assertEquals(way.contains("written") ? "UPDATE_FAILED" : "UPDATE_COMPLETE", statusOf("First"));
            if (way.endsWith("again")) {
                // It has not changed since, but the update before it failed for this resource.
                failAndKeep(policy("First", "b", "2010-01-01"), second, fail);
                assertEquals(Map.of("b", text("2010-01-01")), held);
            }
            rollbackStack();
        } else {
            deploy(policies(update));
        }

        assertRolledBack(left == null ? Map.of() : Map.of("b", text(left)));
    }

    // Catches: the same with three, where the ones that the update changed are each put back to what the other wrote.
    @ParameterizedTest
    @CsvSource({"false, 2010-01-05", "true, 2010-01-05", "false, 2011-11-11", "true, 2011-11-11", "false,", "true,"})
    void aBucketOfThreePoliciesHasWhatTheFailedUpdateFound(boolean disableRollback, String found) throws Exception {
        String third = policy("Third", "b", "2010-01-05", "Second");
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First"), third));
        assertEquals(Map.of("b", text("2010-01-05")), held);
        if (found == null) {
            held.remove("b");
        } else {
            held.put("b", text(found));
        }
        String[] update = {policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-04", "First"), third,
            policy("Fail", "bad", "2010-01-09", "Third")};

        if (disableRollback) {
            failAndKeep(update);
            assertEquals(Map.of("b", text("2010-01-04")), held);
            rollbackStack();
        } else {
            deploy(policies(update));
        }

        assertRolledBack(found == null ? Map.of() : Map.of("b", text(found)));
    }

    // Catches: a policy from outside the stack lost for good where an update writes one of two over it whose text is as
    // it was.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPolicyFromOutsideIsBackAfterAnUpdateOfTheMetadataOfOneOfTwo(boolean disableRollback) throws Exception {
        String first = policy("First", "b", "2010-01-01");
        String second = policy("Second", "b", "2010-01-03", "First");
        deploy(policies(first, second));
        held.put("b", text("2011-11-11"));
        String[] update = {first, second.replace("\"Type\"", "\"Metadata\":{\"Owner\":\"team\"},\"Type\""),
            policy("Fail", "bad", "2010-01-09", "Second")};

        if (disableRollback) {
            failAndKeep(update);
            rollbackStack();
        } else {
            deploy(policies(update));
        }

        assertRolledBack(Map.of("b", text("2011-11-11")));
    }

    /**
     * Leaves the bucket b, which has the policy {@code stable}, with the one an update with {@code changed} gave it, as
     * the rollback of First is skipped, with one from outside the stack, or with none.
     */
    private void leaveAnotherPolicy(String before, String stable, String... changed) throws Exception {
        if ("changed outside".equals(before)) {
            held.put("b", text("2011-11-11"));
        } else if ("removed outside".equals(before)) {
            held.remove("b");
        } else {
            failWhereCannotBePutBack(Set.of(stable),
                    with(new String[] {policy("Fail", "bad", "2010-01-09", "First")}, changed));
            assertRollsBackBut("First", Map.of("b", text("2010-01-02")));
            cfn.continueUpdateRollback("stack", List.of("First"), false, REGION).get(30, TimeUnit.SECONDS);
        }
    }

    // Catches: the policy that a failed update gave a bucket without one deleted for a role that may not delete it.
    @Test
    void aRollbackStackThatMayNotDeleteThePolicyOfTheFailedUpdateFails() throws Exception {
        enforceAccess();
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        held.remove("b");
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-09", "First"));
        deployer = ALLOWED.replace("s3:*BucketPolicy", "s3:PutBucketPolicy");

        rollbackStack();

        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus(), stack().getStatusReason());
        assertEquals("UPDATE_FAILED", statusOf("First"));
        assertEquals(Map.of("b", text("2010-01-02")), held);
        deployer = ALLOWED;
        continueRollback();
        assertRolledBack(Map.of());
    }

    // Catches: a failed update of the older policy, which wrote nothing, undone by writing its previous policy over the
    // one that the newer resource wrote in the same update.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOlderPolicyThatCannotBeWrittenLeavesTheOneWrittenInTheSameUpdate(boolean disableRollback)
            throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        if (disableRollback) {
            failAndKeep(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-04", "First"),
                    policy("Fail", "bad", "2010-01-09", "Second"));
        }
        updateFailed = true;
        refusedInTheRollback = Set.of(text("2010-01-05"));
        String first = policy("First", "b", "2010-01-05", "Second");
        if (disableRollback) {
            failAndKeep(first, policy("Second", "b", "2010-01-03"));
            assertEquals(Map.of("b", text("2010-01-03")), held);
            rollbackStack();
        } else {
            deploy(policies(first, policy("Second", "b", "2010-01-04")));
        }

        assertRolledBack(Map.of("b", text("2010-01-03")));
    }

    // Catches: the policy of the last stable state forgotten where the second failed update is undone for the older
    // policy, which could not be written, so that the bucket has that of the older one.
    @Test
    void aRollbackStackAfterAnUpdateThatFailedForTheOlderPolicyLeavesThePolicyThatWasLast() throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-09", "First"));
        refusedInTheRollback = Set.of(text("2010-01-05"));
        failAndKeep(policy("First", "b", "2010-01-05"), policy("Second", "b", "2010-01-03", "First"));
        assertEquals("UPDATE_FAILED", statusOf("First"));
        assertEquals(Map.of("b", text("2010-01-02")), held);

        rollbackStack();

        assertRolledBack(Map.of("b", text("2010-01-03")));
    }

    // Catches: that policy written for a role that may not write one, or left out without a word.
    @Test
    void aRollbackStackThatMayNotWriteThePolicyThatWasLastFails() throws Exception {
        enforceAccess();
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-09", "First"));
        failAndKeep(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-08", "First"));
        deployer = ALLOWED.replace("s3:*BucketPolicy", "s3:DeleteBucketPolicy");

        rollbackStack();

        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus(), stack().getStatusReason());
        assertEquals("UPDATE_FAILED", statusOf("First"));
        assertEquals(Map.of("b", text("2010-01-01")), held);
        deployer = ALLOWED;
        continueRollback();
        assertRolledBack(Map.of("b", text("2010-01-03")));
    }

    // Catches: a policy that a later one of two failed updates added, whose undo puts back what it found, which is that
    // of the older policy: also where it has the text of the newer one, which is given another name in that update.
    @ParameterizedTest
    @CsvSource({
        "2010-01-02, 2010-01-04, true",
        "2010-01-01, 2010-01-04, true",
        "2010-01-02, 2010-01-03, true",
        "2010-01-01, 2010-01-03, true",
        "2010-01-01, 2010-01-04, false",
        "2010-01-02, 2010-01-03, false",
        "2010-01-01, 2010-01-03, false",
    })
    void aRollbackStackAfterAPolicyWasAddedLeavesThePolicyThatWasLast(String first, String added, boolean keepsSecond)
            throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", "2010-01-03", "First"),
                policy("Fail", "bad", "2010-01-09", "First"));
        String second = policy("Second", "b", "2010-01-03", "First");
        String fail = policy("Fail", "bad", "2010-01-08", "New");
        failAndKeep(keepsSecond
                ? new String[] {policy("First", "b", first), second, policy("New", "b", added, "Second"), fail}
                : new String[] {policy("First", "b", first), policy("New", "b", added, "First"), fail});
        assertEquals(Map.of("b", text(added)), held);

        rollbackStack();

        assertRolledBack(Map.of("b", text("2010-01-03")));
        assertEquals(Set.of("First", "Second"), stack().getResources().keySet());
    }

    // Catches: a policy that one failed update added and a later one changed, which is then the last applied one, so
    // that it is not deleted and the bucket keeps it.
    @ParameterizedTest
    @CsvSource({"2010-01-01, First", "2010-01-02, First", "2010-01-01, 'First,Second'", "2010-01-02, 'First,Second'"})
    void aRollbackStackAfterAnAddedPolicyWasChangedLeavesThePolicyThatWasLast(String first, String stable)
            throws Exception {
        List<String> names = List.of(stable.split(","));
        String last = names.contains("Second") ? "2010-01-03" : "2010-01-01";
        String[] second = names.contains("Second") ? new String[] {policy("Second", "b", "2010-01-03", "First")}
                : new String[0];
        deploy(policies(with(second, policy("First", "b", "2010-01-01"))));
        failAndKeep(with(second, policy("First", "b", "2010-01-01"), policy("New", "b", "2010-01-04", names.getLast()),
                policy("Fail", "bad", "2010-01-09", "New")));
        failAndKeep(with(second, policy("First", "b", first), policy("New", "b", "2010-01-05", names.getLast()),
                policy("Fail", "bad", "2010-01-08", "New")));
        assertEquals(Map.of("b", text("2010-01-05")), held);

        rollbackStack();

        assertRolledBack(Map.of("b", text(last)));
        assertEquals(Set.copyOf(names), stack().getResources().keySet());
    }

    // Catches: an update after a failed one taken for a rollback, so that the bucket has a policy that the update takes
    // off or changes. One that moves it is refused: an update without rollback replaces nothing.
    @ParameterizedTest
    @CsvSource({
        "2010-01-03, 2010-01-04", // the failed update left Second as it was, this one changes it
        "2010-01-04, 2010-01-04", // it changed Second, too, and this one leaves that
        "2010-01-03, ",           // this one removes Second
    })
    void anUpdateAfterAFailedOneWritesWhatItsTemplateHas(String failed, String then) throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01"), policy("Second", "b", "2010-01-03", "First")));
        failAndKeep(policy("First", "b", "2010-01-02"), policy("Second", "b", failed, "First"),
                policy("Fail", "bad", "2010-01-09", "Second"));

        String first = policy("First", "b", "2010-01-01");
        updateWithoutRollback(then == null ? new String[] {first}
                : new String[] {first, policy("Second", "b", then, "First")});

        assertEquals("UPDATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(Map.of("b", text(then == null || failed.equals(then) ? "2010-01-01" : then)), held);
    }

    /** From here on, the deployer may do no more than {@link #deployer} says. */
    private void enforceAccess() {
        cfn.stop();
        start(CfnResourceAccesses.enforcing(() -> deployer));
    }

    private static String[] with(String[] more, String... policies) {
        return Stream.concat(Arrays.stream(policies), Arrays.stream(more)).toArray(String[]::new);
    }

    private void failAndKeep(String... policies) throws Exception {
        updateWithoutRollback(policies);
        assertEquals("UPDATE_FAILED", stack().getStatus(), stack().getStatusReason());
    }

    private void updateWithoutRollback(String... policies) throws Exception {
        String changeSet = "change-" + (++changeSets);
        cfn.createChangeSet("stack", changeSet, "UPDATE", policies(policies), null, Map.of(), List.of(), Map.of(),
                REGION, ACCOUNT);
        cfn.executeChangeSetWithToken("stack", changeSet, REGION, true, null).get(30, TimeUnit.SECONDS);
    }

    private void rollbackStack() throws Exception {
        cfn.rollbackStack("stack", false, REGION, null, null, null).done().get(30, TimeUnit.SECONDS);
    }

    // Catches: a new resource that could not be undone and is tried again taken for one whose write stands, so that the
    // other new one leaves the bucket to it, and the bucket keeps a policy only the failed update had. Where the bucket
    // had a policy from outside the stack, no resource has that one, and each put-back depends on the one before it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackStackOfTwoAddedPoliciesLeavesTheStableOneWhereOneCannotBePutBack(boolean changedOutside)
            throws Exception {
        deploy(policies(policy("First", "b", "2010-01-01")));
        if (changedOutside) {
            held.put("b", text("2009-01-01"));
            failAndKeep(policy("First", "b", "2010-01-04"), policy("Fail", "bad", "2010-01-08", "First"));
        }
        failAndKeep(policy("First", "b", "2010-01-01"), policy("New", "b", "2010-01-02", "First"),
                policy("Newer", "b", "2010-01-03", "New"), policy("Fail", "bad", "2010-01-09", "Newer"));
        assertEquals(Map.of("b", text("2010-01-03")), held);
        refusedInTheRollback = Set.of(text("2010-01-02"));

        rollbackStack();

        assertRolledBack(Map.of("b", text("2010-01-01")));
        assertEquals(Set.of("First"), stack().getResources().keySet());
    }

    // Catches: the clean-up of a policy whose rollback was skipped putting back what the other resource had before the
    // update that has just changed it.
    @Test
    void aChangeOfTheOtherPolicyAfterASkippedRollbackStays() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        cfn.continueUpdateRollback("stack", List.of("Moved"), false, REGION).get(30, TimeUnit.SECONDS);
        otherPolicyCannotBeWritten = false;

        deploy(template("a", MOVED_POLICY, "2013-01-01", "d").replace(OTHERS_POLICY, text("2009-10-17")));

        assertEquals("UPDATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(text("2009-10-17"), held.get("b"));
        assertEquals(MOVED_POLICY, held.get("a"));
    }

    private void failWhereCannotBePutBack(Set<String> versions, String... policies) throws Exception {
        assertEquals("CREATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        refusedInTheRollback = versions.stream().map(CloudFormationBucketPolicyPutBackFailureTest::text)
                .collect(Collectors.toSet());
        deploy(policies(policies));
    }

    private void continueRollback() throws Exception {
        refusedInTheRollback = Set.of();
        cfn.continueUpdateRollback("stack", List.of(), false, REGION).get(30, TimeUnit.SECONDS);
    }

    private void assertRollsBackBut(String failing, Map<String, String> policies) {
        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus());
        assertEquals("The following resource(s) failed to roll back: [" + failing + "].", stack().getStatusReason());
        assertEquals(policies, held);
    }

    private void assertRolledBack(Map<String, String> policies) {
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack().getStatus(), stack().getStatusReason());
        assertEquals(policies, held);
    }

    private static String policies(String... policies) {
        return "{\"Resources\":{" + String.join(",", policies) + "}}";
    }

    private static String policy(String logicalId, String bucket, String version, String... dependsOn) {
        return """
                "%s":{"Type":"AWS::S3::BucketPolicy","DependsOn":[%s],
                  "Properties":{"Bucket":"%s","PolicyDocument":%s}}""".formatted(logicalId,
                Arrays.stream(dependsOn).map(id -> '"' + id + '"').collect(Collectors.joining(",")), bucket,
                text(version));
    }

    private static String text(String version) {
        return "{\"Version\":\"" + version + "\"}";
    }

    private void assertMovedBack() {
        assertRolledBack(Map.of("a", MOVED_POLICY, "b", OTHERS_POLICY, "c", "{\"Version\":\"2013-01-01\"}",
                "d", "{\"Version\":\"2014-10-17\"}"));
        assertEquals("a", stack().getResources().get("Moved").getPhysicalId());
    }

    private void assertReportsOnlyTheMovedPolicy(String why) {
        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus());
        assertEquals("The following resource(s) failed to roll back: [Moved].", stack().getStatusReason());
        assertEquals("Not rolled back: Bucket reads a dynamic reference (secretsmanager)" + why,
                stack().getResources().get("Moved").getStatusReason());
    }

    /** Moved takes the policy of bucket b over from Other, then Fail is refused, and Other's policy cannot go back. */
    private void createAndFailAnUpdateThatMovesThePolicy() throws Exception {
        deploy(template("a", MOVED_POLICY, "2013-01-01", "d"));
        assertEquals("CREATE_COMPLETE", stack().getStatus(), stack().getStatusReason());
        otherPolicyCannotBeWritten = true;
        deploy(template("b", MOVED_POLICY, "2013-02-01", "bad"));
        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus());
    }

    /** The template, once the secret that names the bucket of Moved has {@code bucket}. */
    private String template(String bucket, String movedPolicy, String laterVersion, String failingBucket) {
        movedBucket = bucket;
        return """
                {"Resources":{
                  "Other":{"Type":"AWS::S3::BucketPolicy","Properties":{"Bucket":"b",
                    "PolicyDocument":%s}},
                  "Moved":{"Type":"AWS::S3::BucketPolicy","Properties":{
                    "Bucket":"{{resolve:secretsmanager:moved-bucket}}",
                    "PolicyDocument":%s}},
                  "Later":{"Type":"AWS::S3::BucketPolicy","Properties":{"Bucket":"c",
                    "PolicyDocument":{"Version":"%s"}}},
                  "Fail":{"Type":"AWS::S3::BucketPolicy","DependsOn":["Moved","Later"],"Properties":{"Bucket":"%s",
                    "PolicyDocument":{"Version":"2014-10-17"}}}
                }}""".formatted(OTHERS_POLICY, movedPolicy, laterVersion, failingBucket);
    }

    private void deploy(String template) throws Exception {
        String changeSet = "change-" + (++changeSets);
        String type = changeSets == 1 ? "CREATE" : "UPDATE";
        cfn.createChangeSet("stack", changeSet, type, template, null, Map.of(), List.of(), Map.of(), REGION, ACCOUNT);
        cfn.executeChangeSet("stack", changeSet, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
    }

    private String statusOf(String logicalId) {
        return cfn.describeStackResources("stack", REGION).stream()
                .filter(resource -> logicalId.equals(resource.getLogicalId()))
                .findFirst().orElseThrow().getStatus();
    }

    private Stack stack() {
        return cfn.describeStacks("stack", REGION, ACCOUNT).getFirst();
    }
}
