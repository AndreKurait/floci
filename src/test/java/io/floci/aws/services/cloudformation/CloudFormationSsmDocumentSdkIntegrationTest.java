package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.model.ResourceChange;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetDocumentResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSsmDocumentSdkIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final String account = TestAccounts.randomId();
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("ssm-document", account);
    @RegisterExtension
    final CfnTestStack producer = new CfnTestStack("ssm-mode", account);
    /** The name the template gives the document. */
    private final String named = "inventory-" + stack.name();
    private final ObjectNode template = (ObjectNode) MAPPER.readTree("""
            {"Resources": {"Inventory": {"Type": "AWS::SSM::Document", "Properties": {
               "Name": {"Fn::Sub": "inventory-${AWS::StackName}"}, "DocumentType": "Command",
               "Content": {"schemaVersion": "2.2", "description": {"Fn::Sub": "Inventory in ${AWS::Region}"},
                 "mainSteps": [{"action": "aws:softwareInventory", "name": "collectInventory",
                   "inputs": {"applications": "Enabled"}}]}}}},
             "Outputs": {"DocumentName": {"Value": {"Ref": "Inventory"}}}}""");
    private final ObjectNode properties = template.withObject("/Resources/Inventory/Properties");

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void stackCreatesTheDocumentReturnedByRefAndDeletesItsBackingContent(String region) {
        stack.in(Region.of(region));
        stack.create(template.toString());
        assertEquals(named, current());
        assertEquals(named, stack.resources(stack.name()).get("Inventory"));
        GetDocumentResponse document = ssm().getDocument(request -> request.name(named));
        assertEquals(named, document.name());
        assertEquals("Command", document.documentTypeAsString());
        assertEquals("1", document.documentVersion());
        JsonNode content = MAPPER.readTree(document.content());
        assertEquals("2.2", content.path("schemaVersion").asString());
        assertEquals("aws:softwareInventory", content.at("/mainSteps/0/action").asString());
        assertEquals("Inventory in " + region, content.path("description").asString());
        stack.delete();
        assertMissing(named);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void newVersionsRollbackAndRetryThroughTheSelectedDefault(String region) {
        stack.in(Region.of(region));
        String collision = "/" + named;
        ssm().putParameter(request -> request.name(collision).type("String").value("foreign"));
        properties.put("UpdateMethod", "NewVersion");
        stack.create(template.toString());
        describe("second");
        stack.update(template.toString(), "UPDATE_COMPLETE");
        assertDocument(named, "$DEFAULT", "2", "second");
        assertDocument(named, "1", "1", "Inventory in " + region);

        describe("third");
        // The name comes from the document, so the validation before provisioning does not see the collision.
        template.withObject("/Resources").set("Blocked", MAPPER.readTree("""
                {"Type": "AWS::SSM::Parameter", "DependsOn": "Inventory", "Properties": {
                  "Type": "String", "Value": "replace", "Name": {"Fn::Sub": "/${Inventory}"}}}"""));
        stack.update(template.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertDocument(named, "$DEFAULT", "2", "second");
        assertDocument(named, "$LATEST", "3", "third");
        assertEquals("foreign", parameter(collision));

        template.withObject("/Resources").remove("Blocked");
        stack.update(template.toString(), "UPDATE_COMPLETE");
        assertDocument(named, "$DEFAULT", "3", "third");
        assertDocument(named, "$LATEST", "3", "third");
        assertEquals(named, current());
        stack.delete();
        assertMissing(named);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void namedReplacementRequiresANewNameAndDeletesOnlyTheDisplacedDocument(String region) {
        stack.in(Region.of(region));
        stack.create(template.toString());
        describe("second");
        stack.update(template.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(named, current());
        assertDocument(named, "$DEFAULT", "1", "Inventory in " + region);
        String reason = stack.reasonOf(stack.name(), "Inventory");
        assertTrue(reason.contains("without changing Name"), reason);

        properties.put("Name", named + "-next");
        stack.update(template.toString(), "UPDATE_COMPLETE");
        assertEquals(named + "-next", current());
        assertDocument(named + "-next", "$DEFAULT", "1", "second");
        assertMissing(named);
        stack.delete();
        assertMissing(named + "-next");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void generatedReplacementHonorsRetentionAndDeletesTheCurrentDocument(boolean retain) {
        if (retain) {
            template.withObject("/Resources/Inventory").put("UpdateReplacePolicy", "Retain");
        }
        String original = createUnnamed();
        describe("second");
        stack.update(template.toString(), "UPDATE_COMPLETE");
        String replacement = current();
        assertNotEquals(original, replacement);
        assertDocument(replacement, "$DEFAULT", "1", "second");
        if (retain) {
            assertDocument(original, "$DEFAULT", "1", "Inventory in us-east-1");
        } else {
            assertMissing(original);
        }
        stack.delete();
        assertMissing(replacement);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void createWithNewVersionDoesNotAdoptOrDeleteAnUnmanagedDocument(String region) {
        stack.in(Region.of(region));
        ssm().createDocument(request -> request.name(named).documentType("Command")
                .content("{\"schemaVersion\":\"2.2\",\"description\":\"foreign\",\"mainSteps\":[]}"));
        properties.put("UpdateMethod", "NewVersion");
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertDocument(named, "$DEFAULT", "1", "foreign");
        stack.delete();
        assertDocument(named, "$DEFAULT", "1", "foreign");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-content", "invalid-json", "unsupported-format", "unsupported-attachments"})
    void rejectedPropertiesNeverCreateABackingDocument(String invalid) {
        switch (invalid) {
            case "missing-content" -> properties.remove("Content");
            case "invalid-json" -> properties.put("Content", "not json");
            case "unsupported-format" -> properties.put("DocumentFormat", "YAML");
            default -> properties.putArray("Attachments").addObject()
                    .put("Key", "S3FileUrl").putArray("Values").add("s3://attachment/input.txt");
        }
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertMissing(named);
    }

    /** {@code written} is the template's UpdateMethod, a literal or what its parameter or its condition gives. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Replace    | \"Replace\"                                          | True",
            "NewVersion | \"NewVersion\"                                       | False",
            "Replace    |                                                      | True",
            "Replace    | {\"Ref\": \"Method\"}                                | True",
            "NewVersion | {\"Ref\": \"Method\"}                                | False",
            "NewVersion | {\"Fn::If\": [\"IsNew\", \"NewVersion\", \"Replace\"]} | False"})
    void changeSetContentModesPreserveThePreviewedIdentity(String method, String written, String replacement) {
        String original = createUnnamed();
        describe("second");
        if (written != null) {
            properties.set("UpdateMethod", MAPPER.readTree(written));
        }
        if (written != null && written.startsWith("{")) {
            template.set("Parameters", MAPPER.readTree("""
                    {"Method": {"Type": "String", "Default": "%s"}}""".formatted(method)));
            template.set("Conditions", MAPPER.readTree("""
                    {"IsNew": {"Fn::Equals": [{"Ref": "Method"}, "NewVersion"]}}"""));
        }
        ResourceChange change = stack.preview(template.toString(), "Inventory");
        assertEquals(replacement, change.replacementAsString());
        assertEquals(original, change.physicalResourceId());
        assertDocument(original, "$DEFAULT", "1", "Inventory in us-east-1");
        stack.execute();
        assertUpdated(original, "Inventory in us-east-1", method, "second");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Replace", "NewVersion"})
    void outputSelectedUpdateMethodHasConditionalReplacement(String method) {
        producer.create("""
                {"Resources": {"Mode": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "x"}}},
                 "Outputs": {"Method": {"Value": "%s"}}}""".formatted(method));
        String original = createUnnamed();
        describe("second");
        properties.putObject("UpdateMethod").putObject("Fn::GetStackOutput")
                .put("StackName", producer.name()).put("OutputName", "Method");
        assertEquals("Conditional", stack.preview(template.toString(), "Inventory").replacementAsString());
        assertDocument(original, "$DEFAULT", "1", "Inventory in us-east-1");
        stack.execute();
        assertUpdated(original, "Inventory in us-east-1", method, "second");
    }

    @ParameterizedTest
    @CsvSource({"Replace, Ref, True", "NewVersion, Ref, False", "Replace, GetAtt, Conditional",
            "NewVersion, GetAtt, False"})
    void referencedContentPreservesTheUpdateMethod(String method, String reference, String replacement) {
        String name = "/" + stack.name();
        boolean renamed = "Ref".equals(reference);
        String before = renamed ? name : "first";
        String after = renamed ? name + "-next" : "second";
        template.withObject("/Resources").set("Source", MAPPER.readTree("""
                {"Type": "AWS::SSM::Parameter", "Properties": {"Name": "%s", "Type": "String", "Value": "first"}}"""
                .formatted(name)));
        properties.put("UpdateMethod", method);
        properties.withObject("/Content").set("description", MAPPER.readTree(renamed
                ? "{\"Ref\": \"Source\"}" : "{\"Fn::GetAtt\": [\"Source\", \"Value\"]}"));
        String original = createUnnamed();
        assertDocument(original, "$DEFAULT", "1", before);
        template.withObject("/Resources/Source/Properties").put(renamed ? "Name" : "Value", after);
        assertEquals(replacement, stack.preview(template.toString(), "Inventory").replacementAsString());
        assertDocument(original, "$DEFAULT", "1", before);
        stack.execute();
        assertUpdated(original, before, method, after);
        assertEquals(renamed ? "first" : after, parameter(renamed ? after : name));
        String current = current();
        stack.delete();
        assertMissing(current);
    }

    @Test
    void newVersionModeCannotDowngradeAChangedName() {
        properties.put("UpdateMethod", "NewVersion");
        stack.create(template.toString());
        properties.put("Name", named + "-renamed");
        assertEquals("True", stack.preview(template.toString(), "Inventory").replacementAsString());
        stack.execute();
        assertEquals(named + "-renamed", current());
        assertDocument(named + "-renamed", "$DEFAULT", "1", "Inventory in us-east-1");
        assertMissing(named);
    }

    @Test
    void changingOnlyTheUpdateMethodLeavesTheCurrentVersion() {
        properties.put("UpdateMethod", "NewVersion");
        stack.create(template.toString());
        properties.remove("UpdateMethod");
        assertEquals("False", stack.preview(template.toString(), "Inventory").replacementAsString());
        stack.execute();
        assertEquals(named, current());
        assertDocument(named, "$DEFAULT", "1", "Inventory in us-east-1");
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }

    /** The name the stack's document has now. */
    private String current() {
        return stack.output("DocumentName");
    }

    /** Creates the stack without a name for its document, and returns the one the document got. */
    private String createUnnamed() {
        properties.remove("Name");
        stack.create(template.toString());
        return current();
    }

    private void describe(String description) {
        properties.withObject("/Content").put("description", description);
    }

    private String parameter(String name) {
        return ssm().getParameter(request -> request.name(name)).parameter().value();
    }

    /** Asserts what an update with {@code method} left: a new document, or a second version of the original. */
    private void assertUpdated(String original, String before, String method, String after) {
        boolean replaced = "Replace".equals(method);
        assertEquals(replaced, !original.equals(current()));
        if (replaced) {
            assertMissing(original);
        } else {
            assertDocument(original, "1", "1", before);
        }
        assertDocument(current(), "$DEFAULT", replaced ? "1" : "2", after);
    }

    private void assertDocument(String name, String selector, String version, String description) {
        GetDocumentResponse document = ssm().getDocument(request -> request.name(name).documentVersion(selector));
        assertEquals(version, document.documentVersion());
        assertEquals(description, MAPPER.readTree(document.content()).path("description").asString());
    }

    private void assertMissing(String name) {
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, () -> ssm().getDocument(request -> request.name(name)));
    }
}
