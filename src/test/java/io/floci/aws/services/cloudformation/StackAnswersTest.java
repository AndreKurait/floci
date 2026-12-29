package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The members DescribeStacks, ListStacks and the calls on a stack's resources return. */
class StackAnswersTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "answers";
    private static final String TEMPLATE = """
            Description: Two things
            Parameters:
              Stage:
                Type: String
                Default: beta
            Resources:
              First:
                Type: AWS::Test::Resource
            Outputs:
              Named:
                Description: The first thing
                Value: !Ref First
              Bare:
                Value: !Ref Stage
            """;
    private static final String UPDATED = TEMPLATE.replace("Two things", "Three things")
            .replace("Outputs:", "  Second:\n    Type: AWS::Test::Resource\nOutputs:");
    private static final String PLAIN = "Resources: {First: {Type: AWS::Test::Resource}}";
    private static final String REFUSED =
            "Resources: {First: {Type: AWS::Test::Resource, Properties: {Value: refused}}}";
    private static final String SECRET =
            "Parameters: {Hidden: {Type: String, NoEcho: true}, Shown: {Type: String}}\n" + PLAIN;
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:events";
    private static final String OTHER_TOPIC = "arn:aws:sns:us-east-1:000000000000:others";
    /** Reads the topics in a property, a condition and an output. */
    private static final String TOLD = """
            Conditions:
              Told: {'Fn::Not': [{'Fn::Equals': [{'Fn::Join': [',', {Ref: 'AWS::NotificationARNs'}]}, '']}]}
            Resources:
              First:
                Type: AWS::Test::Resource
                Properties: {Value: {'Fn::Join': [' ', {Ref: 'AWS::NotificationARNs'}]}}
              Second: {Type: AWS::Test::Resource, Condition: Told}
            Outputs:
              Topics: {Value: {'Fn::Join': [' ', [topics, {'Fn::Join': [' ', {Ref: 'AWS::NotificationARNs'}]}]]}}
            """;
    private static final String ALARM = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:high";

    private final S3Service s3 = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(s3, null, new TestProvisioner());

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void aCreatedStackIsAnsweredWithWhatItsTemplateSaysAndWithoutAnUpdate() throws Exception {
        run("CreateStack", TEMPLATE, "CREATE_COMPLETE");

        Element stack = described();
        assertEquals("Two things", text(stack, "Description"));
        assertNotNull(text(stack, "CreationTime"));
        assertNull(text(stack, "LastUpdatedTime"));
        assertNull(text(stack, "ChangeSetId"));
        assertNull(text(stack, "ParentId"));
        assertNull(text(stack, "RootId"));
        assertEquals("NOT_CHECKED", text(child(stack, "DriftInformation"), "StackDriftStatus"));
        assertNull(text(child(stack, "DriftInformation"), "LastCheckTimestamp"));
        NodeList outputs = child(stack, "Outputs").getElementsByTagName("member");
        assertEquals("The first thing", text((Element) outputs.item(0), "Description"));
        assertNull(text((Element) outputs.item(1), "Description"));
        assertFalse(members(stack).contains("Capabilities"));
        assertTrue(members(stack).contains("Tags"));

        Element listed = member("ListStacks", Map.of());
        assertEquals("Two things", text(listed, "TemplateDescription"));
        assertNull(text(listed, "LastUpdatedTime"));
        assertEquals("NOT_CHECKED", text(child(listed, "DriftInformation"), "StackDriftStatus"));
    }

    @Test
    void aStackWithoutParametersOrOutputsHasNoMemberForThem() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");

        Set<String> members = members(described());
        assertFalse(members.contains("Parameters"));
        assertFalse(members.contains("Outputs"));
        assertFalse(members.contains("Description"));
    }

    @Test
    void anUpdateIsTimedFromItsBeginning() throws Exception {
        run("CreateStack", TEMPLATE, "CREATE_COMPLETE");
        run("UpdateStack", UPDATED, "UPDATE_COMPLETE");

        Element stack = described();
        assertEquals("Three things", text(stack, "Description"));
        Instant began = CloudFormationServiceFixture.stack(service, STACK).eventsSnapshot().stream()
                .filter(event -> "UPDATE_IN_PROGRESS".equals(event.getResourceStatus())
                        && STACK.equals(event.getLogicalResourceId()))
                .findFirst().orElseThrow().getTimestamp();
        Instant updated = Instant.parse(text(stack, "LastUpdatedTime"));
        assertTrue(Duration.between(updated, began).abs().compareTo(Duration.ofMillis(50)) < 0,
                updated + " is not when the update began, " + began);
        assertEquals(text(stack, "LastUpdatedTime"), text(member("ListStacks", Map.of()), "LastUpdatedTime"));
        assertNull(text(stack, "ChangeSetId"));
    }

    @Test
    void aStackMadeByAChangeSetNamesItAndCountsAsUpdated() throws Exception {
        String id = text(root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made",
                "ChangeSetType", "CREATE", "TemplateBody", TEMPLATE)), "Id");
        assertNull(text(described(), "ChangeSetId"));

        service.executeChangeSetForRequest(STACK, "made", REGION).get();

        Element stack = described();
        assertEquals("CREATE_COMPLETE", text(stack, "StackStatus"));
        assertEquals(id, text(stack, "ChangeSetId"));
        assertNotNull(text(stack, "LastUpdatedTime"));
    }

    @Test
    void aResourceIsAnsweredWithItsDriftAndItsMetadata() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");

        Element detail = child(root("DescribeStackResource",
                Map.of("StackName", STACK, "LogicalResourceId", "First")), "StackResourceDetail");
        assertEquals("{}", text(detail, "Metadata"));
        for (Element resource : new Element[] {detail, member("DescribeStackResources", Map.of("StackName", STACK)),
                member("ListStackResources", Map.of("StackName", STACK))}) {
            assertEquals("First", text(resource, "LogicalResourceId"));
            assertEquals("NOT_CHECKED", text(child(resource, "DriftInformation"), "StackResourceDriftStatus"));
        }
    }

    @Test
    void anUpdateKeepsTheSettingsItLeavesOutAndDropsTheTopicsWithAnEmptyList() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC,
                "RollbackConfiguration.RollbackTriggers.member.1.Arn", ALARM,
                "RollbackConfiguration.RollbackTriggers.member.1.Type", "AWS::CloudWatch::Alarm",
                "RollbackConfiguration.MonitoringTimeInMinutes", "0", "TimeoutInMinutes", "10"));
        assertSettings(List.of(TOPIC), List.of(ALARM), "0", "10");

        run("UpdateStack", TEMPLATE, "UPDATE_COMPLETE", Map.of("RollbackConfiguration.MonitoringTimeInMinutes", "5"));
        assertSettings(List.of(TOPIC), List.of(ALARM), "5", "10");

        run("UpdateStack", UPDATED, "UPDATE_COMPLETE", Map.of("NotificationARNs", "",
                "RollbackConfiguration.RollbackTriggers", ""));
        assertSettings(List.of(), List.of(), "5", "10");
    }

    @Test
    void anUpdateThatIsRolledBackChangesNoSetting() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC));
        run("UpdateStack", REFUSED, "UPDATE_ROLLBACK_COMPLETE", Map.of("NotificationARNs", ""));
        assertSettings(List.of(TOPIC), List.of(), null, null);

        run("UpdateStack", TEMPLATE, "UPDATE_COMPLETE");
        assertSettings(List.of(TOPIC), List.of(), null, null);
    }

    @Test
    void aChangeSetHasItsSettingsAndTheStackHasThemOnceItWasExecuted() throws Exception {
        Map<String, String> request = new HashMap<>(Map.of("StackName", STACK, "ChangeSetName", "made",
                "ChangeSetType", "CREATE", "TemplateBody", PLAIN, "NotificationARNs.member.1", TOPIC,
                "DeploymentConfig.Mode", "EXPRESS"));
        root("CreateChangeSet", request);
        Element changeSet = root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made"));
        assertEquals(TOPIC, child(changeSet, "NotificationARNs").getTextContent());
        assertEquals("EXPRESS", text(child(changeSet, "DeploymentConfig"), "Mode"));
        assertEquals("true", text(child(changeSet, "DeploymentConfig"), "DisableRollback"));
        assertSettings(List.of(), List.of(), null, null);

        service.executeChangeSetForRequest(STACK, "made", REGION).get();
        assertSettings(List.of(TOPIC), List.of(), null, null);
        assertDeployment("EXPRESS", "true");
    }

    @Test
    void aTemplateReadsTheTopicsAndAnotherTopicIsAnUpdateOfWhatReadsThem() throws Exception {
        run("CreateStack", TOLD, "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC,
                "NotificationARNs.member.2", OTHER_TOPIC));
        assertTold("topics " + TOPIC + " " + OTHER_TOPIC, "First", "Second");
        assertNothingToUpdate(Map.of());

        run("UpdateStack", TOLD, "UPDATE_COMPLETE", Map.of("NotificationARNs.member.1", OTHER_TOPIC));
        assertTold("topics " + OTHER_TOPIC, "First", "Second");
        assertNothingToUpdate(Map.of("NotificationARNs.member.1", OTHER_TOPIC));

        run("UpdateStack", TOLD, "UPDATE_COMPLETE", Map.of("NotificationARNs", ""));
        assertTold("topics ", "First");
    }

    @Test
    void anUpdateThatIsRolledBackLeavesTheTopicsATemplateReads() throws Exception {
        run("CreateStack", TOLD, "CREATE_COMPLETE", Map.of("NotificationARNs.member.1", TOPIC));
        // The test's resource refuses the value.
        run("UpdateStack", TOLD, "UPDATE_ROLLBACK_COMPLETE", Map.of("NotificationARNs.member.1", "refused"));

        assertTold("topics " + TOPIC, "First", "Second");
        assertNothingToUpdate(Map.of());
    }

    @Test
    void aChangeSetIsAnsweredWithWhatItsRequestGives() throws Exception {
        root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "bare", "ChangeSetType", "CREATE",
                "TemplateBody", PLAIN));
        Element bare = root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "bare"));
        assertEquals("", text(bare, "Capabilities"));
        assertEquals("false", text(bare, "IncludeNestedStacks"));
        for (String absent : List.of("Description", "Parameters", "Tags", "OnStackFailure")) {
            assertNull(text(bare, absent), absent);
        }

        Map<String, String> request = new HashMap<>(Map.of("StackName", STACK, "ChangeSetName", "full",
                "ChangeSetType", "CREATE", "TemplateBody", SECRET, "Description", "To review",
                "OnStackFailure", "DELETE", "Capabilities.member.1", "CAPABILITY_IAM",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "one"));
        request.putAll(Map.of(
                "Parameters.member.1.ParameterKey", "Hidden", "Parameters.member.1.ParameterValue", "s3cret",
                "Parameters.member.2.ParameterKey", "Shown", "Parameters.member.2.ParameterValue", "seen"));
        root("CreateChangeSet", request);
        Element full = root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "full"));
        assertEquals("To review", text(full, "Description"));
        assertEquals("CAPABILITY_IAM", text(full, "Capabilities"));
        assertEquals("DELETE", text(full, "OnStackFailure"));
        assertEquals(List.of("team", "one"), List.of(texts(full, "Key").getFirst(), texts(full, "Value").getFirst()));
        List<String> names = texts(full, "ParameterKey");
        List<String> values = texts(full, "ParameterValue");
        assertEquals(Map.of("Hidden", "****", "Shown", "seen"), Map.of(names.get(0), values.get(0), names.get(1),
                values.get(1)));

        Element listed = child(root("ListChangeSets", Map.of("StackName", STACK)), "Summaries");
        assertEquals(List.of("bare", "full"), texts(listed, "ChangeSetName"));
        assertEquals(List.of("To review"), texts(listed, "Description"));
        for (String told : List.of("StackId", "StackName", "CreationTime", "IncludeNestedStacks")) {
            assertEquals(List.of(text(bare, told), text(full, told)), texts(listed, told));
        }
        assertRefused("ListChangeSets", Map.of("StackName", STACK, "NextToken", "none"), "ValidationError",
                "none is not a valid NextToken");
        assertRefused("ListChangeSets", Map.of("StackName", "missing"), "ValidationError",
                "Stack [missing] does not exist");
    }

    @ParameterizedTest
    @CsvSource({"ROLLBACK, ROLLBACK_COMPLETE", "DO_NOTHING, CREATE_FAILED", "DELETE, DELETE_COMPLETE"})
    void aChangeSetSaysWhatBecomesOfAStackThatFails(String onStackFailure, String status) throws Exception {
        root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made", "ChangeSetType", "CREATE",
                "TemplateBody", REFUSED, "OnStackFailure", onStackFailure));
        Stack stack = CloudFormationServiceFixture.stack(service, STACK);
        assertRefused("ExecuteChangeSet",
                Map.of("StackName", STACK, "ChangeSetName", "made", "DisableRollback", "true"),
                "ValidationError", "Either DisableRollback or OnStackFailure can be specified, but not both. "
                        + "Validation error as OnStackFailure parameter was specified during CreateChangeSet.");
        assertEquals("REVIEW_IN_PROGRESS", stack.getStatus());

        root("ExecuteChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made"));
        awaitStatus(stack, status);
        assertEquals("DO_NOTHING".equals(onStackFailure), stack.isDisableRollback());
    }

    @Test
    void aStackThatIsUpdatedIsNotDeletedOnFailure() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");
        assertRefused("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made", "TemplateBody", TEMPLATE,
                "OnStackFailure", "DELETE"), "ValidationError",
                "OnStackFailure parameter can only be specified to DELETE when ChangeSetType is CREATE.");
    }

    @Test
    void aChangeSetSaysWhatBecomesOfAResourceItTakesFromTheStack() throws Exception {
        String topic = "{Type: AWS::SNS::Topic, Properties: {TopicName: %s}, "
                + "DeletionPolicy: %s, UpdateReplacePolicy: %s}";
        run("CreateStack", "Resources: {Removed: " + topic.formatted("a", "Delete", "Retain") + ", Left: "
                + topic.formatted("b", "Retain", "Delete") + ", Renamed: " + topic.formatted("c", "Retain", "Delete")
                + ", Kept: " + topic.formatted("d", "Delete", "Delete") + ", Same: {Type: AWS::Test::Resource}}",
                "CREATE_COMPLETE");
        root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made", "TemplateBody",
                "Resources: {Renamed: " + topic.formatted("cc", "Retain", "Delete") + ", Kept: "
                        + topic.formatted("dd", "Delete", "Retain") + ", Added: {Type: AWS::Test::Resource}, "
                        + "Same: {Type: AWS::Test::Resource, Properties: {Value: other}}}"));

        Element changes = child(root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "made")),
                "Changes");
        Map<String, String> actions = new HashMap<>();
        NodeList found = changes.getElementsByTagName("ResourceChange");
        for (int i = 0; i < found.getLength(); i++) {
            Element change = (Element) found.item(i);
            actions.put(text(change, "LogicalResourceId"), String.valueOf(text(change, "PolicyAction")));
        }
        assertEquals(Map.of("Removed", "Delete", "Left", "Retain", "Renamed", "ReplaceAndDelete", "Kept",
                "ReplaceAndRetain", "Added", "null", "Same", "null"), actions);
    }

    @Test
    void aNameThatAChangeSetHasIsNotGivenToAnotherOne() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE");
        Map<String, String> request = Map.of("StackName", STACK, "ChangeSetName", "made", "TemplateBody", TEMPLATE,
                "Parameters.member.1.ParameterKey", "Stage", "Parameters.member.1.ParameterValue", "a",
                "ClientToken", "first");
        String id = text(root("CreateChangeSet", request), "Id");
        assertEquals(id, text(root("CreateChangeSet", request), "Id"));
        assertMismatch(request, "ClientToken", "second", "ClientToken");
        assertMismatch(request, "TemplateBody", UPDATED, "Template");
        assertMismatch(request, "Parameters.member.1.ParameterValue", "b", "Parameters");
        assertEquals(List.of(id), texts(root("ListChangeSets", Map.of("StackName", STACK)), "ChangeSetId"));

        service.executeChangeSetForRequest(STACK, "made", REGION).get();
        assertNotEquals(id, text(root("CreateChangeSet", with(request, "TemplateBody", UPDATED)), "Id"));
    }

    /** The change set got the hidden value from the stack, so its own template does not decide whether it is told. */
    @Test
    void aHiddenValueThatAChangeSetKeepsStaysHidden() throws Exception {
        run("CreateStack", SECRET, "CREATE_COMPLETE", Map.of("Parameters.member.1.ParameterKey", "Hidden",
                "Parameters.member.1.ParameterValue", "secret", "Parameters.member.2.ParameterKey", "Shown",
                "Parameters.member.2.ParameterValue", "plain"));
        root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "open",
                "TemplateBody", SECRET.replace(", NoEcho: true", "") + "\nDescription: open",
                "Parameters.member.1.ParameterKey", "Hidden", "Parameters.member.1.UsePreviousValue", "true",
                "Parameters.member.2.ParameterKey", "Shown", "Parameters.member.2.UsePreviousValue", "true"));

        Element parameters = child(root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "open")),
                "Parameters");
        boolean hiddenFirst = "Hidden".equals(texts(parameters, "ParameterKey").getFirst());
        assertEquals(hiddenFirst ? List.of("****", "plain") : List.of("plain", "****"),
                texts(parameters, "ParameterValue"));
    }

    private void assertMismatch(Map<String, String> request, String name, String value, String attribute) {
        assertRefused("CreateChangeSet", with(request, name, value), "AlreadyExistsException",
                "ChangeSet made cannot be created due to a mismatch with existing attribute " + attribute);
    }

    private static Map<String, String> with(Map<String, String> request, String name, String value) {
        Map<String, String> changed = new HashMap<>(request);
        changed.put(name, value);
        return changed;
    }

    /** Refused by an exception or by the answer, as the handler has both. */
    private void assertRefused(String action, Map<String, String> request, String code, String message) {
        String told;
        try {
            told = CloudFormationServiceFixture.query(service, action, request, REGION).getEntity().toString();
        } catch (AwsException e) {
            told = "<Code>" + e.getErrorCode() + "</Code><Message>" + e.getMessage() + "</Message>";
        }
        assertTrue(told.contains("<Code>" + code + "</Code>"), told);
        assertTrue(told.contains("<Message>" + message + "</Message>"), told);
    }

    @Test
    void aChangeSetShowsWhatItsTopicsChange() throws Exception {
        run("CreateStack", TOLD, "CREATE_COMPLETE");
        assertTold("topics ", "First");
        for (String topic : List.of(TOPIC, OTHER_TOPIC)) {
            root("CreateChangeSet", Map.of("StackName", STACK, "ChangeSetName", "told", "TemplateBody", TOLD,
                    "NotificationARNs.member.1", topic));
            Element changes = child(root("DescribeChangeSet", Map.of("StackName", STACK, "ChangeSetName", "told")),
                    "Changes");
            boolean first = TOPIC.equals(topic);
            assertEquals(first ? Set.of("First", "Second") : Set.of("First"),
                    Set.copyOf(texts(changes, "LogicalResourceId")));
            service.executeChangeSetForRequest(STACK, "told", REGION).get();
            assertTold("topics " + topic, "First", "Second");
        }
    }

    private void assertTold(String output, String... resources) throws Exception {
        assertEquals(output, text(child(child(described(), "Outputs"), "member"), "OutputValue"));
        assertEquals(List.of(resources), texts(root("DescribeStackResources", Map.of("StackName", STACK)),
                "LogicalResourceId"));
    }

    private void assertNothingToUpdate(Map<String, String> settings) {
        Map<String, String> request = new HashMap<>(settings);
        request.putAll(Map.of("StackName", STACK, "TemplateBody", TOLD));
        Object answer = CloudFormationServiceFixture.query(service, "UpdateStack", request, REGION).getEntity();
        assertTrue(answer.toString().contains("No updates are to be performed."), answer.toString());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "STANDARD, -, ROLLBACK_COMPLETE, false, Rollback requested by user.",
            "EXPRESS, -, CREATE_FAILED, true, The following resource(s) failed to create via Express Mode: [First].",
            "EXPRESS, false, ROLLBACK_COMPLETE, false, Stack operation completed using Express Mode.",
            "STANDARD, true, CREATE_FAILED, true, The following resource(s) failed to create: [First]."})
    void anExpressCreateIsNotRolledBackUnlessItAsksForIt(String mode, String disableRollback, String status,
                                                        String answered, String reason) throws Exception {
        Map<String, String> deployment = new HashMap<>(Map.of("DeploymentConfig.Mode", mode));
        if (disableRollback != null) {
            deployment.put("DeploymentConfig.DisableRollback", disableRollback);
        }
        run("CreateStack", REFUSED, status, deployment);

        assertDeployment(mode, answered);
        assertTrue(text(described(), "StackStatusReason").contains(reason), text(described(), "StackStatusReason"));
        assertEquals(answered, text(described(), "DisableRollback"));
    }

    @Test
    void theModeIsOfTheLastOperation() throws Exception {
        run("CreateStack", PLAIN, "CREATE_COMPLETE", Map.of("DeploymentConfig.Mode", "EXPRESS"));
        assertDeployment("EXPRESS", "true");

        run("UpdateStack", TEMPLATE, "UPDATE_COMPLETE");
        assertDeployment("STANDARD", "false");
        assertNull(text(described(), "StackStatusReason"));
    }

    @Test
    void aNestedStackRunsInTheModeOfItsParent() throws Exception {
        String nesting = "Resources: {Nested: {Type: AWS::CloudFormation::Stack, Properties: "
                + "{TemplateURL: 'http://localhost/templates/child.yaml'}}}";
        nested(PLAIN);
        run("CreateStack", nesting, "CREATE_COMPLETE", Map.of("DeploymentConfig.Mode", "EXPRESS"));
        String child = text(member("DescribeStackResources", Map.of("StackName", STACK)), "PhysicalResourceId");
        assertEquals("EXPRESS", text(child(described(child), "DeploymentConfig"), "Mode"));

        nested(TEMPLATE);
        run("UpdateStack", "Description: Changed\n" + nesting, "UPDATE_COMPLETE");
        assertEquals("STANDARD", text(child(described(child), "DeploymentConfig"), "Mode"));
    }

    private void nested(String template) {
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                template.getBytes(StandardCharsets.UTF_8), "text/yaml"));
    }

    @Test
    void twoValuesOfDisableRollbackThatDifferAreRefused() {
        AwsException refusal = assertThrows(AwsException.class, () -> run("CreateStack", PLAIN, "CREATE_COMPLETE",
                Map.of("DisableRollback", "true", "DeploymentConfig.DisableRollback", "false")));

        assertEquals("ValidationError", refusal.getErrorCode());
        assertEquals("Conflicting values for DisableRollback: the top-level DisableRollback and "
                + "DeploymentConfig.DisableRollback must not be set to different values.", refusal.getMessage());
    }

    @Test
    void aTimeoutThatIsNoIntegerLeavesNoStackBehind() throws Exception {
        assertThrows(AwsException.class, () -> run("CreateStack", PLAIN, "CREATE_COMPLETE",
                Map.of("TimeoutInMinutes", "99999999999")));

        run("CreateStack", PLAIN, "CREATE_COMPLETE");
    }

    private void assertDeployment(String mode, String disableRollback) throws Exception {
        Element deployment = child(described(), "DeploymentConfig");
        assertEquals(mode, text(deployment, "Mode"));
        assertEquals(disableRollback, text(deployment, "DisableRollback"));
    }

    private void assertSettings(List<String> topics, List<String> alarms, String monitoring, String timeout)
            throws Exception {
        Element stack = described();
        assertEquals(topics, texts(child(stack, "NotificationARNs"), "member"));
        assertEquals(alarms, texts(child(stack, "RollbackConfiguration"), "Arn"));
        assertEquals(monitoring, text(child(stack, "RollbackConfiguration"), "MonitoringTimeInMinutes"));
        assertEquals(timeout, text(stack, "TimeoutInMinutes"));
    }

    private static List<String> texts(Element parent, String name) {
        List<String> texts = new ArrayList<>();
        NodeList found = parent.getElementsByTagName(name);
        for (int i = 0; i < found.getLength(); i++) {
            texts.add(found.item(i).getTextContent());
        }
        return texts;
    }

    private void run(String action, String template, String status) throws Exception {
        run(action, template, status, Map.of());
    }

    private void run(String action, String template, String status, Map<String, String> settings) throws Exception {
        Map<String, String> request = new HashMap<>(settings);
        request.putAll(Map.of("StackName", STACK, "TemplateBody", template));
        root(action, request);
        awaitStatus(CloudFormationServiceFixture.stack(service, STACK), status);
    }

    private static void awaitStatus(Stack stack, String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!status.equals(stack.getStatus()) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(status, stack.getStatus());
    }

    private Element described() throws Exception {
        return described(STACK);
    }

    private Element described(String stack) throws Exception {
        return member("DescribeStacks", Map.of("StackName", stack));
    }

    private Element member(String action, Map<String, String> params) throws Exception {
        return (Element) root(action, params).getElementsByTagName("member").item(0);
    }

    private Element root(String action, Map<String, String> params) throws Exception {
        Object answer = CloudFormationServiceFixture.query(service, action, params, REGION).getEntity();
        Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new InputSource(new StringReader(answer.toString()))).getDocumentElement();
        assertEquals(action + "Response", root.getTagName(), answer.toString());
        return child(root, action + "Result");
    }

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (name.equals(node.getNodeName())) {
                return (Element) node;
            }
        }
        throw new AssertionError("No " + name + " in " + members(parent));
    }

    private static Set<String> members(Element parent) {
        Set<String> names = new LinkedHashSet<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            names.add(node.getNodeName());
        }
        return names;
    }

    private static String text(Element parent, String name) {
        return members(parent).contains(name) ? child(parent, name).getTextContent() : null;
    }

    private static final class TestProvisioner implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of("AWS::Test::Resource", "AWS::SNS::Topic");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if ("refused".equals(ctx.resolveOptional(properties, "Value"))) {
                throw new IllegalStateException("refused");
            }
            resource.setPhysicalId("made-" + resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
