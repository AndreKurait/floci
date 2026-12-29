package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.lifecycle.StartupOrder;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.aws.services.cloudformation.provisioners.S3CfnProvisioner;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The rules of a stack's bucket as an earlier version stored them, which had left the object sizes out. */
class StackLifecycleSizesStartupHookTest {

    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "logs-of-the-app";
    private static final String SIZES = "\"ObjectSizeGreaterThan\":{\"Ref\":\"Least\"},\"ObjectSizeLessThan\":\"4096\"";
    private static final Map<String, String> LEAST = Map.of("Least", "128");
    private static final String STORED = stored("<Prefix>tmp/</Prefix>");
    private static final String RESTORED = stored("<And><Prefix>tmp/</Prefix>"
            + "<ObjectSizeGreaterThan>128</ObjectSizeGreaterThan><ObjectSizeLessThan>4096</ObjectSizeLessThan></And>");

    @TempDir
    Path directory;

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private S3Service s3;
    private StackLifecycleSizesStartupHook hook;

    @BeforeEach
    void setUp() {
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        s3 = new S3Service(storage, config, null, null, null, null, null, new RegionResolver("us-east-1", ACCOUNT),
                JacksonConfig.jsonMapper(), null);
        s3.createBucket(BUCKET, "us-east-1");
        hook = new StackLifecycleSizesStartupHook(config, storage, JacksonConfig.jsonMapper(),
                new S3CfnProvisioner(s3));
    }

    /** The document an earlier version wrote for one rule with {@code filter} that expires objects after a day. */
    private static String stored(String filter) {
        return "<LifecycleConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Rule><ID>tidy</ID>"
                + "<Status>Enabled</Status><Filter>" + filter + "</Filter><Expiration><Days>1</Days></Expiration>"
                + "</Rule></LifecycleConfiguration>";
    }

    /** A template whose bucket has one rule, declared with {@code more} besides what every rule here has. */
    private static String template(String more) {
        return """
                {"Parameters":{"Least":{"Type":"String"},"Limited":{"Type":"String","Default":"no"}},
                 "Conditions":{"IsLimited":{"Fn::Equals":[{"Ref":"Limited"},"yes"]}},
                 "Resources":{"Logs":{"Type":"AWS::S3::Bucket","Properties":{"LifecycleConfiguration":{"Rules":[
                   {"Id":"tidy","Status":"Enabled","Prefix":"tmp/","ExpirationInDays":1%s}]}}}}}
                """.formatted(more.isEmpty() ? "" : "," + more);
    }

    private Stack stack(String name, String template, Map<String, String> parameters) {
        StackResource bucket = new StackResource();
        bucket.setLogicalId("Logs");
        bucket.setPhysicalId(BUCKET);
        bucket.setResourceType("AWS::S3::Bucket");
        bucket.setStatus("CREATE_COMPLETE");
        Stack stack = new Stack();
        stack.setStackId("arn:aws:cloudformation:us-east-1:" + ACCOUNT + ":stack/" + name + "/1");
        stack.setStackName(name);
        stack.setAccountId(ACCOUNT);
        stack.setRegion("us-east-1");
        stack.setStatus("UPDATE_COMPLETE");
        stack.setTemplateBody(template);
        stack.replaceParameters(parameters);
        stack.getResources().put("Logs", bucket);
        storage.create("cloudformation", "cloudformation-stacks.json", new TypeReference<Map<String, Stack>>() {},
                WriteProfile.APPEND_HEAVY).put(name + ":us-east-1", stack);
        return stack;
    }

    /** The rules the bucket has after a start with {@code before} stored. */
    private String afterStart(String before) {
        s3.putBucketLifecycle(BUCKET, before, "varies_by_storage_class");
        hook.onStartup();
        assertEquals("varies_by_storage_class", s3.getBucketLifecycle(BUCKET).transitionDefaultMinimumObjectSize());
        return s3.getBucketLifecycle(BUCKET).xml();
    }

    @Test
    void theRulesGetTheSizesTheirTemplateDeclares() {
        stack("app", template(SIZES), LEAST);

        assertEquals(RESTORED, afterStart(STORED));
        assertEquals(RESTORED, afterStart(RESTORED), "a second start");
        assertTrue(hook.startupOrder() > StartupOrder.STORAGE_LOAD);
    }

    @Test
    void rulesWithTagsAndSeveralRulesGetTheirsToo() {
        stack("app", template("\"ObjectSizeLessThan\":10,\"TagFilters\":[{\"Key\":\"class\",\"Value\":\"a&b\"}]},"
                + "{\"Id\":\"all\",\"Status\":\"Disabled\""), LEAST);
        String second = "</Rule><Rule><ID>all</ID><Status>Disabled</Status><Filter><Prefix></Prefix></Filter></Rule>";
        String tag = "<Tag><Key>class</Key><Value>a&amp;b</Value></Tag>";

        assertEquals(stored("<And><Prefix>tmp/</Prefix>" + tag + "<ObjectSizeLessThan>10</ObjectSizeLessThan></And>")
                .replace("</Rule>", second),
                afterStart(stored("<And><Prefix>tmp/</Prefix>" + tag + "</And>").replace("</Rule>", second)));
    }

