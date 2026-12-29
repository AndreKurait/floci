package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.cloudformation.StackSetRequests.ACCOUNT;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.instances;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static io.floci.aws.services.cloudformation.StackSetRequests.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The parameters of a stack set that have a value of their own in some of its instances: which value each deployment
 * gets, and what DescribeStackInstance tells of it.
 */
class StackSetParameterOverridesTest {

    private static final String OTHER = "us-west-2";
    private static final String TEMPLATE = """
            {"Parameters":{"Shade":{"Type":"String"},"Size":{"Type":"String"},"Word":{"Type":"String","NoEcho":true}},
             "Resources":{}}""";

    private final StackSetRequests stackSets = new StackSetRequests();

    @BeforeEach
    void createStackSetWithTwoInstances() {
        when(stackSets.stacks.parametersWithDefaults(any(), any())).thenAnswer(call -> call.getArgument(1));
        stackSets.answer("CreateStackSet", params("TemplateBody", TEMPLATE, "Parameters.member.1.ParameterKey", "Shade",
                "Parameters.member.1.ParameterValue", "amber", "Parameters.member.2.ParameterKey", "Size",
                "Parameters.member.2.ParameterValue", "small", "Parameters.member.3.ParameterKey", "Word",
                "Parameters.member.3.ParameterValue", "told"));
        succeeds("CreateStackInstances", instances("Regions.member.2", OTHER));
    }

    @Test
    void anUpdateDeploysTheOverrideToTheInstanceItNamesAlone() {
        assertEquals("UPDATE", value(succeeds("UpdateStackInstances", override("Shade", "teal")), "Action"));

        assertEquals(List.of("amber small", "teal small"), deployed(REGION));
        assertEquals(List.of("amber small"), deployed(OTHER));
        assertEquals("{Shade=teal}", overrides(REGION));
        assertEquals("{}", overrides(OTHER));
        assertEquals("false", value(instance(REGION), "UsePreviousValue"));
    }

    @Test
    void anUpdateOfTheStackSetLeavesTheOverrideAndReachesTheOtherParameters() {
        succeeds("UpdateStackInstances", override("Shade", "teal"));

        succeeds("UpdateStackSet", params("TemplateBody", TEMPLATE, "Parameters.member.1.ParameterKey", "Shade",
                "Parameters.member.1.ParameterValue", "coral", "Parameters.member.2.ParameterKey", "Size",
                "Parameters.member.2.ParameterValue", "large"));

        assertEquals("teal large", deployed(REGION).getLast());
        assertEquals("coral large", deployed(OTHER).getLast());
        assertEquals("{Shade=teal}", overrides(REGION));
    }

    @Test
    void aListKeepsTheOverrideItNamesAndSetsBackTheOneItLeavesOut() {
        succeeds("UpdateStackInstances", override("Shade", "teal", "Size", "large"));

        succeeds("UpdateStackInstances", instances("ParameterOverrides.member.1.ParameterKey", "Shade",
                "ParameterOverrides.member.1.UsePreviousValue", "true"));
        assertEquals("teal small", deployed(REGION).getLast());
        assertEquals("{Shade=teal}", overrides(REGION));

        succeeds("UpdateStackInstances", instances());
        assertEquals("teal small", deployed(REGION).getLast());
        assertEquals("{Shade=teal}", overrides(REGION));

        succeeds("UpdateStackInstances", instances("ParameterOverrides", ""));
        assertEquals("amber small", deployed(REGION).getLast());
        assertEquals("{}", overrides(REGION));
    }

    @Test
    void creatingAnInstanceThatIsThereDeploysItOnlyForOtherOverrides() {
        MultivaluedMap<String, String> teal = override("Shade", "teal");
        succeeds("CreateStackInstances", teal);
        assertEquals(List.of("amber small", "teal small"), deployed(REGION));

        succeeds("CreateStackInstances", teal);
        succeeds("CreateStackInstances", instances());

        assertEquals(List.of("amber small", "teal small"), deployed(REGION));
        assertEquals("{Shade=teal}", overrides(REGION));
    }

