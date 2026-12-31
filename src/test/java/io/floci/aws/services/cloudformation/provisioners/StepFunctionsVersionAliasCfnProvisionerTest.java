package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.SfnMockLoader;
import io.floci.aws.services.stepfunctions.StepFunctionsEventPublisher;
import io.floci.aws.services.stepfunctions.StepFunctionsKeyAuthorizer;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService.UpdateStateMachineRequest;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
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

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private StepFunctionsService service;
    private StepFunctionsVersionCfnProvisioner versions;
    private StepFunctionsAliasCfnProvisioner aliases;
    private String machine;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(AccountAwareStorageBackend.<StateMachine>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<Execution>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<Activity>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<MapRun>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<StateMachineAlias>inMemory(ACCOUNT))
                .when(factory).create(anyString(), anyString(), any());
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), null, mapper,
                mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class), Clock.systemUTC());
        versions = new StepFunctionsVersionCfnProvisioner(service);
        aliases = new StepFunctionsAliasCfnProvisioner(service);
        machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of())
                .getStateMachineArn();
    }

    private static StackResource resource(String type, String logicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private static StackResource version() {
        return resource("AWS::StepFunctions::StateMachineVersion", "Version");
    }

    private static StackResource alias(String logicalId) {
        return resource("AWS::StepFunctions::StateMachineAlias", logicalId);
    }

    private ProvisionContext create() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "stack");
    }

    private ProvisionContext update(StackResource current, JsonNode priorProperties) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "stack",
                current.getPhysicalId(), event -> { }, priorProperties);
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
        r = ProvisionContexts.provisionUpdate(machines, r, tagged,
                ProvisionContexts.standalone(r.getPhysicalId(), before));
        assertEquals("INITIAL", r.getAttributes().get("StateMachineRevisionId"));

        assertTrue(machines.rollbackUpdate(r));

        assertEquals("INITIAL", r.getAttributes().get("StateMachineRevisionId"));
        assertEquals(Map.of(), service.describeStateMachine(r.getPhysicalId()).getTags());
    }

    @Test
    void aVersionNeedsAStateMachine() {
        AwsException refused = assertThrows(AwsException.class,
                () -> versions.provision(version(), mapper.createObjectNode(), create()));

        assertEquals("ValidationError", refused.getErrorCode());
    }

    @Test
    void initialNamesTheRevisionOfAMachineThatHasNeverBeenUpdatedEvenAfterAVersionWasPublished() {
        StackResource first = version();
        versions.provision(first, versionProps(), create());
        StackResource initial = resource("AWS::StepFunctions::StateMachineVersion", "InitialVersion");

        versions.provision(initial, versionProps().put("StateMachineRevisionId", "INITIAL"), create());

        assertEquals(first.getPhysicalId(), initial.getPhysicalId(),
                "publishing an unchanged revision again returns the version already published for it");
        assertEquals(1, service.listStateMachineVersions(machine).size());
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

        r = ProvisionContexts.provisionUpdate(versions, r, versionProps().put("StateMachineRevisionId", "INITIAL"),
                ProvisionContexts.standalone(published, before));
        if (committed) {
            versions.completeUpdate(r);
        } else {
            versions.rollbackUpdate(r);
        }

        assertEquals(published, r.getPhysicalId());
        List<StateMachineVersion> left = service.listStateMachineVersions(machine);
        assertEquals(1, left.size());
        assertEquals(published, left.getFirst().getStateMachineVersionArn());
    }

    @Test
    void initialIsRefusedOnceTheMachineHasBeenUpdated() {
        machineDefinitionBecomes(CHANGED_DEFINITION);

        AwsException refused = assertThrows(AwsException.class, () -> versions.provision(version(),
                versionProps().put("StateMachineRevisionId", "INITIAL"), create()));

        assertEquals("ConflictException", refused.getErrorCode());
        assertTrue(service.listStateMachineVersions(machine).isEmpty());
    }

    @Test
    void anUnchangedVersionIsKeptAndNothingIsOwedToCleanup() {
        StackResource r = version();
        ObjectNode props = versionProps();
        versions.provision(r, props, create());
        String published = r.getPhysicalId();

        versions.provision(r, props, update(r, props.deepCopy()));

        assertEquals(published, r.getPhysicalId());
        assertFalse(versions.hasReplacementUpdate(r));
        assertEquals(1, service.listStateMachineVersions(machine).size());
    }

    @Test
    void aVersionOfAChangedMachineReplacesTheOldOneAndTheCommitDeletesIt() {
        StackResource r = version();
        ObjectNode props = versionProps();
        versions.provision(r, props, create());
        String old = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);

        versions.provision(r, props, update(r, props.deepCopy()));

        assertNotEquals(old, r.getPhysicalId());
        assertTrue(versions.hasReplacementUpdate(r));
        assertEquals(old, versions.updateCleanupPhysicalId(r));
        assertEquals(2, service.listStateMachineVersions(machine).size(), "the old version stays until the commit");

        versions.completeUpdate(r);

        List<StateMachineVersion> left = service.listStateMachineVersions(machine);
        assertEquals(1, left.size());
        assertEquals(r.getPhysicalId(), left.getFirst().getStateMachineVersionArn());
    }

    @Test
    void aRolledBackVersionReplacementDeletesTheNewVersionAndPointsBackAtTheOldOne() {
        StackResource r = version();
        ObjectNode props = versionProps();
        versions.provision(r, props, create());
        String old = r.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        versions.provision(r, props, update(r, props.deepCopy()));
        String replacement = r.getPhysicalId();

        assertTrue(versions.rollbackUpdate(r));

        assertEquals(old, r.getPhysicalId());
        List<StateMachineVersion> left = service.listStateMachineVersions(machine);
        assertEquals(1, left.size());
        assertEquals(old, left.getFirst().getStateMachineVersionArn());
        assertNotEquals(replacement, left.getFirst().getStateMachineVersionArn());
    }

    @Test
    void anAliasRoutesToItsVersionAndItsArnIsTheRefAndTheArnAttribute() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");

        aliases.provision(r, aliasProps("live", "first", v.getPhysicalId()), create());

        assertEquals(machine + ":live", r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Arn"));
        StateMachineAlias stored = service.describeStateMachineAlias(r.getPhysicalId());
        assertEquals("first", stored.getDescription());
        assertEquals(v.getPhysicalId(), stored.getRoutingConfiguration().getFirst().getStateMachineVersionArn());
        assertEquals(100, stored.getRoutingConfiguration().getFirst().getWeight());
    }

    @Test
    void anAliasWithNoNameIsNamedFromItsLogicalId() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Unnamed");

        aliases.provision(r, aliasProps(null, null, v.getPhysicalId()), create());

        assertTrue(r.getPhysicalId().startsWith(machine + ":stack-Unnamed-"), r.getPhysicalId());
    }

    @Test
    void aChangedDescriptionUpdatesTheAliasInPlaceAndARollbackPutsItBack() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");
        ObjectNode before = aliasProps("live", "first", v.getPhysicalId());
        aliases.provision(r, before, create());
        String arn = r.getPhysicalId();

        aliases.provision(r, aliasProps("live", "second", v.getPhysicalId()), update(r, before));

        assertEquals(arn, r.getPhysicalId());
        assertFalse(aliases.hasReplacementUpdate(r));
        assertEquals("second", service.describeStateMachineAlias(arn).getDescription());

        assertTrue(aliases.rollbackUpdate(r));

        assertEquals("first", service.describeStateMachineAlias(arn).getDescription());
        assertFalse(r.getAttributes().containsKey(StepFunctionsAliasCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void aChangedRoutingMovesTheAliasToTheNewVersionAndARollbackMovesItBack() {
        StackResource v = version();
        ObjectNode versionProps = versionProps();
        versions.provision(v, versionProps, create());
        String old = v.getPhysicalId();
        machineDefinitionBecomes(CHANGED_DEFINITION);
        versions.provision(v, versionProps, update(v, versionProps.deepCopy()));
        StackResource r = alias("Alias");
        ObjectNode before = aliasProps("live", null, old);
        aliases.provision(r, before, create());

        aliases.provision(r, aliasProps("live", null, v.getPhysicalId()), update(r, before));

        assertEquals(v.getPhysicalId(), service.describeStateMachineAlias(r.getPhysicalId())
                .getRoutingConfiguration().getFirst().getStateMachineVersionArn());
        assertTrue(aliases.rollbackUpdate(r));
        assertEquals(old, service.describeStateMachineAlias(r.getPhysicalId())
                .getRoutingConfiguration().getFirst().getStateMachineVersionArn());
    }

    @Test
    void aChangedNameReplacesTheAliasAndTheCommitDeletesTheOldOne() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");
        ObjectNode before = aliasProps("live", null, v.getPhysicalId());
        aliases.provision(r, before, create());
        String old = r.getPhysicalId();

        aliases.provision(r, aliasProps("staging", null, v.getPhysicalId()), update(r, before));

        assertEquals(machine + ":staging", r.getPhysicalId());
        assertTrue(aliases.hasReplacementUpdate(r));
        assertEquals(old, aliases.updateCleanupPhysicalId(r));
        aliases.completeUpdate(r);
        assertEquals(List.of(machine + ":staging"), service.listStateMachineAliases(machine).stream()
                .map(StateMachineAlias::getStateMachineAliasArn).toList());
    }

    @Test
    void anAliasDeletedOutsideTheStackIsMadeAgainByAnUpdate() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");
        ObjectNode props = aliasProps("live", null, v.getPhysicalId());
        aliases.provision(r, props, create());
        service.deleteStateMachineAlias(r.getPhysicalId());

        aliases.provision(r, props, update(r, props.deepCopy()));

        assertEquals(machine + ":live", service.describeStateMachineAlias(r.getPhysicalId()).getStateMachineAliasArn());
    }

    /** A stack made before this type had a provisioner holds a stub in its place, whose ID names no alias. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStubBecomesAnAliasAndNeitherTheRollbackNorTheStacksDeleteAsksForTheStub(boolean committed) {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");
        r.setPhysicalId("Alias-1a2b3c4d");
        r.getAttributes().put("Arn", "arn:aws:stub:::Alias");
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(aliases)), null, null, CfnResourceAccesses.unchecked());
        ObjectNode props = aliasProps("live", null, v.getPhysicalId());

        aliases.provision(r, props, update(r, props.deepCopy()));
        assertEquals(machine + ":live", r.getPhysicalId());
        if (committed) {
            aliases.completeUpdate(r);
            assertEquals(1, service.listStateMachineAliases(machine).size());
        } else {
            assertTrue(aliases.rollbackUpdate(r));
            assertEquals("Alias-1a2b3c4d", r.getPhysicalId());
        }
        dispatcher.delete(r, REGION);

        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    /** "RoutingConfiguration and DeploymentPreference are mutually exclusive properties." */
    @Test
    void aPreferenceBesideARoutingConfigurationIsRefusedBeforeAnythingIsCreated() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        ObjectNode props = aliasProps("live", null, v.getPhysicalId());
        props.putObject("DeploymentPreference").put("StateMachineVersionArn", v.getPhysicalId()).put("Type", "LINEAR");

        AwsException refused = assertThrows(AwsException.class, () -> aliases.provision(alias("Alias"), props, create()));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("mutually exclusive"), refused.getMessage());
        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    /**
     * A preference ends where its shift would, with all traffic on its version at once, and a shift Floci does not
     * take gradually says so in a stack event, naming the alarms it did not evaluate only when it has some.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "LINEAR|false|LINEAR shift over 5 minutes not emulated: the alias points at its version with all traffic at once",
            "CANARY|true|CANARY shift over 5 minutes not emulated: the alias points at its version with all traffic at once;"
                    + " Alarms not evaluated",
            "ALL_AT_ONCE|true|ALL_AT_ONCE: the alias points at its version with all traffic at once; Alarms not evaluated",
            "ALL_AT_ONCE|false|"})
    void aPreferencePointsTheAliasAtItsVersionAndSaysWhatItDidNotEmulate(String type, boolean alarms, String reason) {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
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
        StackResource r = alias("Alias");

        aliases.provision(r, props, new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT,
                "stack", null, events::add, null, null));

        List<RoutingConfiguration> routing = service.describeStateMachineAlias(r.getPhysicalId())
                .getRoutingConfiguration();
        assertEquals(1, routing.size());
        assertEquals(v.getPhysicalId(), routing.getFirst().getStateMachineVersionArn());
        assertEquals(100, routing.getFirst().getWeight());
        assertEquals(reason == null ? List.of() : List.of(reason),
                events.stream().map(StackEvent::getResourceStatusReason).toList());
    }

    @Test
    void aPreferenceNamingNoVersionIsRefusedBeforeAnythingIsCreated() {
        ObjectNode props = mapper.createObjectNode().put("Name", "live");
        props.putObject("DeploymentPreference").put("Type", "ALL_AT_ONCE");

        AwsException refused = assertThrows(AwsException.class, () -> aliases.provision(alias("Alias"), props, create()));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("requires StateMachineVersionArn"), refused.getMessage());
        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "empty", "badWeight", "otherMachine"})
    void aMalformedRoutingConfigurationIsRefusedBeforeAnythingIsCreated(String problem) {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        ObjectNode props = aliasProps("live", null, v.getPhysicalId());
        switch (problem) {
            case "missing" -> props.remove("RoutingConfiguration");
            case "empty" -> props.putArray("RoutingConfiguration");
            case "badWeight" -> ((ObjectNode) props.path("RoutingConfiguration").get(0)).put("Weight", "heavy");
            case "otherMachine" -> props.put("StateMachineArn",
                    "arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:other");
            default -> throw new AssertionError(problem);
        }

        AwsException refused = assertThrows(AwsException.class, () -> aliases.provision(alias("Alias"), props, create()));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(service.listStateMachineAliases(machine).isEmpty());
    }

    @Test
    void deletingIgnoresAVersionOrAliasThatIsAlreadyGone() {
        StackResource v = version();
        versions.provision(v, versionProps(), create());
        StackResource r = alias("Alias");
        aliases.provision(r, aliasProps("live", null, v.getPhysicalId()), create());

        aliases.delete(r.getResourceType(), r.getPhysicalId(), REGION);
        aliases.delete(r.getResourceType(), r.getPhysicalId(), REGION);
        versions.delete(v.getResourceType(), v.getPhysicalId(), REGION);
        versions.delete(v.getResourceType(), v.getPhysicalId(), REGION);

        assertTrue(service.listStateMachineAliases(machine).isEmpty());
        assertTrue(service.listStateMachineVersions(machine).isEmpty());
    }
}
