package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetSummary;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.cloudformation.model.StackResourceSummary;
import software.amazon.awssdk.services.cloudformation.model.Tag;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ResourceTypeForTagging;

import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that fails with {@code DisableRollback}, and what a next one makes of the stack
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
 */
@QuarkusTest
class CloudFormationUpdateWithoutRollbackIntegrationTest {

    private static final String REFUSED = "This stack is currently in a non-terminal [%s] state. To update the stack"
            + " from this state, please use the disable-rollback parameter with update-stack API. To rollback to the"
            + " last known good state, use the rollback-stack API";
    /** Fails, as the value does not match. */
    private static final String MISMATCH = "','AllowedPattern':'none";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-kept-update");

    @Test
    void whatSucceededStaysAndTheNextUpdateDoesTheRest() {
        stack.create(template(parameter("Good", "a"), parameter("Bad", "a", "Good"), parameter("Later", "a", "Bad")));
        String failing = template(parameter("Good", "b"), parameter("Bad", "b" + MISMATCH, "Good"),
                parameter("Later", "b", "Bad"), parameter("New", "b", "Later"));

        Stack failed = update(failing, "UPDATE_FAILED");

        assertTrue(failed.disableRollback());
        assertEquals("The following resource(s) failed to update: [Bad].", failed.stackStatusReason());
        assertEquals(Map.of("Good", "UPDATE_COMPLETE", "Bad", "UPDATE_FAILED", "Later", "CREATE_COMPLETE"), statuses());
        assertEquals(List.of("b", "a", "a"), values("Good", "Bad", "Later"));

        List<String> changeSets = changeSets();
        assertEquals(REFUSED.formatted("UPDATE_FAILED"), assertThrows(CloudFormationException.class,
                () -> cloudFormation().updateStack(request -> request.stackName(stack.name()).templateBody(failing)))
                .awsErrorDetails().errorMessage());
        assertEquals(changeSets, changeSets());
        assertEquals("UPDATE_FAILED", describe().stackStatusAsString());

        String repaired = template(parameter("Good", "b"), parameter("Bad", "b", "Good"),
                parameter("Later", "b", "Bad"), parameter("New", "b", "Later"));
        assertEquals(Map.of("Bad", "Modify", "Later", "Modify", "New", "Add"), changes(repaired));

        update(null, "UPDATE_FAILED");
        assertEquals(List.of("b", "a", "a"), values("Good", "Bad", "Later"));
        Stack updated = update(repaired, "UPDATE_COMPLETE");

        assertTrue(updated.disableRollback());
        assertEquals(List.of("b", "b", "b", "b"), values("Good", "Bad", "Later", "New"));
        assertEquals(List.of("CREATE_IN_PROGRESS", "CREATE_COMPLETE", "UPDATE_IN_PROGRESS", "UPDATE_COMPLETE"),
                events("Good"));
        assertFalse(stack.update(template(parameter("Good", "c")), "UPDATE_COMPLETE").disableRollback());
    }

    // Catches: an answer on the resources of a stack that has their status without the reason.
    @Test
    void everyAnswerOnAResourceSaysWhyItFailed() {
        stack.create(template(parameter("Good", "a"), parameter("Bad", "a", "Good")));
        update(template(parameter("Good", "b"), parameter("Bad", "b" + MISMATCH, "Good")), "UPDATE_FAILED");

        String reason = resource("Bad").resourceStatusReason();
        assertFalse(reason.isBlank());
        assertEquals(Arrays.asList(null, reason), cloudFormation()
                .describeStackResources(request -> request.stackName(stack.name())).stackResources().stream()
                .sorted(Comparator.comparing(StackResource::logicalResourceId).reversed())
                .map(StackResource::resourceStatusReason).toList());
        assertEquals(Arrays.asList(null, reason), cloudFormation()
                .listStackResources(request -> request.stackName(stack.name())).stackResourceSummaries().stream()
                .sorted(Comparator.comparing(StackResourceSummary::logicalResourceId).reversed())
                .map(StackResourceSummary::resourceStatusReason).toList());
    }

