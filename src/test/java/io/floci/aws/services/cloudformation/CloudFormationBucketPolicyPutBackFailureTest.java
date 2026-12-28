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
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * later update, must not take the policy off the bucket either. A template that names the bucket is refused before
 * that ({@link CfnResourceClaims}); a secret that names it has only its value of now, so the stack cannot tell that the
 * bucket is another one.
 */
class CloudFormationBucketPolicyPutBackFailureTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MOVED_POLICY = "{\"Version\":\"2012-10-17\"}";
    private static final String OTHERS_POLICY = "{\"Version\":\"2008-10-17\"}";

    private final Map<String, String> held = new ConcurrentHashMap<>();
    private volatile boolean otherPolicyCannotBeWritten;
    private volatile String movedBucket;
    private CloudFormationService cfn;
    private int changeSets;

    @BeforeEach
    void setUp() {
        S3Service s3 = mock(S3Service.class);
        doAnswer(i -> {
            String bucket = i.getArgument(0);
            String policy = i.getArgument(1);
            boolean refused = "bad".equals(bucket)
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
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(new S3CfnProvisioner(s3))), null, null,
                CfnResourceAccesses.unchecked());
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

        assertReportsOnlyTheMovedPolicy();
        assertEquals(OTHERS_POLICY, held.get("b"));
        assertEquals(MOVED_POLICY, held.get("a"));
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

    // Guard, passes without the fix too: a retry once the policy can be written puts it back. The stack still reports
    // the policy, as what the secret had is not known.
    @Test
    void aRetriedRollbackPutsTheOtherResourcesPolicyBackOnceItCanBeWritten() throws Exception {
        createAndFailAnUpdateThatMovesThePolicy();
        otherPolicyCannotBeWritten = false;

        cfn.continueUpdateRollback("stack", List.of(), false, REGION).get(30, TimeUnit.SECONDS);

        assertReportsOnlyTheMovedPolicy();
        assertEquals(OTHERS_POLICY, held.get("b"));
        assertEquals(MOVED_POLICY, held.get("a"));
    }

    private void assertReportsOnlyTheMovedPolicy() {
        assertEquals("UPDATE_ROLLBACK_FAILED", stack().getStatus());
        assertEquals("The following resource(s) failed to roll back: [Moved].", stack().getStatusReason());
        assertEquals("Rollback is not implemented for AWS::S3::BucketPolicy",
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
