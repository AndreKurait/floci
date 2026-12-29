package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetPatchBaselineResponse;
import software.amazon.awssdk.services.ssm.model.PatchBaselineIdentity;
import software.amazon.awssdk.services.ssm.model.PatchOrchestratorFilter;
import software.amazon.awssdk.services.ssm.model.Tag;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSsmPatchBaselineSdkIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-baseline", TestAccounts.randomId());
    /** The name of the stack's baseline and of its patch group. */
    private final String name = stack.name();
    private final ObjectNode template = (ObjectNode) MAPPER.readTree("""
            {"Resources": {"Baseline": {"Type": "AWS::SSM::PatchBaseline", "Properties": {
               "Name": {"Ref": "AWS::StackName"}, "OperatingSystem": "AMAZON_LINUX_2",
               "Description": {"Fn::Sub": "Policy in ${AWS::Region}"},
               "ApprovalRules": {"PatchRules": [{"ApproveAfterDays": 0,
                 "PatchFilterGroup": {"PatchFilters": [{"Key": "CLASSIFICATION", "Values": ["Security"]}]}}]},
               "GlobalFilters": {"PatchFilters": [{"Key": "PRODUCT", "Values": ["*"]}]},
               "ApprovedPatches": ["kernel*"], "ApprovedPatchesComplianceLevel": "HIGH",
               "ApprovedPatchesEnableNonSecurity": true,
               "RejectedPatches": ["old-package*"], "RejectedPatchesAction": "BLOCK",
               "AvailableSecurityUpdatesComplianceStatus": "NON_COMPLIANT",
               "Sources": [{"Name": "example-repository", "Products": ["*"],
                 "Configuration": "[example]\\nname=Example\\nbaseurl=file:///repo\\nenabled=1\\n"}],
               "PatchGroups": [{"Ref": "AWS::StackName"}], "DefaultBaseline": true,
               "Tags": [{"Key": "purpose", "Value": "cloudformation"}]}}},
             "Outputs": {"BaselineRef": {"Value": {"Ref": "Baseline"}},
               "BaselineId": {"Value": {"Fn::GetAtt": ["Baseline", "Id"]}}}}""");
    private final ObjectNode properties = template.withObject("/Resources/Baseline/Properties");

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void stackOwnsTheBaselineReturnedByRefAndIdAndDeletesItsBindings(String region) {
        stack.in(Region.of(region));
        String previousDefault = defaultBaseline();
        String id = create();
        assertTrue(id.matches("pb-[0-9a-f]{17}"),
                "Ref must name a real SSM patch baseline, not a CloudFormation stub: " + id);
        assertEquals(id, stack.output("BaselineId"));
        assertEquals(id, stack.resources(name).get("Baseline"));
        GetPatchBaselineResponse baseline = baseline(id);
        assertEquals(name, baseline.name());
        assertEquals("AMAZON_LINUX_2", baseline.operatingSystemAsString());
        assertEquals("Policy in " + region, baseline.description());
        assertEquals(List.of("kernel*"), baseline.approvedPatches());
        assertEquals("BLOCK", baseline.rejectedPatchesActionAsString());
        assertEquals(List.of("old-package*"), baseline.rejectedPatches());
        assertEquals("HIGH", baseline.approvedPatchesComplianceLevelAsString());
        assertTrue(baseline.approvedPatchesEnableNonSecurity());
        assertEquals("example-repository", baseline.sources().getFirst().name());
        assertEquals(0, baseline.approvalRules().patchRules().getFirst().approveAfterDays());
        assertEquals(List.of(name), baseline.patchGroups());
        assertEquals(id, baselineOf(name));
        assertEquals(id, defaultBaseline());
        assertTags(id, "purpose", "cloudformation");
        stack.delete();
        assertMissing(id);
        assertEquals(previousDefault, baselineOf(name));
        assertEquals(previousDefault, defaultBaseline());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void updatesReplaceOptionalPolicyAndOwnedTagsWithoutReplacingTheBaseline(String region) {
        stack.in(Region.of(region));
        String id = create();
        GetPatchBaselineResponse initial = baseline(id);
        ssm().addTagsToResource(request -> request.resourceType("PatchBaseline").resourceId(id)
                .tags(Tag.builder().key("outside").value("keep").build()));
        ssm().registerPatchBaselineForPatchGroup(request -> request.baselineId(id).patchGroup(name + "-outside"));
        properties.remove(List.of("Description", "ApprovalRules", "GlobalFilters", "Sources",
                "ApprovedPatchesComplianceLevel", "ApprovedPatchesEnableNonSecurity",
                "RejectedPatches", "RejectedPatchesAction", "AvailableSecurityUpdatesComplianceStatus", "Tags"));
        properties.put("Name", name + "-renamed").put("DefaultBaseline", false);
        properties.putArray("ApprovedPatches").add("new-package*");
        properties.putArray("PatchGroups").add(name + "-next");
        assertEquals("False", stack.preview(template.toString(), "Baseline").replacementAsString());
        update("UPDATE_COMPLETE");
        assertEquals(id, stack.output("BaselineRef"));
        GetPatchBaselineResponse updated = baseline(id);
        assertEquals(name + "-renamed", updated.name());
        assertEquals(initial.createdDate(), updated.createdDate());
        assertNull(updated.description());
        assertNull(updated.approvalRules());
        assertNull(updated.globalFilters());
        assertTrue(updated.sources().isEmpty());
        assertTrue(updated.rejectedPatches().isEmpty());
        assertEquals("ALLOW_AS_DEPENDENCY", updated.rejectedPatchesActionAsString());
        assertEquals("UNSPECIFIED", updated.approvedPatchesComplianceLevelAsString());
        assertEquals(false, updated.approvedPatchesEnableNonSecurity());
        assertEquals(List.of("new-package*"), updated.approvedPatches());
        assertEquals(List.of(name + "-next"), updated.patchGroups());
        assertTags(id, "outside", "keep");
        assertEquals(id, defaultBaseline());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void conflictingGroupRollsBackThePartiallyAppliedUpdateAndAllowsRetry(String region) {
        stack.in(Region.of(region));
        properties.put("DefaultBaseline", false);
        String occupied = name + "-occupied";
        String other = createOutside();
        ssm().registerPatchBaselineForPatchGroup(request -> request.baselineId(other).patchGroup(occupied));
        String id = create();
        GetPatchBaselineResponse initial = baseline(id);
        properties.put("Description", "attempted");
        properties.putArray("PatchGroups").add(name + "-free").add(occupied);
        properties.putArray("Tags").addObject().put("Key", "purpose").put("Value", "attempted");
        update("UPDATE_ROLLBACK_COMPLETE");
        assertEquals(id, stack.output("BaselineRef"));
        GetPatchBaselineResponse restored = baseline(id);
        assertEquals(initial.description(), restored.description());
        assertEquals(initial.approvalRules(), restored.approvalRules());
        assertEquals(initial.sources(), restored.sources());
        assertEquals(initial.patchGroups(), restored.patchGroups());
        assertTags(id, "purpose", "cloudformation");
        assertEquals(other, baselineOf(occupied));
        ssm().deregisterPatchBaselineForPatchGroup(request -> request.baselineId(other).patchGroup(occupied));
        update("UPDATE_COMPLETE");
        assertEquals("attempted", baseline(id).description());
        assertEquals(Set.of(name + "-free", occupied), Set.copyOf(baseline(id).patchGroups()));
        assertTags(id, "purpose", "attempted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void operatingSystemReplacementHonorsRetention(boolean retain) {
        properties.put("DefaultBaseline", false);
        if (retain) {
            template.withObject("/Resources/Baseline").put("UpdateReplacePolicy", "Retain");
        }
        String original = create();
        properties.put("OperatingSystem", "AMAZON_LINUX_2023");
        assertEquals("True", stack.preview(template.toString(), "Baseline").replacementAsString());
        update("UPDATE_COMPLETE");
        String replacement = stack.output("BaselineRef");
        assertNotEquals(original, replacement);
        assertEquals("AMAZON_LINUX_2023", baseline(replacement).operatingSystemAsString());
        if (retain) {
            assertEquals(List.of(name), baseline(original).patchGroups());
        } else {
            assertMissing(original);
        }
        stack.delete();
        assertMissing(replacement);
    }

    @Test
    void laterFailureDeletesTheReplacementAndRestoresTheOriginalIdentity() {
        properties.put("DefaultBaseline", false);
        ssm().putParameter(request -> request.name(name).type("String").value("outside"));
        String original = create();
        properties.put("OperatingSystem", "AMAZON_LINUX_2023");
        template.withObject("/Resources").set("Blocked", MAPPER.readTree("""
                {"Type": "AWS::SSM::Parameter", "DependsOn": "Baseline", "Properties": {
                  "Name": "%s", "Type": "String", "Value": "attempted"}}""".formatted(name)));
        CfnStackWaits.updateStackUnvalidated(stack.client(CloudFormationClient.builder()), name, template.toString(),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(original, stack.output("BaselineRef"));
        assertEquals(original, stack.output("BaselineId"));
        assertEquals(List.of(original), baselineIds());
        assertEquals("AMAZON_LINUX_2", baseline(original).operatingSystemAsString());
        assertEquals("outside", ssm().getParameter(request -> request.name(name)).parameter().value());
    }

    @Test
    void defaultRegistrationDoesNotUndoAnOutsideSelectionWithoutAFalseToTrueTransition() {
        String other = createOutside();
        String id = create();
        ssm().registerDefaultPatchBaseline(request -> request.baselineId(other));
        properties.put("Description", "keep outside default");
        update("UPDATE_COMPLETE");
        assertEquals(other, defaultBaseline());
        properties.put("DefaultBaseline", false);
        update("UPDATE_COMPLETE");
        assertEquals(other, defaultBaseline());
        properties.put("DefaultBaseline", true);
        update("UPDATE_COMPLETE");
        assertEquals(id, defaultBaseline());
        properties.remove("DefaultBaseline");
        update("UPDATE_COMPLETE");
        assertEquals(id, defaultBaseline());
    }

    @Test
    void failedCreateRemovesItsBaselineAndPreservesTheExistingGroupOwner() {
        String other = createOutside();
        ssm().registerPatchBaselineForPatchGroup(request -> request.baselineId(other).patchGroup(name));
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertEquals(List.of(), baselineIds());
        assertEquals(other, baselineOf(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-name", "invalid-boolean"})
    void invalidPropertiesFailWithoutCreatingABaseline(String failure) {
        if (failure.equals("missing-name")) {
            properties.remove("Name");
        } else {
            properties.put("DefaultBaseline", "not-a-boolean");
        }
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertEquals(List.of(), baselineIds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedTagUpdatesCannotEraseThePreviousValue(boolean explicitNull) {
        String id = create();
        ObjectNode tag = properties.putArray("Tags").addObject().put("Key", "purpose");
        properties.put("Description", "attempted");
        if (explicitNull) {
            tag.putNull("Value");
            AwsServiceException refused = AwsSdkErrors.assertAwsError("ValidationError", 400,
                    () -> update("UPDATE_COMPLETE"));
            assertTrue(refused.awsErrorDetails().errorMessage().contains("'null' values are not allowed"));
            CfnStackWaits.awaitStatus(stack.client(CloudFormationClient.builder()), name, "CREATE_COMPLETE");
        } else {
            update("UPDATE_ROLLBACK_COMPLETE");
        }
        assertTags(id, "purpose", "cloudformation");
        assertEquals("Policy in us-east-1", baseline(id).description());
    }

    @Test
    void resolvesTypedParametersInRulesAndOmitsNoValue() {
        template.set("Parameters", MAPPER.readTree("""
                {"Days": {"Type": "Number", "Default": 3},
                 "Groups": {"Type": "CommaDelimitedList", "Default": "%1$s-one,%1$s-two"}}""".formatted(name)));
        ((ObjectNode) properties.at("/ApprovalRules/PatchRules/0")).putObject("ApproveAfterDays").put("Ref", "Days");
        properties.putObject("PatchGroups").put("Ref", "Groups");
        properties.put("DefaultBaseline", "TRUE").put("ApprovedPatchesEnableNonSecurity", "false");
        properties.putObject("Description").put("Ref", "AWS::NoValue");
        GetPatchBaselineResponse baseline = baseline(create());
        assertEquals(3, baseline.approvalRules().patchRules().getFirst().approveAfterDays());
        assertEquals(Set.of(name + "-one", name + "-two"), Set.copyOf(baseline.patchGroups()));
        assertEquals(false, baseline.approvedPatchesEnableNonSecurity());
        assertNull(baseline.description());
    }

    @Test
    void deletingAnAlreadyRemovedBaselineSucceeds() {
        String id = create();
        ssm().deregisterPatchBaselineForPatchGroup(request -> request.baselineId(id).patchGroup(name));
        ssm().deletePatchBaseline(request -> request.baselineId(id));
        stack.delete();
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }

    /** Creates the stack and returns its baseline's ID. */
    private String create() {
        stack.create(template.toString());
        return stack.output("BaselineRef");
    }

    private void update(String expected) {
        stack.update(template.toString(), expected);
    }

    private String createOutside() {
        return ssm().createPatchBaseline(request -> request.name("outside-" + name)
                .operatingSystem("AMAZON_LINUX_2")).baselineId();
    }

    private GetPatchBaselineResponse baseline(String id) {
        return ssm().getPatchBaseline(request -> request.baselineId(id));
    }

    private String defaultBaseline() {
        return ssm().getDefaultPatchBaseline(request -> request.operatingSystem("AMAZON_LINUX_2")).baselineId();
    }

    private String baselineOf(String group) {
        return ssm().getPatchBaselineForPatchGroup(request -> request.patchGroup(group)
                .operatingSystem("AMAZON_LINUX_2")).baselineId();
    }

    private List<String> baselineIds() {
        return ssm().describePatchBaselines(request -> request.filters(
                PatchOrchestratorFilter.builder().key("NAME_PREFIX").values(name).build()))
                .baselineIdentities().stream().map(PatchBaselineIdentity::baselineId).toList();
    }

    /** Asserts that the baseline has this tag alone, beside those of its stack. */
    private void assertTags(String id, String key, String value) {
        assertEquals(List.of(Tag.builder().key(key).value(value).build()),
                StackTags.others(ssm().listTagsForResource(request -> request.resourceType("PatchBaseline")
                        .resourceId(id)).tagList(), Tag::key));
    }

    private void assertMissing(String id) {
        AwsSdkErrors.assertAwsError("DoesNotExistException", 400, () -> baseline(id));
    }
}