    /** What reads a value the failed update moved is still to be updated, though its own definition did not change. */
    @Test
    void aResourceThatReadsWhatTheFailedUpdateMovedIsUpdatedByTheNext() {
        String reader = parameter("Reader", "READ", "Bad").replace("'READ'", "{'Fn::GetAtt':['Good','Value']}");
        stack.create(template(parameter("Good", "a"), parameter("Bad", "a", "Good"), reader));
        assertEquals(List.of("a"), values("Reader"));

        update(template(parameter("Good", "b"), parameter("Bad", "b" + MISMATCH, "Good"), reader),
                "UPDATE_FAILED");
        assertEquals(List.of("b", "a"), values("Good", "Reader"));
        update(template(parameter("Good", "b"), parameter("Bad", "a", "Good"), reader), "UPDATE_COMPLETE");

        assertEquals(List.of("b", "a", "b"), values("Good", "Bad", "Reader"));
    }

    /** {@code ${Other}} is text of the parameter's value, and no variable of the Fn::Sub it stands in. */
    @Test
    void aValueThatLooksLikeAVariableStaysAsItIs() {
        String parameters = "{'Parameters':{'Text':{'Type':'String','Default':'a ${Other}'}},'Resources'"
                .replace('\'', '"');
        String reader = parameter("Reader", "READ", "Good").replace("'READ'", "{'Fn::Sub':'${Text} ${Good.Value}'}");
        stack.create(template(parameter("Good", "a"), reader, parameter("Bad", "a", "Reader"))
                .replace("{\"Resources\"", parameters));

        update(template(parameter("Good", "b"), reader, parameter("Bad", "b" + MISMATCH, "Reader"))
                .replace("{\"Resources\"", parameters), "UPDATE_FAILED");

        assertEquals(List.of("a ${Other} b"), values("Reader"));
        assertEquals(Map.of("Bad", "Modify"), changes(template(parameter("Good", "b"), reader,
                parameter("Bad", "b", "Reader")).replace("{\"Resources\"", parameters)));
    }

    @Test
    void aDynamicReferenceThatMovedOnlyForTheFailedUpdateIsReadAgain() {
        SsmClient ssm = stack.client(SsmClient.builder());
        String stored = "/" + stack.name() + "/value";
        ssm.putParameter(request -> request.name(stored).value("then").type("String"));
        try {
            String good = parameter("Good", "{{resolve:ssm:" + stored + "}}");
            stack.create(template(good));
            ssm.putParameter(request -> request.name(stored).value("meanwhile").overwrite(true));
            update(template(good, parameter("Bad", "b" + MISMATCH, "Good")), "UPDATE_FAILED");
            assertEquals(List.of("meanwhile"), values("Good"));
            ssm.putParameter(request -> request.name(stored).value("then").overwrite(true));

            update(template(good), "UPDATE_COMPLETE");

            assertEquals(List.of("then"), values("Good"));
        } finally {
            ssm.deleteParameter(request -> request.name(stored));
        }
    }

    @Test
    void aReplacementIsRefusedAndTheStacksTagsStay() {
        stack.create(template(topic("first")));
        cloudFormation().createChangeSet(request -> request.stackName(stack.name()).changeSetName("replace")
                .changeSetType(ChangeSetType.UPDATE).templateBody(template(topic("second")))
                .tags(Tag.builder().key("stage").value("two").build()));
        cloudFormation().executeChangeSet(request -> request.stackName(stack.name()).changeSetName("replace")
                .disableRollback(true));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_FAILED");

        StackResourceDetail topic = resource("Topic");
        assertEquals("Replacement type updates not supported on stack with disable-rollback.",
                topic.resourceStatusReason());
        assertTrue(topic.physicalResourceId().endsWith("first"), topic.physicalResourceId());
        assertEquals(List.of("stage"), describe().tags().stream().map(Tag::key).toList());
        update(template(topic("first")), "UPDATE_COMPLETE");
    }

