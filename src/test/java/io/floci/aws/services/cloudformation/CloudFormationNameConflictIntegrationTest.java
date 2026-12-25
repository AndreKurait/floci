package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.DescribeChangeSetResponse;
import software.amazon.awssdk.services.cloudformation.model.DescribeEventsRequest;
import software.amazon.awssdk.services.cloudformation.model.OperationEntry;
import software.amazon.awssdk.services.cloudformation.model.OperationEvent;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Creating or updating a stack, or creating a change set, with a new resource under a name that is taken fails before
 * anything is provisioned, and DescribeEvents gives every such resource, as recorded on AWS.
 */
@QuarkusTest
class CloudFormationNameConflictIntegrationTest {

    private static final String PARAMETER = """
            "%s": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s", "Name": %s}}""";
    private static final String GROUP = """
            "%s": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "%s"}}""";
    private static final String FAILED = "Validation failed with %d error(s). Call DescribeEvents to retrieve the full"
            + " list of issues with resource and property details, resolve each error, then retry the operation.";
    private static final String SEE_EVENTS = "Validation failure detected. See the operation's FAILED event for"
            + " details.";

    @RegisterExtension
    final CfnTestStack fixture = new CfnTestStack("cfn-names");

    private final List<String> stacks = new ArrayList<>();
    private CloudFormationClient cfn;
    private String name;

    @BeforeEach
    void setUp() {
        cfn = fixture.client(CloudFormationClient.builder());
        name = fixture.name();
    }

    @AfterEach
    void deleteStacks() {
        stacks.reversed().forEach(stack -> CfnStackWaits.deleteStack(cfn, stack));
    }

    @Test
    void aCreateReportsEveryTakenNameAndProvisionsNothing() {
        owner(PARAMETER.formatted("P", "one", quoted(name)) + ", " + GROUP.formatted("G", name));

        String stack = create("taken", GROUP.formatted("Free", name + "-free") + ", "
                + GROUP.formatted("Logs", name) + ", " + PARAMETER.formatted("Setting", "two", quoted(name)));
        Stack failed = CfnStackWaits.awaitStatus(cfn, stack, "ROLLBACK_COMPLETE");

        assertEquals(List.of("CREATE_IN_PROGRESS null User Initiated", "CREATE_FAILED VALIDATION_FAILED "
                        + FAILED.formatted(2), "ROLLBACK_IN_PROGRESS null " + SEE_EVENTS,
                "ROLLBACK_COMPLETE null null"), stackEvents(stack));
        List<String> findings = List.of(
                "CREATE_STACK Setting AWS::SSM::Parameter Resource of type 'AWS::SSM::Parameter' with identifier '"
                        + name + "' already exists.",
                "CREATE_STACK Logs AWS::Logs::LogGroup Resource of type 'AWS::Logs::LogGroup' with identifier '"
                        + name + "' already exists.");
        assertEquals(findings, findings(request -> request.stackName(stack)));
        assertEquals(findings, findings(request -> request.stackName(stack).filters(f -> f.failedEvents(true))));
        assertEquals(List.of("ROLLBACK", "CREATE_STACK"), failed.lastOperations().stream()
                .map(OperationEntry::operationTypeAsString).toList());
        assertEquals("one", value(name));
    }

    @Test
    void anUpdateIsCheckedForTheResourcesItAdds() {
        owner(PARAMETER.formatted("P", "one", quoted(name)));
        String own = PARAMETER.formatted("Own", "%s", quoted(name + "-own"));
        String stack = create("own", own.formatted("one"));
        CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE");
        String update = resources(own.formatted("two") + ", " + PARAMETER.formatted("Added", "x", quoted(name)));

        String operation = cfn.updateStack(request -> request.stackName(stack).templateBody(update)).operationId();
        CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("UPDATE_STACK Added AWS::SSM::Parameter Resource of type 'AWS::SSM::Parameter' with"
                + " identifier '" + name + "' already exists."), findings(request -> request.operationId(operation)));
        assertEquals(List.of("UPDATE_IN_PROGRESS null User Initiated", "UPDATE_FAILED VALIDATION_FAILED "
                        + FAILED.formatted(1)),
                stackEvents(stack).stream().filter(event -> event.contains("UPDATE_IN_PROGRESS ")
                        || event.contains("_FAILED ")).toList());
        assertEquals("one", value(name + "-own"));

