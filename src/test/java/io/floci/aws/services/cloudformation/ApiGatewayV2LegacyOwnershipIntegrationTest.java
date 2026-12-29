package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stored child that names no API, as older versions stored it, is found through its stack's template. */
@QuarkusTest
class ApiGatewayV2LegacyOwnershipIntegrationTest extends ApiGatewayV2StackFixture {

    private static final String REGION = "us-east-1";
    /** An {@code ApiId} that a condition takes from the stack's parameter. */
    private static final String OWNER_PARAMETER = "{\"Fn::If\": [\"UseOwner\", {\"Ref\": \"Owner\"}, \"unused\"]}";

    @Inject
    CloudFormationService service;

    @Inject
    ObjectMapper mapper;

    @TempDir
    Path storageDirectory;

    @Test
    void recoveredOwnershipDoesNotReplacePriorTagsInTheRollbackSnapshot() throws Exception {
        String owner = createApi();
        cfn.createStack(r -> r.stackName(STACK).templateBody(Child.STAGE.template(quoted(owner), "initial"))
                .tags(tag -> tag.key("purpose").value("original")));
        CfnStackWaits.awaitStatus(cfn, STACK, "CREATE_COMPLETE");
        forgetApiOf("Child");

        cfn.updateStack(r -> r.stackName(STACK)
                .templateBody(failingAfter("Child", Child.STAGE.template(quoted(owner), "updated")))
                .tags(tag -> tag.key("purpose").value("updated")));
        CfnStackWaits.awaitStatus(cfn, STACK, "UPDATE_ROLLBACK_COMPLETE");

        service.loadPersistedState();
        assertEquals(owner, apiOf(stored()));
        assertEquals(Map.of("purpose", "original"), stored().tagsSnapshot());
        assertEquals("original", cfn.describeStacks(r -> r.stackName(STACK)).stacks().getFirst()
                .tags().getFirst().value());
    }

    @ParameterizedTest
    @EnumSource
    void childWithoutPersistedOwnershipDeletesUsingItsStackOwnership(Child child) throws Exception {
        deletesOnlyItsOwnChild(child, true);
    }

    @ParameterizedTest
    @EnumSource
    void currentChildDeletesWithoutTouchingOtherApi(Child child) throws Exception {
        deletesOnlyItsOwnChild(child, false);
    }

    private void deletesOnlyItsOwnChild(Child child, boolean legacy) throws Exception {
        String owner = createApi();
        String foreign = createApi();
        create(child.template(quoted(owner), "initial"));
        if (legacy) {
            forgetApiOf("Child");
        }
        api.createStage(r -> r.apiId(foreign).stageName("prod"));

        CfnStackWaits.deleteStack(cfn, STACK);

        assertEquals(List.of(), child.idsIn(owner, api));
        assertEquals(List.of("prod"), Child.STAGE.idsIn(foreign, api));
    }

    @ParameterizedTest
    @EnumSource
    void priorParameterOwnerSurvivesReplacementRollbackAndReload(Child child) throws Exception {
        String first = createApi();
        String second = createApi();
        cfn.createStack(r -> r.stackName(STACK).templateBody(parameterTemplate(child, "initial"))
                .parameters(owner(first)));
        CfnStackWaits.awaitStatus(cfn, STACK, "CREATE_COMPLETE");
        forgetApiOf("Child");
        String next = parameterTemplate(child, "updated");

        cfn.updateStack(r -> r.stackName(STACK).templateBody(failingAfter("Child", next)).parameters(owner(second)));
        CfnStackWaits.awaitStatus(cfn, STACK, "UPDATE_ROLLBACK_COMPLETE");

        service.loadPersistedState();
        assertEquals(first, apiOf(diskRoundTrip(stored())));
        assertEquals(1, child.idsIn(first, api).size());
        assertEquals(List.of(), child.idsIn(second, api));

        cfn.updateStack(r -> r.stackName(STACK).templateBody(next).parameters(owner(second)));
        CfnStackWaits.awaitStatus(cfn, STACK, "UPDATE_COMPLETE");

        service.loadPersistedState();
        assertEquals(second, apiOf(diskRoundTrip(stored())));
        assertEquals(List.of(), child.idsIn(first, api));
        assertEquals(1, child.idsIn(second, api).size());
    }