    @Test
    void whatACreateLeftFailedIsDeletedAndMadeAgain() {
        String template = template(parameter("Good", "a"),
                "'Waiting':{'Type':'AWS::CloudFormation::WaitCondition','DependsOn':'Good',"
                        + "'CreationPolicy':{'ResourceSignal':{'Timeout':'PT1M'}}}");
        try {
            cloudFormation().createStack(request -> request.stackName(stack.name()).templateBody(template)
                    .disableRollback(true));
            signal("FAILURE");
            CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "CREATE_FAILED");
            assertEquals(REFUSED.formatted("CREATE_FAILED"), assertThrows(CloudFormationException.class,
                    () -> cloudFormation().updateStack(request -> request.stackName(stack.name())
                            .usePreviousTemplate(true))).awsErrorDetails().errorMessage());

            cloudFormation().updateStack(request -> request.stackName(stack.name()).usePreviousTemplate(true)
                    .disableRollback(true));
            signal("SUCCESS");
            CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_COMPLETE");

            assertEquals(List.of("CREATE_FAILED", "DELETE_COMPLETE", "CREATE_COMPLETE"), events("Waiting").stream()
                    .filter(status -> !status.endsWith("_IN_PROGRESS")).toList());
            assertEquals(Map.of("Good", "CREATE_COMPLETE", "Waiting", "CREATE_COMPLETE"), statuses());
        } finally {
            CfnStackWaits.deleteStack(stack.name());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollbackStackGoesBackToBeforeTheFirstUpdateThatFailed(boolean retainExceptOnCreate) {
        String first = template(parameter("Good", "a"), parameter("Bad", "a", "Good"));
        stack.create(first);
        String failing = template(parameter("Good", "b"), parameter("New", "b", "Good"),
                parameter("Kept", "b", "New").replace("'Type':'AWS", "'DeletionPolicy':'Retain','Type':'AWS"),
                parameter("Bad", "b" + MISMATCH, "Kept"));
        update(failing, "UPDATE_FAILED");
        String created = resource("New").physicalResourceId();
        String kept = resource("Kept").physicalResourceId();
        update(failing.replace("\"b\"", "\"c\""), "UPDATE_FAILED");
        assertEquals(List.of("c", "c", "a"), values("Good", "New", "Bad"));

        assertEquals(describe().stackId(), cloudFormation().rollbackStack(request -> request.stackName(stack.name())
                .retainExceptOnCreate(retainExceptOnCreate)).stackId());
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        SsmClient ssm = stack.client(SsmClient.builder());
        List<String> left = ssm.getParameters(request -> request.names(created, kept)).parameters().stream()
                .map(Parameter::name).toList();
        ssm.deleteParameters(request -> request.names(kept));
        assertEquals(retainExceptOnCreate ? List.of() : List.of(kept), left);
        assertEquals(List.of("a", "a"), values("Good", "Bad"));
        assertEquals(Set.of("Good", "Bad"), statuses().keySet());
        assertEquals(first, cloudFormation().getTemplate(request -> request.stackName(stack.name())).templateBody());
        assertEquals(List.of("UPDATE_ROLLBACK_IN_PROGRESS", "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS",
                "UPDATE_ROLLBACK_COMPLETE"), events(stack.name()).stream()
                .filter(status -> status.startsWith("UPDATE_ROLLBACK")).toList());
        stack.update(template(parameter("Good", "d")), "UPDATE_COMPLETE");
    }

    /** The one that succeeded has the tags the stack has now, and the one that failed those it had. */
    @Test
    void rollbackStackGivesTheResourcesTheTagsOfThen() {
        stack.create(template(parameter("Good", "a"), parameter("Bad", "a", "Good")), Map.of("team", "one"));
        cloudFormation().updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(template(parameter("Good", "b"), parameter("Bad", "b" + MISMATCH, "Good")))
                .tags(Tag.builder().key("team").value("two").build(), Tag.builder().key("zone").value("a").build()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_FAILED");
        assertEquals(Map.of("team", "two", "zone", "a"), tags("Good"));
        assertEquals(Map.of("team", "one"), tags("Bad"));

        cloudFormation().rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("team", "one"), tags("Good"));
        assertEquals(Map.of("team", "one"), tags("Bad"));
    }

    @Test
    void rollbackStackGoesBackToTheParameterStoresValueOfThen() {
        SsmClient ssm = stack.client(SsmClient.builder());
        String stored = "/" + stack.name() + "/value";
        ssm.putParameter(request -> request.name(stored).value("then").type("String"));
        try {
            String first = "{'Parameters':{'Stored':{'Type':'AWS::SSM::Parameter::Value<String>','Default':'" + stored
                    + "'}},'Resources':{" + parameter("Good", "").replace("'Value':''", "'Value':{'Ref':'Stored'}");
            stack.create((first + "}}").replace('\'', '"'));
            ssm.putParameter(request -> request.name(stored).value("now").overwrite(true));
            update((first + "," + parameter("Bad", "b" + MISMATCH, "Good") + "}}").replace('\'', '"'), "UPDATE_FAILED");
            assertEquals(List.of("now"), values("Good"));

            cloudFormation().rollbackStack(request -> request.stackName(stack.name()));
            CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(List.of("then"), values("Good"));
        } finally {
            ssm.deleteParameter(request -> request.name(stored));
        }
    }

    /** The stack keeps the value over the rollback too, for the next one. */
    @Test
    void rollbackStackGoesBackToTheValueOfAParameterThatIsGone() {
        SsmClient ssm = stack.client(SsmClient.builder());
        String stored = "/" + stack.name() + "/value";
        ssm.putParameter(request -> request.name(stored).value("then").type("String"));
        try {
            stack.create(template(parameter("Good", "{{resolve:ssm:" + stored + "}}")));
        } finally {
            ssm.deleteParameter(request -> request.name(stored));
        }
        for (String value : List.of("b", "c")) {
            update(template(parameter("Good", value), parameter("Bad", value + MISMATCH, "Good")), "UPDATE_FAILED");
            assertEquals(List.of(value), values("Good"));

            cloudFormation().rollbackStack(request -> request.stackName(stack.name()));
            CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(List.of("then"), values("Good"));
        }
    }

    private static String template(String... resources) {
        return ("{'Resources':{" + String.join(",", resources) + "}}").replace('\'', '"');
    }

    private static String parameter(String name, String value, String... dependsOn) {
        String parameter = "'" + name + "':{'Type':'AWS::SSM::Parameter','Properties':{'Type':'String','Value':'"
                + value + "'}}";
        return dependsOn.length == 0 ? parameter : after(parameter, dependsOn[0]);
    }

    private static String after(String resource, String dependsOn) {
        return resource.replaceFirst("\\{", "{'DependsOn':['" + dependsOn + "'],");
    }

    private String topic(String name) {
        return "'Topic':{'Type':'AWS::SNS::Topic','Properties':{'TopicName':'" + stack.name() + "-" + name + "'}}";
    }

    /** Updates the stack with rollback disabled, to its previous template where none is given. */
    private Stack update(String template, String expectedStatus) {
        cloudFormation().updateStack(request -> request.stackName(stack.name()).templateBody(template)
                .usePreviousTemplate(template == null).disableRollback(true).capabilities(Capability.CAPABILITY_IAM));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), expectedStatus);
        return describe();
    }

    private Map<String, String> changes(String template) {
        cloudFormation().createChangeSet(request -> request.stackName(stack.name()).changeSetName("preview")
                .changeSetType(ChangeSetType.UPDATE).templateBody(template));
        return cloudFormation().describeChangeSet(request -> request.stackName(stack.name()).changeSetName("preview"))
                .changes().stream().collect(Collectors.toMap(change -> change.resourceChange().logicalResourceId(),
                        change -> change.resourceChange().actionAsString()));
    }

    private void signal(String status) {
        await().atMost(Duration.ofSeconds(20)).ignoreExceptionsInstanceOf(CloudFormationException.class).until(() -> {
            cloudFormation().signalResource(request -> request.stackName(stack.name()).logicalResourceId("Waiting")
                    .uniqueId("test").status(status));
            return true;
        });
    }

    private List<String> values(String... resources) {
        SsmClient ssm = stack.client(SsmClient.builder());
        return List.of(resources).stream().map(name -> ssm.getParameter(request -> request.name(
                resource(name).physicalResourceId())).parameter().value()).toList();
    }

    /** The tags of a parameter but those CloudFormation gives itself. */
    private Map<String, String> tags(String parameter) {
        return stack.client(SsmClient.builder()).listTagsForResource(request -> request
                .resourceType(ResourceTypeForTagging.PARAMETER).resourceId(resource(parameter).physicalResourceId()))
                .tagList().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value()));
    }

    private Map<String, String> statuses() {
        return cloudFormation().describeStackResources(request -> request.stackName(stack.name())).stackResources()
                .stream().collect(Collectors.toMap(StackResource::logicalResourceId,
                        StackResource::resourceStatusAsString));
    }

    private StackResourceDetail resource(String name) {
        return cloudFormation().describeStackResource(request -> request.stackName(stack.name())
                .logicalResourceId(name)).stackResourceDetail();
    }

    private List<String> changeSets() {
        return cloudFormation().listChangeSets(request -> request.stackName(stack.name())).summaries().stream()
                .map(ChangeSetSummary::changeSetId).toList();
    }

    private List<String> events(String resource) {
        return cloudFormation().describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> resource.equals(event.logicalResourceId())).map(StackEvent::resourceStatusAsString)
                .toList().reversed();
    }

    private Stack describe() {
        return cloudFormation().describeStacks(request -> request.stackName(stack.name())).stacks().getFirst();
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }
}
