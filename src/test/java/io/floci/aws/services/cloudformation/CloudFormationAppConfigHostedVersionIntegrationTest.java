package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetHostedConfigurationVersionResponse;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;
import software.amazon.awssdk.services.appconfig.model.ResourceNotFoundException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code AWS::AppConfig::HostedConfigurationVersion} as a stack makes, replaces, retains and rolls it back: its
 * number is its physical ID in every view, its label and {@code LatestVersionNumber} are checked as AppConfig checks
 * them, and what a refused or undone operation leaves is what was there.
 */
@QuarkusTest
@Timeout(120)
class CloudFormationAppConfigHostedVersionIntegrationTest {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final AppConfigClient appconfig = account.client(AppConfigClient.builder());
    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final Map<String, String> stackIds = new LinkedHashMap<>();
    private String application;
    private String profile;
    private String independent;
    private int changes;

    @BeforeEach
    void createParents() {
        application = appconfig.createApplication(request -> request.name("hosted")).id();
        profile = newProfile("primary");
        independent = newProfile("independent");
    }

    private String newProfile(String name) {
        return appconfig.createConfigurationProfile(request -> request.applicationId(application)
                .name(name).locationUri("hosted").type("AWS.Freeform")).id();
    }

    @Test
    void independentProfilesHaveNumericPublicIdsAndStringReferences() {
        String first = create(template(profile, null, null, "first"));
        String second = create(template(independent, null, null, "second"));
        assertNotEquals(profile, independent);
        assertVersion(first, profile, 1, null, "first");
        assertVersion(second, independent, 1, null, "second");
        assertEquals("1", physicalId(first));
        assertEquals("1", physicalId(second));
    }

    @ParameterizedTest
    @ValueSource(strings = {"release-a", "123x"})
    void labelsRoundTripThroughTheCloudFormationProvider(String label) {
        String stack = create(template(profile, label, 0, "labelled"));
        assertVersion(stack, profile, 1, label, "labelled");
        assertEquals(List.of(), versions(independent));
    }

    @Test
    void numericParameterAndNoValueResolveBeforeProviderAdmission() {
        ObjectNode template = template(profile, null, null, "parameter");
        template.putObject("Parameters").putObject("Latest").put("Type", "Number").put("Default", 0);
        properties(template).putObject("LatestVersionNumber").put("Ref", "Latest");
        properties(template).putObject("VersionLabel").put("Ref", "AWS::NoValue");
        assertVersion(create(template), profile, 1, null, "parameter");
    }

