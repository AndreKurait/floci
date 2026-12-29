package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.AssociationDescription;
import software.amazon.awssdk.services.ssm.model.Target;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSsmAssociationSdkIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-association", TestAccounts.randomId());
    private final ObjectNode template = (ObjectNode) MAPPER.readTree("""
            {"Conditions": {"UseInventoryTag": {"Fn::Equals": ["enabled", "enabled"]},
               "OmitOptional": {"Fn::Equals": ["disabled", "enabled"]}},
             "Resources": {
               "Inventory": {"Type": "AWS::SSM::Document", "Properties": {
                 "Name": {"Fn::Sub": "inventory-${AWS::StackName}"}, "DocumentType": "Command",
                 "Content": {"schemaVersion": "2.2",
                   "parameters": {"classification": {"type": "String", "default": ""}},
                   "mainSteps": [{"action": "aws:softwareInventory", "name": "inventory",
                     "inputs": {"applications": "Enabled"}}]}}},
               "Registration": {"Type": "AWS::SSM::Association", "Properties": {
                 "Name": {"Ref": "Inventory"}, "AssociationName": {"Fn::Sub": "${AWS::StackName}-inventory"},
                 "ScheduleExpression": "rate(12 hours)", "Parameters": {"classification": [{"Ref": "AWS::Region"}]},
                 "Targets": [{"Fn::If": ["UseInventoryTag",
                   {"Key": "tag:InventoryTarget", "Values": [{"Ref": "AWS::StackName"}]},
                   {"Key": "tag:aws:cloudformation:stack-name", "Values": [{"Ref": "AWS::StackName"}]}]}]}}},
             "Outputs": {"AssociationRef": {"Value": {"Ref": "Registration"}},
               "AssociationAttribute": {"Value": {"Fn::GetAtt": ["Registration", "AssociationId"]}},
               "DocumentName": {"Value": {"Ref": "Inventory"}}}}""");
    private final ObjectNode resources = template.withObject("/Resources");
    private final ObjectNode properties = resources.withObject("/Registration/Properties");

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void stackCreatesRealAssociationFromDocumentReferenceAndDeletesBackingState(String region) {
        stack.in(Region.of(region));
        String id = create();
        assertTrue(id.matches("[0-9a-f-]{36}"), "Ref must identify a real SSM association: " + id);
        assertEquals(id, stack.output("AssociationAttribute"));
        assertEquals(id, stack.resources(stack.name()).get("Registration"));
        String document = stack.output("DocumentName");
        AssociationDescription association = describe(id);
        assertEquals(document, association.name());
        assertEquals(stack.name() + "-inventory", association.associationName());
        assertEquals("$DEFAULT", association.documentVersion());
        assertEquals("rate(12 hours)", association.scheduleExpression());
        assertEquals(Map.of("classification", List.of(region)), association.parameters());
        assertEquals(List.of(inventoryTarget()), association.targets());
        assertEquals("Pending", association.status().nameAsString());
        assertNull(association.lastExecutionDate());
        stack.delete();
        assertMissingAssociation(id);
        assertMissingDocument(document);
    }

    @Test
    void documentReplacementRollsBackTheAssociationReferenceAndCanBeRetried() {
        String id = create();
        String original = stack.output("DocumentName");
        String replacement = original + "-next";
        String collision = "/" + stack.name();
        ssm().putParameter(request -> request.name(collision).type("String").value("foreign"));
        resources.withObject("/Inventory/Properties").put("Name", replacement);
        resources.set("Blocked", MAPPER.readTree("""
                {"Type": "AWS::SSM::Parameter", "DependsOn": "Registration", "Properties": {
                  "Name": "%s", "Type": "String", "Value": "replace"}}""".formatted(collision)));
        CfnStackWaits.updateStackUnvalidated(stack.client(CloudFormationClient.builder()), stack.name(),
                template.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(id, stack.output("AssociationRef"));
        assertEquals(original, describe(id).name());
        assertMissingDocument(replacement);
        assertEquals(original, ssm().getDocument(request -> request.name(original)).name());
        assertEquals("foreign", ssm().getParameter(request -> request.name(collision)).parameter().value());

        resources.remove("Blocked");
        update();
        assertEquals(id, stack.output("AssociationRef"));
        assertEquals(replacement, describe(id).name());
        assertMissingDocument(original);
        stack.delete();
        assertMissingAssociation(id);
        assertMissingDocument(replacement);
    }

    @Test
    void mutableConfigurationCanBeUpdatedAndRemovedWithoutReplacingTheAssociation() {
        String id = create();
        properties.put("AssociationName", stack.name() + "-changed").put("ScheduleExpression", "rate(6 hours)")
                .put("MaxErrors", "2").put("MaxConcurrency", "50%").put("ComplianceSeverity", "LOW");
        properties.putObject("Parameters").putArray("classification").add("changed");
        update();
        AssociationDescription changed = describe(id);
        assertEquals(id, stack.output("AssociationRef"));
        assertEquals(stack.name() + "-changed", changed.associationName());
        assertEquals("rate(6 hours)", changed.scheduleExpression());
        assertEquals(Map.of("classification", List.of("changed")), changed.parameters());
        assertEquals("2", changed.maxErrors());
        assertEquals("50%", changed.maxConcurrency());
        assertEquals("LOW", changed.complianceSeverityAsString());

        for (String property : List.of("AssociationName", "ScheduleExpression", "Parameters", "MaxErrors",
                "MaxConcurrency", "ComplianceSeverity")) {
            properties.set(property, MAPPER.readTree("""
                    {"Fn::If": ["OmitOptional", "unused", {"Ref": "AWS::NoValue"}]}"""));
        }
        update();
        AssociationDescription cleared = describe(id);
        assertEquals(id, stack.output("AssociationRef"));
        assertNull(cleared.associationName());
        assertNull(cleared.scheduleExpression());
        assertTrue(cleared.parameters().isEmpty());
        assertNull(cleared.maxErrors());
        assertNull(cleared.maxConcurrency());
        assertNull(cleared.complianceSeverity());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changingLegacyInstanceIdReplacesOnlyTheOwnedAssociation(boolean retain) {
        properties.remove(List.of("Targets", "AssociationName", "ScheduleExpression", "Parameters"));
        properties.put("InstanceId", "i-0123456789abcdef0");
        resources.withObject("/Inventory/Properties").set("Content", MAPPER.readTree("""
                {"schemaVersion": "1.2", "runtimeConfig": {"aws:runShellScript": {
                  "properties": {"runCommand": ["printf configured"]}}}}"""));
        if (retain) {
            resources.withObject("/Registration").put("UpdateReplacePolicy", "Retain");
        }
        String original = create();
        properties.put("InstanceId", "i-0123456789abcdef1");
        update();
        String replacement = stack.output("AssociationRef");
        assertNotEquals(original, replacement);
        assertEquals("i-0123456789abcdef1", describe(replacement).instanceId());
        if (retain) {
            assertEquals("i-0123456789abcdef0", describe(original).instanceId());
            ssm().deleteAssociation(request -> request.associationId(original));
        } else {
            assertMissingAssociation(original);
        }
        stack.delete();
        assertMissingAssociation(replacement);
    }

    @Test
    void anUnmanagedAssociationIsNotAdoptedOrDeletedAfterCreateFails() {
        String document = stack.name() + "-external";
        ssm().createDocument(request -> request.name(document).documentType("Command")
                .content("{\"schemaVersion\":\"2.2\",\"mainSteps\":[]}"));
        String id = ssm().createAssociation(request -> request.name(document).targets(inventoryTarget()))
                .associationDescription().associationId();
        resources.remove("Inventory");
        properties.put("Name", document).remove("Parameters");
        template.withObject("/Outputs").remove("DocumentName");
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertEquals(document, describe(id).name());
        stack.delete();
        assertEquals(document, describe(id).name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-name", "missing-targets", "invalid-version", "execution-wait", "output-location"})
    void invalidOrUnsupportedConfigurationDoesNotLeaveAnAssociation(String invalid) {
        switch (invalid) {
            case "missing-name" -> properties.remove("Name");
            case "missing-targets" -> properties.remove("Targets");
            case "invalid-version" -> properties.put("DocumentVersion", "999");
            case "execution-wait" -> properties.put("WaitForSuccessTimeoutSeconds", 15);
            case "output-location" -> properties.putObject("OutputLocation").putObject("S3Location")
                    .put("OutputS3BucketName", "inventory-output");
            default -> throw new IllegalArgumentException(invalid);
        }
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertEquals(List.of(), ssm().listAssociations().associations());
    }

    @Test
    void disabledConditionCreatesNeitherTheDocumentNorAssociation() {
        template.withObject("/Conditions").putObject("CollectInventory").putArray("Fn::Equals")
                .add("disabled").add("enabled");
        resources.withObject("/Inventory").put("Condition", "CollectInventory");
        resources.withObject("/Registration").put("Condition", "CollectInventory");
        template.remove("Outputs");
        stack.create(template.toString());
        assertEquals(Map.of(), stack.resources(stack.name()));
        assertMissingDocument("inventory-" + stack.name());
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }

    /** Creates the stack and returns its association's ID. */
    private String create() {
        stack.create(template.toString());
        return stack.output("AssociationRef");
    }

    private void update() {
        stack.update(template.toString(), "UPDATE_COMPLETE");
    }

    private Target inventoryTarget() {
        return Target.builder().key("tag:InventoryTarget").values(stack.name()).build();
    }

    private AssociationDescription describe(String id) {
        return ssm().describeAssociation(request -> request.associationId(id)).associationDescription();
    }

    private void assertMissingAssociation(String id) {
        AwsSdkErrors.assertAwsError("AssociationDoesNotExist", 400, () -> describe(id));
    }

    private void assertMissingDocument(String name) {
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, () -> ssm().getDocument(request -> request.name(name)));
    }
}