    @Test
    void anOverrideOfAParameterTheTemplateNoLongerDeclaresIsNeitherDeployedNorTold() {
        succeeds("UpdateStackInstances", override("Shade", "teal", "Word", "hidden"));
        assertEquals("{Shade=teal, Word=****}", overrides(REGION));

        String without = "{\"Parameters\":{\"Shade\":{\"Type\":\"String\"}},\"Resources\":{}}";
        succeeds("UpdateStackSet", instances("TemplateBody", without, "Regions.member.1", OTHER));
        assertEquals("{Shade=teal}", overrides(REGION));

        succeeds("UpdateStackSet", params("TemplateBody", without));
        assertEquals(Map.of("Shade", "teal", "Size", "small", "Word", "told"), parameters(REGION).getLast());
        succeeds("UpdateStackSet", params("TemplateBody", TEMPLATE));
        assertEquals("told", parameters(REGION).getLast().get("Word"));
        assertEquals("teal small", deployed(REGION).getLast());
    }

    @Test
    void anInstanceTheUpdateDoesNotReachIsOutdatedWithItsOverride() {
        when(stackSets.stacks.stackStatus(anyString(), eq(REGION), anyString())).thenReturn("DELETE_FAILED");
        MultivaluedMap<String, String> both = override("Shade", "teal");
        both.putSingle("Regions.member.2", OTHER);

        String id = value(stackSets.answer("UpdateStackInstances", both), "OperationId");

        assertEquals("FAILED", value(operation(id), "Status"));
        assertEquals("OUTDATED", value(instance(OTHER), "Status"));
        assertEquals("{Shade=teal}", overrides(OTHER));
        assertEquals(List.of("amber small"), deployed(OTHER));

        succeeds("CreateStackInstances", instances("Regions.member.1", OTHER));
        assertEquals("teal small", deployed(OTHER).getLast());
    }

    @Test
    void anInstanceThatIsNotThereIsNotUpdatedAndStartsNoOperation() {
        MultivaluedMap<String, String> further = override("Shade", "teal");
        further.putSingle("Regions.member.2", "eu-west-1");

        stackSets.assertRefused("UpdateStackInstances", further, "StackInstanceNotFoundException",
                "No Stack Instance found in region eu-west-1");

        assertEquals(List.of("CREATE"), values(stackSets.answer("ListStackSetOperations", params()), "Action"));
        assertEquals("{}", overrides(REGION));
    }

    @Test
    void theSameRequestSentAgainRunsOnceAndAnotherWithItsIdIsRefused() {
        MultivaluedMap<String, String> teal = override("Shade", "teal");
        teal.putSingle("OperationId", "repaint");
        succeeds("UpdateStackInstances", teal);

        assertEquals("repaint", value(stackSets.answer("UpdateStackInstances", teal), "OperationId"));
        assertEquals(2, deployed(REGION).size());

        teal.putSingle("ParameterOverrides.member.1.ParameterValue", "coral");
        stackSets.assertRefused("UpdateStackInstances", teal, "OperationIdAlreadyExistsException",
                "Operation with Id repaint already exists");
        assertEquals("{Shade=teal}", overrides(REGION));
    }

    @Test
    void theOverridesAStackGivesBackAreDeployedByOneOperationOrLeftToTheUpdateOfTheStackSet() {
        succeeds("UpdateStackInstances", override("Shade", "teal"));
        Map<String, Map<String, String>> before = stackSets.service.parameterOverrides(SET);
        assertEquals(Map.of(ACCOUNT + ":" + REGION, Map.of("Shade", "teal")), before);
        succeeds("UpdateStackInstances", override("Shade", "coral"));
        MultivaluedMap<String, String> large = override("Size", "large");
        large.put("Regions.member.1", List.of(OTHER));
        succeeds("UpdateStackInstances", large);

        assertEquals("SUCCEEDED", stackSets.service.restoreParameterOverrides(SET, before, Set.of(), true).orElseThrow()
                .getStatus());

        assertEquals(before, stackSets.service.parameterOverrides(SET));
        assertEquals("teal small", deployed(REGION).getLast());
        assertEquals("amber small", deployed(OTHER).getLast());
        assertEquals(Optional.empty(), stackSets.service.restoreParameterOverrides(SET, before, Set.of(), true));

        int deployments = deployed(REGION).size();
        assertEquals(Optional.empty(), stackSets.service.restoreParameterOverrides(SET, Map.of(), Set.of(), false));
        assertEquals(deployments, deployed(REGION).size());
        succeeds("UpdateStackSet", params("TemplateBody", TEMPLATE));
        assertEquals("amber small", deployed(REGION).getLast());
    }