    @Test
    void lockingTokenUsesRemainingMaximumWhileAllocationKeepsDeletedGaps() {
        directCreate(profile, null, "first");
        directCreate(profile, null, "deleted");
        assertEquals(204, appconfig.deleteHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).versionNumber(2)).sdkHttpResponse().statusCode());
        assertAbsentVersion(profile, 2);
        String stack = create(template(profile, "after-gap", 1, "third"));
        assertVersion(stack, profile, 3, "after-gap", "third");
        assertEquals(List.of(1, 3), versions(profile));
    }

    @ParameterizedTest
    @ValueSource(strings = {"VersionLabel", "LatestVersionNumber"})
    void eitherPropertyAloneProducesAReplacementPreviewAndNewVersion(String property) {
        ObjectNode template = template(profile, null, null, "same-content");
        String stack = create(template);
        boolean label = property.equals("VersionLabel");
        properties(template).set(property, JSON.valueToTree(label ? "replacement" : 1));
        List<String> beforePreview = snapshot();
        String change = preview(stack, template);
        assertEquals(beforePreview, snapshot());
        execute(stack, change, "UPDATE_COMPLETE");
        assertVersion(stack, profile, 2, label ? "replacement" : null, "same-content");
        assertEquals("2", physicalId(stack));
        assertAbsentVersion(profile, 1);
        assertEquals(List.of(2), versions(profile));
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "stale"})
    void refusedCreatesLeaveTheWholeExistingHierarchyUnchanged(String kind) {
        String original = create(template(profile, "existing", 0, "original"));
        assertVersion(original, profile, 1, "existing", "original");
        directCreate(independent, "independent", "independent");
        List<String> before = snapshot();
        create(template(profile, kind.equals("duplicate") ? "existing" : "candidate",
                kind.equals("stale") ? 0 : 1, "refused"), "ROLLBACK_COMPLETE");
        assertEquals(before, snapshot());
        assertVersion(original, profile, 1, "existing", "original");
        assertEquals(2, directCreate(profile, "after-refusal", "after-refusal"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "stale"})
    void refusedReplacementsPreserveTheOriginalVersionOutputsAndOtherProfile(String kind) {
        ObjectNode template = template(profile, null, null, "original");
        String stack = create(template);
        directCreate(profile, "occupied", "occupied");
        directCreate(independent, "independent", "independent");
        List<String> before = snapshot();
        setText(template, "refused");
        if (kind.equals("duplicate")) {
            properties(template).put("VersionLabel", "occupied");
        } else {
            properties(template).put("LatestVersionNumber", 1);
        }
        execute(stack, preview(stack, template), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, snapshot());
        assertEquals("1", physicalId(stack));
        assertVersion(stack, profile, 1, null, "original");
        assertEquals(3, directCreate(profile, "after-refusal", "after-refusal"));
    }

    @Test
    void laterFailureRollsBackTheReplacementAndReleasesItsLabelWithoutReusingItsNumber() {
        String stack = rolledBackReplacement("rollback-label");
        assertEquals("1", physicalId(stack));
        assertEquals(3, directCreate(profile, "rollback-label", "after-rollback"));
        assertEquals("rollback-label", getVersion(profile, 3).versionLabel());
    }

    @Test
    void failedReplacementRestoresTheNumericIdAndWholeHostedState() {
        String stack = rolledBackReplacement(null);
        assertEquals(List.of("1", "1", "1"), responseIds(stack, "Config"));
    }

    /** A replacement that a resource after it takes back: the first version and the outputs are as they were. */
    private String rolledBackReplacement(String label) {
        ObjectNode template = template(profile, null, null, "original");
        String stack = create(template);
        List<String> before = snapshot();
        setText(template, "replacement");
        if (label != null) {
            properties(template).put("VersionLabel", label);
        }
        ((ObjectNode) template.path("Resources")).set("Invalid", JSON.valueToTree(Map.of(
                "Type", "AWS::AppConfig::HostedConfigurationVersion", "DependsOn", "Config",
                "Properties", Map.of("ApplicationId", application, "ConfigurationProfileId", profile,
                        "Content", "missing required content type"))));
        execute(stack, preview(stack, template), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, snapshot());
        assertVersion(stack, profile, 1, null, "original");
        assertAbsentVersion(profile, 2);
        return stack;
    }

    @Test
    void retainedVersionsSurviveReplacementAndStackDeletion() {
        String stack = retainedReplacement();
        assertVersion(stack, profile, 2, "second", "second");
        List<String> before = snapshot();
        deleteStack(stack);
        assertEquals(before, snapshot());
        assertEquals("first", getVersion(profile, 1).versionLabel());
        assertEquals(content("first"), getVersion(profile, 1).content().asUtf8String());
    }

    @Test
    void retentionPreservesBothVersionsWhilePublicIdsRemainNumeric() {
        String stack = retainedReplacement();
        assertEquals(List.of("2", "2", "2"), responseIds(stack, "Config"));
        deleteStack(stack);
        assertEquals(List.of(1, 2), versions(profile));
    }

    private String retainedReplacement() {
        ObjectNode template = template(profile, "first", 0, "first");
        ((ObjectNode) template.path("Resources").path("Config"))
                .put("DeletionPolicy", "Retain").put("UpdateReplacePolicy", "Retain");
        String stack = create(template);
        setText(template, "second");
        properties(template).put("VersionLabel", "second").put("LatestVersionNumber", 1);
        execute(stack, preview(stack, template), "UPDATE_COMPLETE");
        return stack;
    }

    @Test
    void outputsOnlyUpdateResolvesStringReferencesWithoutAnotherAllocation() {
        ObjectNode template = template(profile, "stable", 0, "unchanged");
        assertAnotherOutputLeavesTheVersion(create(template), template, "1");
    }

    @Test
    void literalEmptyLabelCreatesAnUnlabeledHostedVersion() {
        String stack = create(template(profile, "", 0, "empty-label"));
        assertVersion(stack, profile, 1, null, "empty-label");
        assertNull(summaries(profile).getFirst().versionLabel());
        assertEquals("", properties((ObjectNode) JSON.readTree(cfn.getTemplate(request -> request.stackName(stack))
                .templateBody())).path("VersionLabel").asString());
    }

    @Test
    void emptyLabelPropertyReplacesAnUnlabeledVersionAndThenRemainsStable() {
        ObjectNode template = template(profile, null, null, "same-unlabeled-content");
        String stack = create(template);
        properties(template).put("VersionLabel", "");
        List<String> beforePreview = snapshot();
        String change = preview(stack, template);
        assertEquals(beforePreview, snapshot());
        execute(stack, change, "UPDATE_COMPLETE");
        assertVersion(stack, profile, 2, null, "same-unlabeled-content");
        assertAbsentVersion(profile, 1);
        assertAnotherOutputLeavesTheVersion(stack, template, "2");
    }

    private void assertAnotherOutputLeavesTheVersion(String stack, ObjectNode template, String number) {
        List<String> before = snapshot();
        ((ObjectNode) template.path("Outputs")).putObject("Again").putObject("Value").put("Ref", "Config");
        execute(stack, createChangeSet(stack, template), "UPDATE_COMPLETE");
        assertEquals(before, snapshot());
        assertEquals(number, physicalId(stack));
        assertEquals(number, outputs(stack).get("Again"));
        assertEquals(List.of(Integer.valueOf(number)), versions(profile));
    }

    @Test
    void allResourceViewsExposeNumericIdsWithoutChangingReferencesOrState() {
        String stack = create(template(profile, "release-a", 0, "first"));
        List<String> before = snapshot();
        assertEquals(List.of("1", "1", "1"), responseIds(stack, "Config"));
        assertEquals(before, snapshot());
        assertVersion(stack, profile, 1, "release-a", "first");
    }

    @Test
    void createEventsProjectOnlyTheHostedResourceAndKeepStackIds() {
        String stack = create(template(profile, null, null, "first"));
        List<String> before = snapshot();
        assertEquals(List.of("1"), eventIds(stack, "Config"));
        assertEquals(List.of(stackIds.get(stack)), eventIds(stack, stack));
        assertEquals(before, snapshot());
    }

    @Test
    void replacementPreviewProjectsTheOldIdWithoutMutatingHostedState() {
        ObjectNode template = template(profile, null, null, "first");
        String stack = create(template);
        setText(template, "replacement");
        List<String> before = snapshot();
        String change = preview(stack, template);
        assertEquals(List.of("1"), cfn.describeChangeSet(request -> request.stackName(stack).changeSetName(change))
                .changes().stream().filter(value -> "Config".equals(value.resourceChange().logicalResourceId()))
                .map(value -> value.resourceChange().physicalResourceId()).toList());
        assertEquals(before, snapshot());
    }

    @Test
    void replacementAndDeletionKeepDistinctInternalOwnershipAcrossProfiles() {
        ObjectNode template = template(profile, null, null, "first");
        String stack = create(template);
        String other = create(template(independent, "independent", 0, "independent"));
        List<String> before = snapshot(independent);
        setText(template, "replacement");
        execute(stack, preview(stack, template), "UPDATE_COMPLETE");
        assertEquals(List.of("2", "2", "2"), responseIds(stack, "Config"));
        assertVersion(stack, profile, 2, null, "replacement");
        assertAbsentVersion(profile, 1);
        deleteStack(stack);
        assertEquals(List.of(), versions(profile));
        assertEquals(before, snapshot(independent));
        assertVersion(other, independent, 1, "independent", "independent");
        assertEquals(List.of("1", "2"), eventIds(stack, "Config"));
    }

    @Test
    void independentProfilesSharePublicVersionOneAndDeleteIndependently() {
        String first = create(template(profile, null, null, "first"));
        String second = create(template(independent, null, null, "second"));
        assertEquals(List.of("1", "1"), List.of(physicalId(first), physicalId(second)));
        List<String> before = snapshot(independent);
        deleteStack(first);
        assertEquals(List.of(), versions(profile));
        assertEquals(before, snapshot(independent));
        assertVersion(second, independent, 1, null, "second");
    }

    @Test
    void ordinaryApplicationResourceIdsKeepTheirDefaultRepresentation() {
        String stack = create(JSON.valueToTree(Map.of("Resources", Map.of("Application", Map.of(
                "Type", "AWS::AppConfig::Application", "Properties", Map.of("Name", "ordinary"))),
                "Outputs", Map.of("Application", Map.of("Value", Map.of("Ref", "Application"))))));
        String id = outputs(stack).get("Application");
        List<String> before = snapshot();
        assertEquals("ordinary", appconfig.getApplication(request -> request.applicationId(id)).name());
        assertEquals(List.of(id, id, id), responseIds(stack, "Application"));
        assertEquals(before, snapshot());
        deleteStack(stack);
        assertEquals(404, assertThrows(ResourceNotFoundException.class,
                () -> appconfig.getApplication(request -> request.applicationId(id))).statusCode());
    }

    private ObjectNode template(String selected, String label, Integer latest, String text) {
        ObjectNode value = JSON.valueToTree(Map.of("Resources", Map.of("Config", Map.of(
                "Type", "AWS::AppConfig::HostedConfigurationVersion", "Properties", Map.of(
                        "ApplicationId", application, "ConfigurationProfileId", selected,
                        "ContentType", "text/plain"))),
                "Outputs", Map.of("RefVersion", Map.of("Value", Map.of("Ref", "Config")),
                        "AttributeVersion", Map.of("Value", Map.of("Fn::GetAtt", List.of("Config", "VersionNumber"))),
                        "SubVersion", Map.of("Value", Map.of("Fn::Sub", "v-${Config}")))));
        setText(value, text);
        if (label != null) {
            properties(value).put("VersionLabel", label);
        }
        if (latest != null) {
            properties(value).put("LatestVersionNumber", latest);
        }
        return value;
    }

    private static ObjectNode properties(ObjectNode template) {
        return (ObjectNode) template.path("Resources").path("Config").path("Properties");
    }

    private static void setText(ObjectNode template, String text) {
        properties(template).put("Content", content(text)).put("Description", text);
    }

    private static String content(String text) {
        return "café λ " + text;
    }

    private String create(ObjectNode template) {
        return create(template, "CREATE_COMPLETE");
    }

    private String create(ObjectNode template, String expected) {
        String name = "hosted-" + stackIds.size();
        stackIds.put(name, CfnStackWaits.createStack(cfn, name, template.toString(), expected).stackId());
        return name;
    }

    private void deleteStack(String name) {
        CfnStackWaits.deleteStack(cfn, stackIds.get(name));
    }

    private String createChangeSet(String stack, ObjectNode template) {
        String name = "change-" + (++changes);
        CfnStackTestSupport.createUpdateChangeSet(cfn, stack, name, template.toString());
        assertEquals("CREATE_COMPLETE", cfn.describeChangeSet(request ->
                request.stackName(stack).changeSetName(name)).statusAsString());
        return name;
    }

    /** A change set that says it replaces the version. */
    private String preview(String stack, ObjectNode template) {
        String name = createChangeSet(stack, template);
        assertEquals(List.of("True"), CfnStackTestSupport.replacement(cfn, stack, name, "Config"));
        return name;
    }

    private void execute(String stack, String change, String expected) {
        cfn.executeChangeSet(request -> request.stackName(stack).changeSetName(change));
        CfnStackWaits.awaitStatus(cfn, stack, expected);
    }

    private Map<String, String> outputs(String stack) {
        return cfn.describeStacks(request -> request.stackName(stack)).stacks().getFirst().outputs().stream()
                .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private String physicalId(String stack) {
        return CfnStackTestSupport.physicalId(cfn, stack, "Config");
    }

    /** The physical ID as DescribeStackResources, ListStackResources and DescribeStackResource show it. */
    private List<String> responseIds(String stack, String logicalId) {
        return List.of(cfn.describeStackResources(request -> request.stackName(stack)).stackResources().stream()
                        .filter(value -> logicalId.equals(value.logicalResourceId()))
                        .map(StackResource::physicalResourceId).findFirst().orElseThrow(),
                cfn.listStackResources(request -> request.stackName(stack)).stackResourceSummaries().stream()
                        .filter(value -> logicalId.equals(value.logicalResourceId()))
                        .map(value -> value.physicalResourceId()).findFirst().orElseThrow(),
                CfnStackTestSupport.physicalId(cfn, stack, logicalId));
    }

    /** The physical IDs the events of the resource name, or those of the stack itself for the stack's name. */
    private List<String> eventIds(String stack, String logicalId) {
        return cfn.describeStackEvents(request -> request.stackName(stackIds.get(stack))).stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())).map(StackEvent::physicalResourceId)
                .filter(value -> value != null && !value.isEmpty()).distinct().sorted().toList();
    }

    private void assertVersion(String stack, String selected, int number, String label, String text) {
        GetHostedConfigurationVersionResponse version = getVersion(selected, number);
        assertEquals(Map.of("RefVersion", "" + number, "AttributeVersion", "" + number, "SubVersion", "v-" + number),
                outputs(stack));
        assertEquals(List.of(application, selected, number, text, "text/plain", content(text)),
                List.of(version.applicationId(), version.configurationProfileId(), version.versionNumber(),
                        version.description(), version.contentType(), version.content().asUtf8String()));
        assertEquals(label, version.versionLabel());
    }

    private int directCreate(String selected, String label, String text) {
        return appconfig.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).content(SdkBytes.fromUtf8String(content(text)))
                .contentType("text/plain").description(text).versionLabel(label)).versionNumber();
    }

    private GetHostedConfigurationVersionResponse getVersion(String selected, int version) {
        return appconfig.getHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).versionNumber(version));
    }

    private void assertAbsentVersion(String selected, int number) {
        assertEquals(404, assertThrows(ResourceNotFoundException.class,
                () -> getVersion(selected, number)).statusCode());
    }

    private List<HostedConfigurationVersionSummary> summaries(String selected) {
        return appconfig.listHostedConfigurationVersions(request ->
                request.applicationId(application).configurationProfileId(selected)).items();
    }

    private List<Integer> versions(String selected) {
        return summaries(selected).stream().map(HostedConfigurationVersionSummary::versionNumber).sorted().toList();
    }

    /** Everything AppConfig shows of the application, its profiles and their versions. */
    private List<String> snapshot() {
        List<String> state = new ArrayList<>(snapshot(profile));
        state.addAll(snapshot(independent));
        state.add(appconfig.getApplication(request -> request.applicationId(application)).toString());
        state.add(appconfig.listConfigurationProfiles(request -> request.applicationId(application)).toString());
        return state;
    }

    private List<String> snapshot(String selected) {
        List<String> state = new ArrayList<>();
        state.add(appconfig.getConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(selected)).toString());
        for (HostedConfigurationVersionSummary summary : summaries(selected)) {
            GetHostedConfigurationVersionResponse version = getVersion(selected, summary.versionNumber());
            state.add(summary + " " + version + " " + version.content().asUtf8String());
        }
        return state;
    }
}
