package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a rollback writes of a dynamic reference, also where {@code Fn::Base64} encodes it. */
class CloudFormationEncodedReferenceRollbackTest {

    private static final String REGION = "us-east-1";
    private static final String PARAMETER = "{{resolve:ssm:/a}}";
    private static final String RECORD = "__FlociTestRecord";
    private static final String SECRET = "{{resolve:secretsmanager:a}}";

    private final CfnReadAccess reads = mock(CfnReadAccess.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(
            JacksonConfig.jsonMapper(), new CloudFormationResourceRegistry(List.of(new Fake())), null, null,
            CfnResourceAccesses.unchecked()), reads);
    private String name;
    private boolean encodes;
    /** Whether a failed update is kept. */
    private boolean keeps;
    /** Whether the topic keeps a record of what it had, and whether that can be put back. */
    private boolean records;
    private boolean undoes;
    /** What happens right before the queue is refused. */
    private Runnable whenRefused = () -> { };

    @BeforeEach
    void theFirstValue() {
        value("first");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackPutsBackWhatAParameterHad(boolean encoded) throws Exception {
        deploy("CREATE", PARAMETER, encoded, "one", false);
        value("second");

        deploy("UPDATE", PARAMETER, encoded, "two", true);

        assertEquals("one first", name);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
    }

    /** The stack keeps no secret, only a digest that tells whether it is the same. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackPutsBackASecretThatDidNotMove(boolean encoded) throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);

        deploy("UPDATE", SECRET, encoded, "two", true);

        assertEquals("one first", name);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSecretThatWasComparedIsTheOneWritten(boolean encoded) throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);
        whenRefused = () -> when(reads.secretString(eq("a"), any(), any(), any())).thenReturn("first", "second");

        deploy("UPDATE", SECRET, encoded, "two", true);

        assertEquals("one first", name);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackWritesNoNewerValueOfASecret(boolean encoded) throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);
        value("second");

        deploy("UPDATE", SECRET, encoded, "two", true);

        assertEquals("two second", name);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        assertEquals("Not rolled back: DisplayName reads a dynamic reference (secretsmanager) and no longer resolves to "
                + "the value it was last written with.", reason());
    }

    /** The reason names no secret and says nothing of the refusal, which only the log has. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSecretThatCannotBeReadIsNamedByItsKind(boolean encoded) throws Exception {
        String references = PARAMETER + " " + SECRET;
        deploy("CREATE", references, encoded, "one", false);
        whenRefused = () -> when(reads.secretString(eq("a"), any(), any(), any()))
                .thenThrow(new AwsException("AccessDeniedException", "Not allowed to read a", 400));

        deploy("UPDATE", references, encoded, "two", true);

        assertEquals("two first first", name);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        assertEquals("Not rolled back: DisplayName reads a dynamic reference (secretsmanager) that cannot be resolved "
                + "now.", reason());
    }

    /**
     * An earlier Floci kept no digest of a property with an encoded reference, which stays no reason to fail the
     * rollback of its stacks: the update has just written the value that is there now.
     */
    @ParameterizedTest
    @CsvSource({"false, two second, UPDATE_ROLLBACK_FAILED, 'Not rolled back: DisplayName reads a dynamic reference "
            + "(secretsmanager), and it is not known what value it had.'",
        "true, one second, UPDATE_ROLLBACK_COMPLETE,"})
    void withoutADigestOnlyWhatIsEncodedIsWritten(boolean encoded, String expected, String status, String reason)
            throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);
        assertNotNull(stack().getResources().get("Topic").getAttributes()
                .remove(CfnResolvedChanges.LOOKUP_VALUES_ATTR));
        value("second");

        deploy("UPDATE", SECRET, encoded, "two", true);