    @Test
    void anInstanceTheRestoreFailedOnIsDeployedByTheNextOne() {
        succeeds("UpdateStackInstances", override("Shade", "teal"));
        Map<String, Map<String, String>> before = stackSets.service.parameterOverrides(SET);
        Set<String> current = stackSets.service.currentInstances(SET);
        assertEquals(Set.of(ACCOUNT + ":" + REGION, ACCOUNT + ":" + OTHER), current);
        succeeds("UpdateStackInstances", override("Shade", "coral"));
        Stack rolledBack = new Stack();
        rolledBack.setStatus("UPDATE_ROLLBACK_COMPLETE");
        List<Stack> deployedOne = stackSets.stacks.describeStacks("any", REGION, ACCOUNT);
        when(stackSets.stacks.describeStacks(anyString(), anyString(), anyString())).thenReturn(List.of(rolledBack),
                deployedOne);

        assertEquals("FAILED", restored(before, current));
        assertEquals("OUTDATED", value(instance(REGION), "Status"));
        assertEquals(before, stackSets.service.parameterOverrides(SET));
        int deployments = deployed(REGION).size();

        assertEquals("SUCCEEDED", restored(before, current));

        assertEquals(deployments + 1, deployed(REGION).size());
        assertEquals("teal small", deployed(REGION).getLast());
        assertEquals("CURRENT", value(instance(REGION), "Status"));
        assertEquals("nothing", restored(before, current));
        assertEquals(List.of("amber small"), deployed(OTHER));
    }

    private String restored(Map<String, Map<String, String>> before, Set<String> current) {
        return stackSets.service.restoreParameterOverrides(SET, before, current, true)
                .map(StackSetOperation::getStatus).orElse("nothing");
    }

    private static MultivaluedMap<String, String> override(String... parameters) {
        MultivaluedMap<String, String> params = instances();
        for (int i = 0; i < parameters.length; i += 2) {
            String member = "ParameterOverrides.member." + (i / 2 + 1);
            params.putSingle(member + ".ParameterKey", parameters[i]);
            params.putSingle(member + ".ParameterValue", parameters[i + 1]);
        }
        return params;
    }

    /** The operation the request starts, which succeeds. */
    private XmlPath succeeds(String action, MultivaluedMap<String, String> params) {
        XmlPath operation = operation(value(stackSets.answer(action, params), "OperationId"));
        assertEquals("SUCCEEDED", value(operation, "Status"));
        return operation;
    }

    private XmlPath operation(String id) {
        return stackSets.answer("DescribeStackSetOperation", params("OperationId", id));
    }

    private XmlPath instance(String region) {
        return stackSets.answer("DescribeStackInstance",
                params("StackInstanceAccount", ACCOUNT, "StackInstanceRegion", region));
    }

    private String overrides(String region) {
        XmlPath instance = instance(region);
        List<String> names = values(instance, "ParameterKey");
        List<String> own = values(instance, "ParameterValue");
        List<String> told = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            told.add(names.get(i) + "=" + own.get(i));
        }
        return "{" + String.join(", ", told) + "}";
    }

    /** The shade and size each deployment to the Region got. */
    private List<String> deployed(String region) {
        return parameters(region).stream().map(given -> given.get("Shade") + " " + given.get("Size")).toList();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> parameters(String region) {
        ArgumentCaptor<Map<String, String>> given = ArgumentCaptor.forClass(Map.class);
        verify(stackSets.stacks, atLeast(1)).createChangeSet(anyString(), anyString(), anyString(), anyString(), any(),
                given.capture(), any(), any(), eq(region), anyString(), anyBoolean());
        return given.getAllValues();
    }
}