        cfn.updateStack(request -> request.stackName(stack).templateBody(update).disableValidation(true));
        CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, findings(request -> request.stackName(stack)).size(), "the second update is not validated");
        assertTrue(failures(stack).contains("Added"), failures(stack).toString());

        CfnStackWaits.updateStack(cfn, stack, resources(own.formatted("three")), "UPDATE_COMPLETE");
        assertEquals("three", value(name + "-own"));
    }

    @Test
    void aStackThatDoesNotRollBackStaysFailedAndTakesTheNextUpdate() {
        owner(PARAMETER.formatted("P", "one", quoted(name)));
        String own = PARAMETER.formatted("Own", "%s", quoted(name + "-own"));
        String stack = name + "-kept";
        stacks.add(stack);
        cfn.createStack(request -> request.stackName(stack).disableRollback(true)
                .templateBody(resources(PARAMETER.formatted("Setting", "two", quoted(name)))));
        CfnStackWaits.awaitStatus(cfn, stack, "CREATE_FAILED");
        assertEquals(List.of("CREATE_IN_PROGRESS null User Initiated", "CREATE_FAILED VALIDATION_FAILED "
                + FAILED.formatted(1)), stackEvents(stack));

        cfn.updateStack(request -> request.stackName(stack).disableRollback(true)
                .templateBody(resources(own.formatted("one"))));
        CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
        cfn.updateStack(request -> request.stackName(stack).disableRollback(true).templateBody(resources(
                own.formatted("two") + ", " + PARAMETER.formatted("Added", "x", quoted(name)))));
        CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_FAILED");

        assertEquals("UPDATE_FAILED VALIDATION_FAILED " + FAILED.formatted(1), stackEvents(stack).getLast());
        assertEquals("one", value(name + "-own"));
        assertEquals("one", value(name));
    }

    @Test
    void aChangeSetWithATakenNameCannotBeExecuted() {
        owner(PARAMETER.formatted("P", "one", quoted(name)) + ", " + GROUP.formatted("G", name));
        String stack = name + "-reviewed";
        String one = resources(PARAMETER.formatted("Setting", "two", quoted(name)));

        DescribeChangeSetResponse single = changeSet(stack, "single", one, false);
        assertEquals("FAILED UNAVAILABLE The following hook(s)/validation failed:"
                + " [AWS::EarlyValidation::ResourceExistenceCheck]. To troubleshoot Early Validation errors, use the"
                + " DescribeEvents API for detailed failure information.", state(single));
        assertEquals(List.of("CREATE_CHANGESET Setting AWS::SSM::Parameter Resource of type 'AWS::SSM::Parameter' with"
                + " identifier '" + name + "' already exists."),
                findings(request -> request.changeSetName(single.changeSetId())));
        assertEquals("REVIEW_IN_PROGRESS", cfn.describeStacks(request -> request.stackName(stack)).stacks().getFirst()
                .stackStatusAsString());
        CloudFormationException refused = assertThrows(CloudFormationException.class,
                () -> cfn.executeChangeSet(request -> request.changeSetName(single.changeSetId())));
        assertEquals("InvalidChangeSetStatus", refused.awsErrorDetails().errorCode());

        DescribeChangeSetResponse two = changeSet(stack, "two",
                resources(GROUP.formatted("Logs", name) + ", " + PARAMETER.formatted("Setting", "two", quoted(name))),
                false);
        assertEquals("FAILED UNAVAILABLE Validation failed with 2 error(s). The following validation(s) failed:"
                + " [AWS::EarlyValidation::ResourceExistenceCheck]. Call DescribeEvents for details.", state(two));

        assertEquals("CREATE_COMPLETE AVAILABLE null",
                state(changeSet(stack, "free", one.replace(quoted(name), quoted(name + "-free")), false)));
        DescribeChangeSetResponse unchecked = changeSet(stack, "unchecked", one, true);
        assertEquals("CREATE_COMPLETE AVAILABLE null", state(unchecked));
        cfn.executeChangeSet(request -> request.changeSetName(unchecked.changeSetId()));
        CfnStackWaits.awaitStatus(cfn, stack, "ROLLBACK_COMPLETE");
        assertEquals(List.of(), findings(request -> request.stackName(stack)), "its execution does not validate");
        assertTrue(failures(stack).contains("Setting"), failures(stack).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{'Ref': 'Name'}",
        "{'Fn::Sub': '${AWS::StackName}'}",
        "{'Fn::Join': ['-', [{'Ref': 'First'}, {'Ref': 'Second'}]]}",
        "{'Fn::If': ['Named', {'Ref': 'Name'}, {'Ref': 'AWS::NoValue'}]}",
        "{'Fn::FindInMap': ['Names', 'of', 'parameter']}",
    })
    void aNameTheTemplateAndItsParametersGiveIsChecked(String given) {
        String taken = name + "-given";
        owner(PARAMETER.formatted("P", "one", quoted(taken)));

        String stack = create("given", given(given, taken));

        CfnStackWaits.awaitStatus(cfn, stack, "ROLLBACK_COMPLETE");
        assertEquals(List.of("CREATE_STACK Setting AWS::SSM::Parameter Resource of type 'AWS::SSM::Parameter' with"
                + " identifier '" + taken + "' already exists."), findings(request -> request.stackName(stack)));
        assertEquals(List.of(), failures(stack));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{'Fn::GetAtt': ['Source', 'Value']}",
        "{'Fn::Sub': '${Source.Value}'}",
        "{'Fn::ImportValue': '@taken@'}",
        "'{{resolve:ssm:@taken@}}'",
    })
    void aNameOnlyProvisioningGivesIsLeftToTheResource(String given) {
        String taken = name + "-given";
        cfn.createStack(request -> request.stackName(name).templateBody(resources(
                PARAMETER.formatted("P", taken, quoted(taken))).replaceFirst("\\}$", ", \"Outputs\": {\"Name\": {"
                        + "\"Value\": \"" + taken + "\", \"Export\": {\"Name\": \"" + taken + "\"}}}}")));
        stacks.add(name);
        CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");

        String stack = create("given", given(given, taken));

        CfnStackWaits.awaitStatus(cfn, stack, "ROLLBACK_COMPLETE");
        assertEquals(List.of(), findings(request -> request.stackName(stack)));
        assertTrue(failures(stack).contains("Setting"), failures(stack).toString());
    }

    /** The nested stack is validated even where the request for its parent leaves the validation out. */
    @Test
    void aNestedStackIsChecked() {
        owner(PARAMETER.formatted("P", "one", quoted(name)));
        S3Client s3 = fixture.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(request -> request.bucket(name));
        try {
            s3.putObject(request -> request.bucket(name).key("nested.json"), RequestBody.fromString(resources(
                    GROUP.formatted("Free", name + "-free") + ", "
                            + PARAMETER.formatted("Setting", "two", quoted(name)))));
            String stack = name + "-parent";
            stacks.add(stack);
            CfnStackWaits.createStackUnvalidated(cfn, stack, resources("""
                    "Nested": {"Type": "AWS::CloudFormation::Stack",
                               "Properties": {"TemplateURL": "http://localhost/%s/nested.json"}}
                    """.formatted(name)), "ROLLBACK_COMPLETE");

            assertEquals(List.of(), findings(request -> request.stackName(stack)));
            StackEvent failed = cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .filter(event -> "CREATE_FAILED".equals(event.resourceStatusAsString())).findFirst().orElseThrow();
            assertTrue(failed.resourceStatusReason().endsWith(FAILED.formatted(1)), failed.resourceStatusReason());
            assertEquals(List.of("CREATE_STACK Setting AWS::SSM::Parameter Resource of type 'AWS::SSM::Parameter' with"
                    + " identifier '" + name + "' already exists."),
                    findings(request -> request.stackName(failed.physicalResourceId())));
        } finally {
            s3.deleteObject(request -> request.bucket(name).key("nested.json"));
            s3.deleteBucket(request -> request.bucket(name));
        }
    }

    private void owner(String resources) {
        stacks.add(name);
        CfnStackWaits.createStack(cfn, name, resources(resources), "CREATE_COMPLETE");
    }

    /** Creates the stack {@code <name>-<suffix>} without waiting for it. */
    private String create(String suffix, String resources) {
        String stack = name + "-" + suffix;
        String template = resources.startsWith("{") ? resources : resources(resources);
        stacks.add(stack);
        cfn.createStack(request -> request.stackName(stack).templateBody(template));
        return stack;
    }

    private DescribeChangeSetResponse changeSet(String stack, String changeSet, String template, boolean unchecked) {
        if (!stacks.contains(stack)) {
            stacks.add(stack);
        }
        String id = cfn.createChangeSet(request -> request.stackName(stack).changeSetName(changeSet)
                .changeSetType(ChangeSetType.CREATE).templateBody(template).disableValidation(unchecked)).id();
        return cfn.describeChangeSet(request -> request.changeSetName(id));
    }

    private static String state(DescribeChangeSetResponse changeSet) {
        return changeSet.statusAsString() + " " + changeSet.executionStatusAsString() + " " + changeSet.statusReason();
    }

    /** What the validation found, newest first: the operation, the resource and the reason. */
    private List<String> findings(Consumer<DescribeEventsRequest.Builder> selector) {
        return cfn.describeEvents(selector).operationEvents().stream()
                .filter(event -> "VALIDATION_ERROR".equals(event.eventTypeAsString()))
                .map(CloudFormationNameConflictIntegrationTest::finding).toList();
    }

    private static String finding(OperationEvent event) {
        assertEquals("NAME_CONFLICT_VALIDATION FAILED FAIL /Resources/" + event.logicalResourceId(),
                event.validationName() + " " + event.validationStatusAsString() + " "
                        + event.validationFailureModeAsString() + " " + event.validationPath());
        assertEquals("", event.physicalResourceId());
        return event.operationTypeAsString() + " " + event.logicalResourceId() + " " + event.resourceType() + " "
                + event.validationStatusReason();
    }

    /** Every event of the stack in the order they came; one of a resource starts with its logical ID. */
    private List<String> stackEvents(String stack) {
        return cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().reversed().stream()
                .map(event -> (stack.equals(event.logicalResourceId()) ? "" : event.logicalResourceId() + " ")
                        + event.resourceStatusAsString() + " " + event.detailedStatusAsString() + " "
                        + event.resourceStatusReason()).toList();
    }

    /** The resources of the stack that failed as they were made. */
    private List<String> failures(String stack) {
        return cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> !stack.equals(event.logicalResourceId())
                        && "CREATE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::logicalResourceId).toList();
    }

    private String value(String parameter) {
        return fixture.client(SsmClient.builder()).getParameter(request -> request.name(parameter)).parameter().value();
    }

    /** A template with the parameter {@code Setting}, whose name is {@code given}. */
    private String given(String given, String taken) {
        return """
                {"Parameters": {"Name": {"Type": "String", "Default": "%1$s"},
                                "First": {"Type": "String", "Default": "%2$s"},
                                "Second": {"Type": "String", "Default": "given"}},
                 "Conditions": {"Named": {"Fn::Equals": [{"Ref": "Second"}, "given"]}},
                 "Mappings": {"Names": {"of": {"parameter": "%1$s"}}},
                 "Resources": {
                   "Source": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%1$s"}},
                   %3$s}}
                """.formatted(taken, name, PARAMETER.formatted("Setting", "two",
                        given.replace("@taken@", taken).replace('\'', '"')));
    }

    private static String resources(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    private static String quoted(String text) {
        return "\"" + text + "\"";
    }
}
