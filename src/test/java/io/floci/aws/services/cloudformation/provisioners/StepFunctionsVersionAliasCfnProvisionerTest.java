package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.SfnMockLoader;
import io.floci.aws.services.stepfunctions.StepFunctionsEventPublisher;
import io.floci.aws.services.stepfunctions.StepFunctionsKeyAuthorizer;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService.UpdateStateMachineRequest;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * {@code AWS::StepFunctions::StateMachineVersion} and {@code AWS::StepFunctions::StateMachineAlias} against a real
 * in-memory Step Functions service, so what a stack leaves behind is read back from the service.
 */
class StepFunctionsVersionAliasCfnProvisionerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEFINITION =
            "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String CHANGED_DEFINITION =
            "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sfn";
    private static final String STUB_ID = "Thing-1a2b3c4d";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private StepFunctionsService service;
    private StepFunctionsVersionCfnProvisioner versions;
    private StepFunctionsAliasCfnProvisioner aliases;
    private String machine;

    @BeforeEach
    void setUp() {
        service = new StepFunctionsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                null, mapper, mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class),
                mock(KmsService.class), mock(StepFunctionsKeyAuthorizer.class), Clock.systemUTC());
        versions = new StepFunctionsVersionCfnProvisioner(service);
        aliases = new StepFunctionsAliasCfnProvisioner(service);
        machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of())
                .getStateMachineArn();
    }

    private static StackResource version() {
        return ProvisionContexts.resource("AWS::StepFunctions::StateMachineVersion", null, Map.of());
    }

    private static StackResource alias() {
        return ProvisionContexts.resource("AWS::StepFunctions::StateMachineAlias", null, Map.of());
    }

    private static ProvisionContext create() {
        return ProvisionContexts.standalone(null, null);
    }

    private ObjectNode versionProps() {
        return mapper.createObjectNode().put("StateMachineArn", machine);
    }

    private ObjectNode aliasProps(String name, String description, String... versionArns) {
        ObjectNode props = mapper.createObjectNode();
        if (name != null) {
            props.put("Name", name);
        }
        if (description != null) {
            props.put("Description", description);
        }
        ArrayNode routing = props.putArray("RoutingConfiguration");
        for (String versionArn : versionArns) {
            routing.addObject().put("StateMachineVersionArn", versionArn).put("Weight", 100);
        }
        return props;
    }

    private StackResource publishedVersion() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        return v;
    }

    private StackResource madeAlias(JsonNode properties) {
        StackResource r = alias();
        aliases.provision(r, properties, create());
        return r;
    }

    private void machineDefinitionBecomes(String definition) {
        service.updateStateMachine(machine,
                new UpdateStateMachineRequest(definition, null, null, false, null, false, null, false, false, null));
    }

    @Test
    void aVersionIsPublishedAndItsArnIsTheRefAndTheArnAttribute() {
        StackResource r = version();

        versions.provision(r, versionProps().put("Description", "first"), create());

        assertTrue(r.getPhysicalId().startsWith(machine + ":"), r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Arn"));
        List<StateMachineVersion> published = service.listStateMachineVersions(machine);
        assertEquals(1, published.size());
        assertEquals(r.getPhysicalId(), published.getFirst().getStateMachineVersionArn());
        assertEquals("first", published.getFirst().getDescription());
    }

    /** INITIAL names the revision of a machine that was never updated, so a machine that was is another one. */
    @Test
    void theInitialRevisionIsPublishedUntilTheMachineIsUpdated() {
        ObjectNode props = versionProps().put("StateMachineRevisionId", "INITIAL");
        StackResource r = version();

        versions.provision(r, props, create());
        assertEquals(machine + ":1", r.getPhysicalId());
        machineDefinitionBecomes(CHANGED_DEFINITION);

        AwsRefusals.assertRefused("ConflictException", 409,
                "The state machine revision does not match revisionId INITIAL",
                () -> versions.provision(version(), props, create()));
        assertEquals(List.of(machine + ":1"), versionArns());
    }

    /** A stack may have stored the ID of the machine's first revision, which its version was then published for. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVersionPublishedForTheStoredIdOfTheFirstRevisionIsKeptWhenThatIsInitial(boolean committed) {
        ObjectNode before = versionProps().put("StateMachineRevisionId",
                service.describeStateMachine(machine).getRevisionId());
        StackResource r = version();
        versions.provision(r, before, create());
        String published = r.getPhysicalId();

        r = updated(versions, r, before, versionProps().put("StateMachineRevisionId", "INITIAL"));
        if (committed) {
            versions.completeUpdate(r);
        } else {
            versions.rollbackUpdate(r);
        }

        assertEquals(published, r.getPhysicalId());
        assertEquals(List.of(published), versionArns());
    }

    /** A change of the tags alone makes no revision, so neither it nor its rollback ends the initial one. */
    @Test
    void aMachinesRevisionStaysInitialThroughAChangeOfItsTagsAndItsRollback() {
        StepFunctionsCfnProvisioner machines = new StepFunctionsCfnProvisioner(service, null, mapper);
        ObjectNode before = mapper.createObjectNode().put("StateMachineName", "shipments").put("RoleArn", ROLE)
                .put("DefinitionString", DEFINITION);
        StackResource r = ProvisionContexts.resource("AWS::StepFunctions::StateMachine", null, Map.of());
        machines.provision(r, before, create());
        assertEquals("INITIAL", r.getAttributes().get("StateMachineRevisionId"));

        ObjectNode tagged = before.deepCopy();
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "orders");
        r = updated(machines, r, before, tagged);
        assertEquals("INITIAL", r.getAttributes().get("StateMachineRevisionId"));

        assertTrue(machines.rollbackUpdate(r));

        assertEquals("INITIAL", r.getAttributes().get("StateMachineRevisionId"));
        assertEquals(Map.of(), service.describeStateMachine(r.getPhysicalId()).getTags());
    }

    /** Every property is create-only, so a version stays the one it is until the template's properties change. */
    @Test
    void anUnchangedVersionIsKeptWhenItsMachineChanges() {
        StackResource r = publishedVersion();
        String published = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);

        r = updated(versions, r, versionProps(), versionProps());

        assertEquals(published, r.getPhysicalId());
        assertFalse(versions.hasReplacementUpdate(r));
        assertEquals(List.of(published), versionArns());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVersionOfAnotherRevisionReplacesTheOldOneAndTheCommitOrTheRollbackDeletesOne(boolean committed) {
        StackResource r = publishedVersion();
        String old = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);

        r = updated(versions, r, versionProps(), versionProps().put("StateMachineRevisionId",
                service.describeStateMachine(machine).getRevisionId()));

        String replacement = r.getPhysicalId();
        assertEquals(machine + ":2", replacement);
        assertEquals(old, versions.updateCleanupPhysicalId(r));
        assertEquals(List.of(replacement, old), versionArns(), "the old version stays until the commit");

        if (committed) {
            versions.completeUpdate(r);
        } else {
            assertTrue(versions.rollbackUpdate(r));
        }

        assertEquals(committed ? replacement : old, r.getPhysicalId());
        assertEquals(List.of(r.getPhysicalId()), versionArns());
    }

    /** A replacement publishes a version, which takes the right a new one does. */
    @Test
    void aReplacementIsNotPublishedWithoutTheRightToCreateAVersion() {
        StackResource r = publishedVersion();
        String old = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        JsonNode changed = versionProps().put("StateMachineRevisionId",
                service.describeStateMachine(machine).getRevisionId());
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        doThrow(new AwsException("AccessDenied", "not allowed", 403)).when(work).requireCreate(any(), any(), any());

        AwsException refused = assertThrows(AwsException.class, () -> versions.provision(r, changed,
                ProvisionContexts.asking(work, ProvisionContexts.standalone(old, versionProps()))));

        assertEquals("AccessDenied", refused.getErrorCode(), refused.getMessage());
        assertEquals(old, r.getPhysicalId());
        assertEquals(List.of(old), versionArns());
    }

    private List<String> versionArns() {
        return service.listStateMachineVersions(machine).stream()
                .map(StateMachineVersion::getStateMachineVersionArn).toList();
    }

    /** {@code current} after an update through the dispatcher, which records what the update displaced. */
    private static StackResource updated(CfnResourceProvisioner owner, StackResource current, JsonNode before,
                                  JsonNode after) {
        return ProvisionContexts.provisionUpdate(owner, current, after,
                ProvisionContexts.standalone(current.getPhysicalId(), before));
    }

    @Test
    void anAliasRoutesToItsVersionAndItsArnIsTheRefAndTheArnAttribute() {
        StackResource v = publishedVersion();
        StackResource r = madeAlias(aliasProps("live", "first", v.getPhysicalId()));

        assertEquals(machine + ":live", r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Arn"));
        assertRouted(r.getPhysicalId(), "first", v.getPhysicalId());
    }

    @Test
    void anAliasWithNoNameIsNamedFromItsLogicalId() {
        StackResource v = publishedVersion();
        StackResource r = madeAlias(aliasProps(null, null, v.getPhysicalId()));

        assertTrue(r.getPhysicalId().startsWith(machine + ":my-stack-Thing-"), r.getPhysicalId());
    }

    @Test
    void aChangedDescriptionAndRoutingUpdateTheAliasInPlaceAndARollbackPutsThemBack() {
        StackResource v = publishedVersion();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        String next = service.publishStateMachineVersion(machine).getStateMachineVersionArn();
        ObjectNode before = aliasProps("live", "first", v.getPhysicalId());
        StackResource r = madeAlias(before);
        String arn = r.getPhysicalId();

        r = updated(aliases, r, before, aliasProps("live", "second", next));

        assertEquals(arn, r.getPhysicalId());
        assertFalse(aliases.hasReplacementUpdate(r));
        assertRouted(arn, "second", next);

        assertTrue(aliases.rollbackUpdate(r));

        assertRouted(arn, "first", v.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(StepFunctionsAliasCfnProvisioner.SNAPSHOT_ATTR));
    }

    /** {@code props} with the read-only Arn and a member that the schema of neither type declares. */
    private static ObjectNode withWhatTheSchemaRefuses(ObjectNode props) {
        props.put("Arn", "set").putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        return props;
    }

    @Test
    void whatTheSchemaRefusesAndAStackHasAlreadyDoesNotStopItsNextUpdate() {
        StackResource v = publishedVersion();
        String first = v.getPhysicalId();
        StackResource r = madeAlias(aliasProps("live", "first", first));
        String alias = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);

        v = updated(versions, v, withWhatTheSchemaRefuses(versionProps()), withWhatTheSchemaRefuses(versionProps())
                .put("StateMachineRevisionId", service.describeStateMachine(machine).getRevisionId()));
        String second = v.getPhysicalId();
        r = updated(aliases, r, withWhatTheSchemaRefuses(aliasProps("live", "first", first)),
                withWhatTheSchemaRefuses(aliasProps("live", "second", second)));

        assertEquals(machine + ":2", second);
        assertEquals(second, v.getAttributes().get("Arn"));
        assertEquals(alias, r.getAttributes().get("Arn"));
        assertRouted(alias, "second", second);
    }

    @Test
    void aStackGoesBackToATemplateWithWhatTheSchemaRefuses() {
        StackResource v = publishedVersion();
        String first = v.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        String second = service.publishStateMachineVersion(machine).getStateMachineVersionArn();
        StackResource r = madeAlias(aliasProps("live", "second", second));
        String alias = r.getPhysicalId();
        ObjectNode formerVersion = withWhatTheSchemaRefuses(versionProps());
        ObjectNode former = withWhatTheSchemaRefuses(aliasProps("live", "", first));
        ((ObjectNode) former.path("RoutingConfiguration").path(0)).put("Weight", "100");

        versions.provision(v, formerVersion, ProvisionContexts.goingBack(
                "AWS::StepFunctions::StateMachineVersion", first, versionProps(), formerVersion));
        aliases.provision(r, former, ProvisionContexts.goingBack(
                "AWS::StepFunctions::StateMachineAlias", alias, aliasProps("live", "second", second), former));

        assertEquals(first, v.getPhysicalId());
        assertEquals(alias, r.getPhysicalId());
        assertRouted(alias, null, first);
    }

    @Test
    void aTemplateThatAddsAMemberTheSchemaLacksIsRefused() {
        StackResource r = madeAlias(aliasProps("live", "first", publishedVersion().getPhysicalId()));
        String version = machine + ":1";

        StackResource refused = updated(aliases, r, aliasProps("live", "first", version),
                withWhatTheSchemaRefuses(aliasProps("live", "first", version)));

        assertTrue(refused.getStatusReason().contains("#: extraneous key [Tags] is not permitted"),
                refused.getStatusReason());
    }

    /** The schema allows no empty description, but a stack may have stored one. */
    @Test
    void anEmptyDescriptionAStackHasAlreadyDoesNotStopItsNextUpdate() {
        StackResource v = publishedVersion();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        String next = service.publishStateMachineVersion(machine).getStateMachineVersionArn();
        StackResource r = aliasWithAnEmptyDescription(v.getPhysicalId());
        String arn = r.getPhysicalId();

        r = updated(aliases, r, aliasProps("live", "", v.getPhysicalId()), aliasProps("live", "", next));

        assertRouted(arn, null, next);
        assertTrue(aliases.rollbackUpdate(r));
        assertRouted(arn, "", v.getPhysicalId());
        assertEmptyDescriptionRefused(() -> madeAlias(aliasProps("other", "", next)));
    }

    /** Each property of a version is create-only, so a new revision replaces it. */
    @Test
    void anEmptyDescriptionAStackHasAlreadyDoesNotStopANewVersion() {
        String first = service.publishStateMachineVersion(machine, null, "").getStateMachineVersionArn();
        StackResource v = ProvisionContexts.resource("AWS::StepFunctions::StateMachineVersion", first,
                Map.of("Arn", first));
        ObjectNode before = versionProps().put("Description", "");
        machineDefinitionBecomes(CHANGED_DEFINITION);

        v = updated(versions, v, before, before.deepCopy()
                .put("StateMachineRevisionId", service.describeStateMachine(machine).getRevisionId()));

        assertEquals(machine + ":2", v.getPhysicalId(), v.getStatusReason());
        assertEquals(first, versions.updateCleanupPhysicalId(v));
    }

    @Test
    void anEmptyDescriptionAStackHasAlreadyDoesNotStopAReplacementOfTheAlias() {
        String version = publishedVersion().getPhysicalId();
        StackResource r = aliasWithAnEmptyDescription(version);

        r = updated(aliases, r, aliasProps("live", "", version), aliasProps("staging", "", version));

        assertEquals(machine + ":staging", r.getPhysicalId(), r.getStatusReason());
        assertRouted(r.getPhysicalId(), null, version);
    }

    /** After an update that failed each property counts as changed, and its value tells whether it is. */
    @Test
    void anEmptyDescriptionAStackHasAlreadyDoesNotStopTheUpdateAfterOneThatFailed() {
        String first = publishedVersion().getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        String second = service.publishStateMachineVersion(machine).getStateMachineVersionArn();
        StackResource r = aliasWithAnEmptyDescription(first);
        ObjectNode before = aliasProps("live", "", first);
        ObjectNode after = aliasProps("live", "", second);

        aliases.provision(r, after, afterAFailedUpdate(r, before, after));

        assertRouted(r.getPhysicalId(), null, second);
        ObjectNode described = aliasProps("live", "first", first);
        assertEmptyDescriptionRefused(() -> aliases.provision(r, after, afterAFailedUpdate(r, described, after)));
    }

    @Test
    void aDescriptionThatAnUpdateEmptiesIsRefused() {
        StackResource v = publishedVersion();
        String version = v.getPhysicalId();
        StackResource r = madeAlias(aliasProps("live", "first", version));
        machineDefinitionBecomes(CHANGED_DEFINITION);
        ObjectNode next = versionProps().put("Description", "")
                .put("StateMachineRevisionId", service.describeStateMachine(machine).getRevisionId());

        for (ObjectNode before : List.of(versionProps(), versionProps().put("Description", "first"))) {
            assertEmptyDescriptionRefused(() -> versions.provision(v, next,
                    ProvisionContexts.changing(v.getResourceType(), version, before, next)));
        }
        for (String name : List.of("live", "staging")) {
            ObjectNode after = aliasProps(name, "", version);
            assertEmptyDescriptionRefused(() -> aliases.provision(r, after, ProvisionContexts.changing(
                    r.getResourceType(), r.getPhysicalId(), aliasProps("live", "first", version), after)));
        }

        assertEquals(List.of(version), versionArns());
        assertRouted(r.getPhysicalId(), "first", version);
    }

    private StackResource aliasWithAnEmptyDescription(String version) {
        String arn = service.createStateMachineAlias("live", "",
                List.of(new RoutingConfiguration(version, 100))).getStateMachineAliasArn();
        return ProvisionContexts.resource("AWS::StepFunctions::StateMachineAlias", arn, Map.of("Arn", arn));
    }

    private static ProvisionContext afterAFailedUpdate(StackResource r, JsonNode before, JsonNode after) {
        return ProvisionContexts.afterAFailedUpdate(new ProvisionContext(create().engine(), REGION, ACCOUNT, "my-stack",
                r.getPhysicalId(), event -> {}, before,
                PropertyChanges.between(r.getResourceType(), true, before, after).rewritingUnchanged()));
    }

    private static void assertEmptyDescriptionRefused(Executable provision) {
        AwsRefusals.assertRefused("InvalidRequest",
                "Model validation failed (#/Description: expected minLength: 1, actual: 0)", provision);
    }

    private void assertRouted(String alias, String description, String version) {
        StateMachineAlias stored = service.describeStateMachineAlias(alias);
        assertEquals(description, stored.getDescription());
        assertEquals(1, stored.getRoutingConfiguration().size());
        assertEquals(version, stored.getRoutingConfiguration().getFirst().getStateMachineVersionArn());
        assertEquals(100, stored.getRoutingConfiguration().getFirst().getWeight());
    }

    @Test
    void aChangedNameReplacesTheAliasAndTheCommitDeletesTheOldOne() {
        StackResource v = publishedVersion();
        ObjectNode before = aliasProps("live", null, v.getPhysicalId());
        StackResource r = madeAlias(before);
        String old = r.getPhysicalId();

        r = updated(aliases, r, before, aliasProps("staging", null, v.getPhysicalId()));

        assertEquals(machine + ":staging", r.getPhysicalId());
        assertTrue(aliases.hasReplacementUpdate(r));
        assertEquals(old, aliases.updateCleanupPhysicalId(r));
        aliases.completeUpdate(r);
        assertEquals(List.of(machine + ":staging"), service.listStateMachineAliases(machine).stream()
                .map(StateMachineAlias::getStateMachineAliasArn).toList());
    }

    /** The rollback takes the new alias away again, so it does not keep the version of the failed update in use. */
    @Test
    void anAliasDeletedOutsideTheStackIsMadeAgainByAnUpdateAndDeletedByItsRollback() {
        StackResource v = publishedVersion();
        ObjectNode before = aliasProps("live", "first", v.getPhysicalId());
        StackResource r = madeAlias(before);
        String arn = r.getPhysicalId();
        service.deleteStateMachineAlias(arn);

        r = updated(aliases, r, before, aliasProps("live", "second", v.getPhysicalId()));

        assertRouted(arn, "second", v.getPhysicalId());

        assertTrue(aliases.rollbackUpdate(r));

        assertEquals(arn, r.getPhysicalId());
        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    /**
     * A preference ends where its shift would, with all traffic on its version at once, and a shift Floci does not
     * take gradually says so in a stack event, naming the alarms it did not evaluate only when it has some.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            LINEAR      | false | LINEAR shift over 5 minutes not emulated: the alias points at its version
            CANARY      | true  | CANARY shift over 5 minutes not emulated: the alias points at its version
            ALL_AT_ONCE | true  | ALL_AT_ONCE: the alias points at its version
            ALL_AT_ONCE | false |
            """)
    void aPreferencePointsTheAliasAtItsVersionAndSaysWhatItDidNotEmulate(String type, boolean alarms, String reason) {
        StackResource v = publishedVersion();
        ObjectNode props = mapper.createObjectNode().put("Name", "live");
        ObjectNode preference = props.putObject("DeploymentPreference")
                .put("StateMachineVersionArn", v.getPhysicalId()).put("Type", type);
        if (!"ALL_AT_ONCE".equals(type)) {
            preference.put("Percentage", 20).put("Interval", 5);
        }
        if (alarms) {
            preference.putArray("Alarms").add("never-evaluated");
        }
        List<StackEvent> events = new ArrayList<>();
        StackResource r = alias();

        aliases.provision(r, props, new ProvisionContext(create().engine(), REGION, ACCOUNT,
                "stack", null, events::add, null, null));

        assertRouted(r.getPhysicalId(), null, v.getPhysicalId());
        assertEquals(reason == null ? List.of() : List.of(reason + " with all traffic at once"
                        + (alarms ? "; Alarms not evaluated" : "")),
                events.stream().map(StackEvent::getResourceStatusReason).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {} | requires RoutingConfiguration or DeploymentPreference
            {"RoutingConfiguration":[{ON,"Weight":100}],"StateMachineArn":"arn:aws:states:::other"} \
            | RoutingConfiguration must name versions of StateMachineArn
            {"RoutingConfiguration":[{ON,"Weight":100}],"DeploymentPreference":{ON,"Type":"LINEAR"}} \
            | RoutingConfiguration and DeploymentPreference are mutually exclusive
            """)
    void aRoutingThatNamesNoVersionOrTwoIsRefusedBeforeAnythingIsCreated(String properties, String reason) {
        assertAliasRefused("ValidationError", "AWS::StepFunctions::StateMachineAlias " + reason, properties);
    }

    /** The schema's own constraints, and the type and the ranges of a shift, which its page gives. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"RoutingConfiguration":[]} | RoutingConfiguration: expected minimum item count: 1, found: 0
            {"RoutingConfiguration":[{ON}]} | RoutingConfiguration/0: required key [Weight] not found
            {"DeploymentPreference":{"Type":"LINEAR"}} \
            | DeploymentPreference: required key [StateMachineVersionArn] not found
            {"DeploymentPreference":{ON}} | DeploymentPreference: required key [Type] not found
            {"DeploymentPreference":{ON,"Type":"FAST"}} \
            | DeploymentPreference/Type: failed validation constraint for keyword [enum]
            {"DeploymentPreference":{ON,"Type":"LINEAR","Percentage":0}} \
            | DeploymentPreference/Percentage: failed validation constraint for keyword [minimum]
            {"DeploymentPreference":{ON,"Type":"LINEAR","Percentage":100}} \
            | DeploymentPreference/Percentage: failed validation constraint for keyword [maximum]
            {"DeploymentPreference":{ON,"Type":"LINEAR","Interval":2101}} \
            | DeploymentPreference/Interval: failed validation constraint for keyword [maximum]
            {"DeploymentPreference":{ON,"Type":"LINEAR","Alarms":[]}} \
            | DeploymentPreference/Alarms: expected minimum item count: 1, found: 0
            {"DeploymentPreference":{ON,"Type":"LINEAR","Alarms":["a","a"]}} \
            | DeploymentPreference/Alarms: array items are not unique
            {"DeploymentPreference":{ON,"Type":"LINEAR","Alarms":["a",""]}} \
            | DeploymentPreference/Alarms/1: expected minLength: 1, actual: 0
            """)
    void aRoutingOutsideTheSchemaIsRefusedBeforeAnythingIsCreated(String properties, String violation) {
        assertAliasRefused("InvalidRequest", "Model validation failed (#/" + violation + ")", properties);
    }

    @Test
    void anAlarmNameHas256CharactersAtMost() {
        assertAliasRefused("InvalidRequest",
                "Model validation failed (#/DeploymentPreference/Alarms/0: expected maxLength: 256, actual: 257)",
                "{\"DeploymentPreference\":{ON,\"Type\":\"LINEAR\",\"Alarms\":[\"" + "x".repeat(257) + "\"]}}");
    }

    /** {@code ON} in {@code properties} names the version the alias is to point at. */
    private void assertAliasRefused(String code, String message, String properties) {
        StackResource v = publishedVersion();
        JsonNode props = ProvisionContexts.json(properties.replace("ON",
                "\"StateMachineVersionArn\":\"" + v.getPhysicalId() + "\""));

        AwsRefusals.assertRefused(code, message, () -> aliases.provision(alias(), props, create()));

        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    @Test
    void aVersionNeedsAStateMachine() {
        AwsRefusals.assertRefused("InvalidRequest",
                "Model validation failed (#: required key [StateMachineArn] not found)",
                () -> versions.provision(version(), mapper.createObjectNode(), create()));
    }

    /** The service sets the ARN, and "Fn::GetAtt" reads it. */
    @Test
    void anArnInTheTemplateIsRefused() {
        String reason = "Arn is a ReadOnly property which cannot be specified in the template";
        AwsRefusals.assertRefused("InvalidRequest", reason,
                () -> versions.provision(version(), versionProps().put("Arn", machine + ":9"), create()));
        AwsRefusals.assertRefused("InvalidRequest", reason,
                () -> aliases.provision(alias(), aliasProps("live", null, machine + ":1")
                        .put("Arn", machine + ":forged"), create()));

        assertTrue(versionArns().isEmpty());
    }

    @Test
    void deletingIgnoresAVersionOrAliasThatIsAlreadyGone() {
        StackResource v = publishedVersion();
        StackResource r = madeAlias(aliasProps("live", null, v.getPhysicalId()));

        aliases.delete(r.getResourceType(), r.getPhysicalId(), REGION);
        aliases.delete(r.getResourceType(), r.getPhysicalId(), REGION);
        versions.delete(v.getResourceType(), v.getPhysicalId(), REGION);
        versions.delete(v.getResourceType(), v.getPhysicalId(), REGION);

        assertTrue(service.listStateMachineAliases(machine).isEmpty());
        assertTrue(service.listStateMachineVersions(machine).isEmpty());
    }

    /** A stack from before the type had a provisioner holds a stub, which names no alias to delete. */
    @Test
    void aStubbedAliasIsDeleted() {
        StackResource stub = stubbedAlias();

        assertDoesNotThrow(() -> aliases.delete(stub, REGION));
    }

    /** The rollback deletes the alias the update made and leaves the stub, which the stack can still delete. */
    @Test
    void aStubbedAliasIsDeletedAfterAnUpdateThatRolledBack() {
        String version = publishedVersion().getPhysicalId();
        StackResource r = updated(aliases, stubbedAlias(), aliasProps("live", "first", version),
                aliasProps("live", "second", version));
        assertRouted(machine + ":live", "second", version);

        assertTrue(aliases.rollbackUpdate(r));

        assertTrue(service.listStateMachineAliases(machine).isEmpty());
        assertEquals(STUB_ID, r.getPhysicalId());
        assertDoesNotThrow(() -> aliases.delete(r, REGION));
    }

    private static StackResource stubbedAlias() {
        return ProvisionContexts.resource("AWS::StepFunctions::StateMachineAlias", STUB_ID,
                Map.of("Arn", "arn:aws:stub:::Thing"));
    }
}