    @Test
    void priorResourceRefUsesPreviousTemplateDuringApiMove() throws Exception {
        String initial = Child.STAGE.template("{\"Ref\": \"Owner\"}", "initial").replace("\"Resources\": {", """
                "Resources": {
                  "Owner": {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "a", "ProtocolType": "HTTP"}},
                  "NextOwner": {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "b", "ProtocolType": "HTTP"}},
                """);
        create(initial);
        String owner = physicalId("Owner");
        String replacement = physicalId("NextOwner");
        forgetApiOf("Child");

        update(initial.replace("{\"Ref\": \"Owner\"}", "{\"Ref\": \"NextOwner\"}"), "UPDATE_COMPLETE");

        assertEquals(replacement, apiOf(stored()));
        assertEquals(List.of("prod"), Child.STAGE.idsIn(replacement, api));
        assertEquals(List.of(), Child.STAGE.idsIn(owner, api));
    }

    @Test
    void unresolvedPriorOwnerRefusesDeletionWithoutGuessingOrMutatingChildren() throws Exception {
        String owner = createApi();
        create(Child.STAGE.template(quoted(owner), "initial"));
        stored().setTemplateBody(Child.STAGE.template("{\"Ref\": \"UnknownOwner\"}", "initial"));
        forgetApiOf("Child");

        cfn.deleteStack(r -> r.stackName(STACK));
        CfnStackWaits.awaitStatus(cfn, STACK, "DELETE_FAILED");

        assertEquals(List.of("prod"), Child.STAGE.idsIn(owner, api));
        assertFalse(stored().getResources().get("Child").getAttributes().containsKey("ApiId"));
        assertTrue(stored().getStatusReason().contains("UnknownOwner"), stored().getStatusReason());
    }

    @Test
    void rejectedRecoveryLeavesAllLegacyMetadataAndChildrenIntact() throws Exception {
        String owner = createApi();
        String template = Child.STAGE.template(quoted(owner), "initial");
        String other = """
                , "Other": {"Type": "AWS::ApiGatewayV2::Stage", "Properties": {"ApiId": %s, "StageName": "other"}}}}""";
        String body = template.substring(0, template.length() - 2);
        create(body + other.formatted(quoted(owner)));
        stored().setTemplateBody(body + other.formatted("{\"Ref\": \"Missing\"}"));
        forgetApiOf("Child", "Other");

        cfn.deleteStack(r -> r.stackName(STACK));
        CfnStackWaits.awaitStatus(cfn, STACK, "DELETE_FAILED");

        service.loadPersistedState();
        for (StackResource resource : stored().getResources().values()) {
            assertFalse(resource.getAttributes().containsKey("ApiId"));
        }
        assertEquals(2, Child.STAGE.idsIn(owner, api).size());
    }

    private static String parameterTemplate(Child child, String description) {
        return child.template(OWNER_PARAMETER, description).replace("\"Resources\":", """
                "Parameters": {"Owner": {"Type": "String"}},
                "Conditions": {"UseOwner": {"Fn::Equals": ["yes", "yes"]}}, "Resources":""");
    }

    private static Parameter owner(String apiId) {
        return Parameter.builder().parameterKey("Owner").parameterValue(apiId).build();
    }

    private Stack stored() {
        return service.describeStacks(STACK, REGION, account.id()).getFirst();
    }

    private static String apiOf(Stack stack) {
        return stack.getResources().get("Child").getAttributes().get("ApiId");
    }

    /** Stores the stack's resources without the API they belong to, and reads the stack back from its storage. */
    private void forgetApiOf(String... logicalIds) throws Exception {
        Map<String, StackResource> resources = stored().getResources();
        for (String logicalId : logicalIds) {
            StackResource legacy = mapper.readValue(mapper.writeValueAsBytes(resources.get(logicalId)),
                    StackResource.class);
            legacy.getAttributes().remove("ApiId");
            resources.put(logicalId, legacy);
        }
        // Any change to a stack stores it whole.
        RequestScopes.runAs(account.id(), () -> service.updateTerminationProtection(STACK, false, REGION));
        service.loadPersistedState();
        for (String logicalId : logicalIds) {
            assertFalse(stored().getResources().get(logicalId).getAttributes().containsKey("ApiId"));
        }
    }

    private Stack diskRoundTrip(Stack stack) {
        Path path = storageDirectory.resolve(UUID.randomUUID() + ".json");
        TypeReference<Map<String, Stack>> type = new TypeReference<>() { };
        PersistentStorage<String, Stack> writer = new PersistentStorage<>(path, type);
        writer.put(stack.getStackId(), stack);
        PersistentStorage<String, Stack> reader = new PersistentStorage<>(path, type);
        reader.load();
        return reader.get(stack.getStackId()).orElseThrow();
    }
}