    /** Each of these is no rule that an earlier version wrote for the template, so somebody else's or no fault. */
    @ParameterizedTest
    @ValueSource(strings = {
            "<Prefix>other/</Prefix>",
            "<Prefix></Prefix>",
            "<ObjectSizeLessThan>9</ObjectSizeLessThan>",
            "<And><Prefix>tmp/</Prefix><ObjectSizeGreaterThan>1</ObjectSizeGreaterThan></And>"})
    void rulesSetSinceStay(String filter) {
        stack("app", template(SIZES), LEAST);

        assertEquals(stored(filter), afterStart(stored(filter)));
    }

    @Test
    void aSizeTheTemplateDoesNotGiveStaysOut() {
        String conditional = "\"ObjectSizeLessThan\":{\"Fn::If\":[\"IsLimited\",\"4096\",{\"Ref\":\"AWS::NoValue\"}]}";
        stack("app", template(conditional), LEAST);

        assertEquals(STORED, afterStart(STORED));

        stack("app", template(conditional), Map.of("Least", "128", "Limited", "yes"));
        assertEquals(stored("<And><Prefix>tmp/</Prefix><ObjectSizeLessThan>4096</ObjectSizeLessThan></And>"),
                afterStart(STORED));
    }

    /** S3 applies a rule with a size that is no number to no object. */
    @Test
    void aSizeThatIsDeclaredEmptyIsNoRuleForEveryObject() {
        stack("app", template("\"ObjectSizeGreaterThan\":{\"Ref\":\"Least\"}"), Map.of("Least", ""));

        assertEquals(stored("<And><Prefix>tmp/</Prefix><ObjectSizeGreaterThan></ObjectSizeGreaterThan></And>"),
                afterStart(STORED));
    }

    /** NoncurrentVersionExpirationInDays was left out as well once, and the start adds no expiration. */
    @Test
    void rulesWithoutTheirNoncurrentExpirationGetTheSizesAlone() {
        stack("app", template(SIZES + ",\"NoncurrentVersionExpirationInDays\":7"), LEAST);
        String noncurrent = "<NoncurrentVersionExpiration><NoncurrentDays>7</NoncurrentDays>"
                + "</NoncurrentVersionExpiration></Rule>";

        assertEquals(RESTORED, afterStart(STORED));
        assertEquals(RESTORED.replace("</Rule>", noncurrent), afterStart(STORED.replace("</Rule>", noncurrent)));
    }

    @Test
    void aStackWhoseUpdateDidNotEndIsReadWithBothTemplates() {
        Stack interrupted = stack("app", template("\"ObjectSizeLessThan\":\"1\"").replace("tmp/", "new/"), LEAST);
        interrupted.setStatus("UPDATE_IN_PROGRESS");
        interrupted.setUpdateRollbackSnapshot(new StackUpdateSnapshot(template(SIZES), template(SIZES), LEAST, Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of()));
        assertEquals(RESTORED, afterStart(STORED));

        interrupted.setStatus("UPDATE_COMPLETE_CLEANUP_IN_PROGRESS");
        assertEquals(STORED, afterStart(STORED), "the update is committed");

        interrupted.setUpdateRollbackSnapshot(null);
        interrupted.setStatus("UPDATE_FAILED");
        interrupted.setDeployedTemplateBody(template(SIZES));
        assertEquals(RESTORED, afterStart(STORED), "the template the bucket is deployed from");
    }

    @Test
    void anImportedSizeIsReadFromTheExports() {
        storage.create("cloudformation", "cloudformation-exports.json", new TypeReference<Map<String, String>>() {})
                .put("us-east-1:least-size", "128");
        stack("app", template(SIZES.replace("{\"Ref\":\"Least\"}", "{\"Fn::ImportValue\":\"least-size\"}")), LEAST);

        assertEquals(RESTORED, afterStart(STORED));
    }

    @Test
    void aStackThatCannotBeReadKeepsItsRulesAndTheOthersAreRepaired() {
        stack("broken", "ObjectSizeLessThan: [", LEAST);
        assertEquals(STORED, afterStart(STORED));

        stack("later", template(SIZES), LEAST);
        assertEquals(RESTORED, afterStart(STORED));
    }

    @Test
    void aBucketWithoutRulesAndOneThatIsGoneAreLeft() {
        stack("app", template(SIZES), LEAST);
        hook.onStartup();
        assertTrue(s3.findBucketLifecycle(BUCKET).isEmpty());

        s3.deleteBucket(BUCKET);
        hook.onStartup();
        assertTrue(s3.findBucketLifecycle(BUCKET).isEmpty());
    }

    @Test
    void memoryStorageHasNothingToRepair() {
        when(config.storage().mode()).thenReturn("memory");
        stack("app", template(SIZES), LEAST);

        assertEquals(STORED, afterStart(STORED));
    }
}