        assertEquals(expected, name);
        assertEquals(status, status());
        assertEquals(reason, reason());
    }

    /** The update that failed gave the topic a digest of its own, which counts for none of its rollbacks. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aContinuedRollbackComparesWithWhatTheTopicHadBeforeTheUpdate(boolean encoded) throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);
        value("second");
        deploy("UPDATE", SECRET, encoded, "two", true);

        service.continueUpdateRollback("stack", List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("two second", name);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());

        value("first");
        service.continueUpdateRollback("stack", List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("one first", name);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
    }

    /** A rollback that skipped the topic can have left it in part as it was, so there is no record of its name. */
    @ParameterizedTest
    @CsvSource({"false, one, three second, UPDATE_ROLLBACK_FAILED",
        "true, two, one second, UPDATE_ROLLBACK_COMPLETE"})
    void afterASkippedRollbackOnlyWhatIsEncodedIsWritten(boolean encoded, String skipped, String expected,
                                                         String status) throws Exception {
        deploy("CREATE", SECRET, encoded, "one", false);
        value("second");
        deploy("UPDATE", SECRET, encoded, skipped, true);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        service.continueUpdateRollback("stack", List.of("Topic"), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(skipped + " second", name);

        deploy("UPDATE", SECRET, encoded, "three", true);

        assertEquals(expected, name);
        assertEquals(status, status());
    }

    /** An update that fails at the topic itself and is kept writes a reason of its own over that of the skip. */
    @Test
    void aSkippedRollbackCountsUntilTheTopicIsWrittenWhole() throws Exception {
        deploy("CREATE", SECRET, false, "one", false);
        value("second");
        deploy("UPDATE", SECRET, false, "one", true);
        service.continueUpdateRollback("stack", List.of("Topic"), false, REGION).get(30, TimeUnit.SECONDS);
        keeps = true;
        deploy("UPDATE", SECRET, false, "fails", false);

        deploy("UPDATE", SECRET, false, "fails too", false);
        assertEquals("fails too second", name);

        deploy("UPDATE", SECRET, false, "two", false);
        assertEquals("UPDATE_COMPLETE", status());
        deploy("UPDATE", SECRET, false, "fails", false);
        assertEquals("two second", name);
    }

    /** An update that wrote nothing at the topic has its rollback undo the skipped one, which leaves no reason. */
    @Test
    void aSkippedRollbackCountsAfterALaterOneUndidIt() throws Exception {
        deploy("CREATE", SECRET, false, "one", false);
        value("second");
        records = true;
        deploy("UPDATE", SECRET, false, "one", true);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        service.continueUpdateRollback("stack", List.of("Topic"), false, REGION).get(30, TimeUnit.SECONDS);
        undoes = true;
        deploy("UPDATE", SECRET, false, "refused", false);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals("one first", name);
        assertNull(stack().getResources().get("Topic").getStatusReason());
        records = false;

        deploy("UPDATE", SECRET, false, "two", true);

        assertEquals("two second", name);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
    }

    /**
     * The next update after a failed one that is kept puts back what that made, where it fails at the topic itself.
     * Where the value moved since, the topic stays, and the update after it writes it whole.
     */
    @ParameterizedTest
    @CsvSource({PARAMETER + ", false", PARAMETER + ", true", SECRET + ", false", SECRET + ", true"})
    void anUpdateAfterOneThatIsKeptWritesNoReferenceAsText(String reference, boolean encoded) throws Exception {
        deploy("CREATE", reference, encoded, "one", false);
        keeps = true;
        deploy("UPDATE", reference, encoded, "two", true);
        assertEquals("two first", name);

        deploy("UPDATE", reference, encoded, "fails", false);
        assertEquals("two first", name);

        value("second");
        deploy("UPDATE", reference, encoded, "fails", false);
        assertEquals("fails second", name);

        deploy("UPDATE", reference, encoded, "two", false);

        assertEquals("two second", name);
        assertEquals("UPDATE_COMPLETE", status());
    }

    /** What the stack keeps of it is for the rollback: the same template is no update for that. */
    @Test
    void anEncodedParameterThatMovedIsNoChangeByItself() throws Exception {
        deploy("CREATE", PARAMETER, true, "one", false);
        value("second");

        ChangeSet same = changeSet("UPDATE", PARAMETER, true, "one", false);

        assertEquals("FAILED", same.getStatus());
        assertEquals("one first", name);
    }

    private void value(String value) {
        when(reads.parameter(eq("/a"), anyBoolean(), any())).thenReturn(new ParameterValue("String", value));
        when(reads.secretString(eq("a"), any(), any(), any())).thenReturn(value);
    }

    private void deploy(String kind, String reference, boolean encoded, String text, boolean fails) throws Exception {
        encodes = encoded;
        ChangeSet change = changeSet(kind, reference, encoded, text, fails);
        service.executeChangeSetWithToken("stack", change.getChangeSetName(), REGION, keeps, null)
                .get(30, TimeUnit.SECONDS);
    }

    private ChangeSet changeSet(String kind, String reference, boolean encoded, String text, boolean fails) {
        String value = "\"" + text + " " + reference + "\"";
        return service.createChangeSet("stack", "change-" + UUID.randomUUID(), kind, """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "t", "DisplayName": %s}},
                  "Later": {"Type": "AWS::SQS::Queue", "DependsOn": "Topic", "Properties": {"QueueName": "q",
                    "DelaySeconds": %d}}}}
                """.formatted(encoded ? "{\"Fn::Base64\": " + value + "}" : value, fails ? 1 : 0), null, Map.of(),
                List.of(), Map.of(), REGION);
    }

    private String status() {
        return stack().getStatus();
    }

    private String reason() {
        return stack().getResources().get("Topic").getStatusReason();
    }

    private Stack stack() {
        return CloudFormationServiceFixture.stack(service, "stack");
    }

    /** A topic whose name is written, and a queue whose update is refused. */
    private final class Fake implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::SNS::Topic", "AWS::SQS::Queue");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            resource.setPhysicalId(resource.getLogicalId());
            if (properties.path("DelaySeconds").asInt() > 0) {
                whenRefused.run();
                throw new AwsException("InternalFailure", "Refused by the test", 500);
            }
            JsonNode written = properties.get("DisplayName");
            if (written != null) {
                String value = ctx.engine().resolve(written);
                value = !encodes ? value : new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
                if (value.startsWith("refused")) {
                    throw new AwsException("InternalFailure", "Refused by the test", 500);
                }
                if (records) {
                    resource.getAttributes().put(RECORD, name);
                } else {
                    resource.getAttributes().remove(RECORD);
                }
                name = value;
                if (name.startsWith("fails")) {
                    throw new AwsException("InternalFailure", "Refused by the test", 500);
                }
            }
        }

        @Override
        public boolean leavesUndoToTheStack(StackResource resource) {
            return resource.getAttributes().containsKey(RECORD);
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            if (!leavesUndoToTheStack(resource)) {
                return false;
            }
            if (!undoes) {
                throw new IllegalStateException("Not undone by the test");
            }
            name = resource.getAttributes().remove(RECORD);
            return true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
