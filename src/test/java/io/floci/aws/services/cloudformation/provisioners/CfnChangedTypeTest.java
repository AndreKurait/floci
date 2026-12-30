package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.StackSetService;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * CloudFormation refuses an update that gives a logical ID another type. The user {@code team} is not the stack's,
 * whose group has the same name.
 */
class CfnChangedTypeTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "changed-type";
    private static final String REFUSED = "Update of resource type is not permitted. The new template modifies resource "
            + "type of the following resources: [Member]";
    /** What an earlier image noted of the group: its name, and the type that came in its place. */
    private static final String DISPLACED = """
            {"region": "us-east-1", "displaced": [{"physicalId": "team", "resourceType": "AWS::IAM::User",
             "region": "us-east-1", "retainable": true, "cleanupAttempts": 0, "attributes": {}}]}""";

    @TempDir
    static Path directory;

    private StorageFactory storage;
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamService iam = iam();
    private final CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(
                    new IamGroupCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)),
                    new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)))),
            mock(CfnDynamicReferences.class), null, CfnResourceAccesses.unchecked()));

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateThatChangesATypeIsRefused(boolean changeSet) throws Exception {
        run("CREATE", resources("Member", group("team")));

        AwsException refused = assertThrows(AwsException.class, () -> request("refused", changeSet,
                template(resources("Member", user("ann")))));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(REFUSED, refused.getMessage());
        assertEquals("CREATE_COMPLETE", status());
        assertOnlyTheGroupIsTheStacks();
    }

    @Test
    void aTypeThatATransformedTemplateChangesFailsTheChangeSet() throws Exception {
        run("CREATE", resources("Member", group("team")));
        ObjectNode template = template(resources("Member", user("ann"))).put("Transform", "AWS::Serverless-2016-10-31");

        ChangeSet failed = request("transformed", true, template);

        assertEquals("FAILED", failed.getStatus());
        assertEquals(REFUSED, failed.getStatusReason());
        assertEquals(REFUSED, assertThrows(AwsException.class, () -> request("update", false, template)).getMessage());
        assertOnlyTheGroupIsTheStacks();
    }

    @Test
    void aDefinitionWhoseConditionIsFalseOnlyRemovesTheFormerOne() throws Exception {
        run("CREATE", resources("Member", group("team")));
        ObjectNode template = template(resources("Member", user("ann").put("Condition", "Never")));
        template.withObject("/Conditions/Never").putArray("Fn::Equals").add("a").add("b");

        request("removes", false, template);
        execute("removes", false);

        assertEquals("UPDATE_COMPLETE", status());
        assertEquals(Set.of(), groups());
        assertEquals(Set.of("team"), users());
    }

    /** Floci can stop while such an update removes the former resource. */
    @ParameterizedTest
    @ValueSource(strings = {"delete", "update", "enable"})
    void aRemovalThatDidNotEndLeavesTheResourceItsType(String how) throws Exception {
        run("CREATE", resources("Member", group("team")));
        ObjectNode template = template(resources("Member", user("ann").put("Condition", "Never")));
        template.withObject("/Conditions/Never").putArray("Fn::Equals").add("a").add("b");
        stack().setTemplateBody(template.toString());

        if ("update".equals(how)) {
            request("again", false, template.deepCopy().put("Description", "again"));
            execute("again", false);
            assertEquals("UPDATE_COMPLETE", status());
            assertEquals(Set.of(), groups());
        } else if ("enable".equals(how)) {
            ObjectNode enabled = template(resources("Member", user("ann")));
            assertEquals(REFUSED,
                    assertThrows(AwsException.class, () -> request("enable", false, enabled)).getMessage());
        }
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), groups());
        assertEquals(Set.of("team"), users());
    }

    /** The call goes on with the other instances, so each tells why it was not updated. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theInstanceOfAStackSetTellsTheReason(boolean transformed) {
        StackSetService stackSets = new StackSetService(service, new InMemoryStorageFactory(ACCOUNT), null,
                new RegionResolver(REGION, ACCOUNT), AllowingAuthorizers.allowStackRoles(), Clock.systemUTC());
        stackSets.createStackSet(STACK, template(resources("Member", group("team"))).toString(), Map.of(),
                List.of("CAPABILITY_AUTO_EXPAND", "CAPABILITY_NAMED_IAM"), Map.of(), null);
        stackSets.createStackInstances(STACK, List.of(ACCOUNT), List.of(REGION));

        for (String user : List.of("ann", "ben")) {
            ObjectNode template = template(resources("Member", user(user)));
            if (transformed) {
                template.put("Transform", "AWS::Serverless-2016-10-31");
            }
            StackSetOperation operation = stackSets.updateStackSet(STACK, template.toString(), null, null, null, null);

            StackInstance instance = stackSets.describeStackInstance(STACK, ACCOUNT, REGION);
            assertEquals("FAILED", operation.getStatus());
            assertEquals("OUTDATED: " + REFUSED, instance.getStatus() + ": " + instance.getStatusReason());
            Stack deployed = service.describeStacks(instance.getStackName(), REGION, ACCOUNT).getFirst();
            assertEquals("CREATE_COMPLETE", deployed.getStatus());
            assertTrue(deployed.getChangeSets().values().stream()
                    .noneMatch(changeSet -> "FAILED".equals(changeSet.getStatus())));
            assertEquals(Set.of("team"), groups());
            assertEquals(Set.of("team"), users());
        }

        stackSets.deleteStackInstances(STACK, List.of(ACCOUNT), List.of(REGION), false);
        assertEquals(Set.of(), groups());
        assertEquals(Set.of("team"), users());
    }

    /** Only the stack of the first Region has the group. The tolerance decides whether the second one gets the user. */
    @ParameterizedTest
    @CsvSource({"0, FAILED, CANCELLED, 0", "1, SUCCEEDED, SUCCEEDED, 1"})
    void theNextInstanceIsUpdatedWhereTheFailureIsTolerated(int tolerated, String ended, String second, int users) {
        StackSetService stackSets = new StackSetService(service, new InMemoryStorageFactory(ACCOUNT), null,
                new RegionResolver(REGION, ACCOUNT), AllowingAuthorizers.allowStackRoles(), Clock.systemUTC());
        ObjectNode former = template(resources("Member", group("team").put("Condition", "First")));
        former.withObject("/Conditions/First").putArray("Fn::Equals").add(REGION).addObject().put("Ref", "AWS::Region");
        stackSets.createStackSet(STACK, former.toString(), Map.of(), List.of("CAPABILITY_NAMED_IAM"), Map.of(), null);
        stackSets.createStackInstances(STACK, List.of(ACCOUNT), List.of(REGION, "us-west-2"));
        StackSetOperationPreferences preferences = new StackSetOperationPreferences();
        preferences.setRegionOrder(List.of(REGION, "us-west-2"));
        preferences.setFailureToleranceCount(tolerated);

        StackSetOperation operation = stackSets.updateStackSet(STACK,
                template(resources("Member", user("ann"))).toString(), null, null, null, null, null, null, null, null,
                null, null, preferences, untagged -> { });

        assertEquals(ended, operation.getStatus());
        assertEquals(REFUSED, stackSets.describeStackInstance(STACK, ACCOUNT, REGION).getStatusReason());
        assertEquals(second, stackSets.describeStackInstance(STACK, ACCOUNT, "us-west-2").getDetailedStatus());
        assertEquals(users, users().stream().filter("ann"::equals).count());
        assertEquals(Set.of("team"), groups());
    }

    /** A change set can have been made before the check was, or before the stack had the resource. */
    @ParameterizedTest
    @CsvSource({"false, UPDATE_ROLLBACK_COMPLETE", "true, UPDATE_FAILED"})
    void aChangeSetThatWasMadeEarlierChangesNothing(boolean disablesRollback, String ended) throws Exception {
        run("CREATE", resources("Member", group("team")));
        ObjectNode added = resources("Member", group("team"));
        added.set("Added", group("added"));
        ChangeSet earlier = request("earlier", true, template(added));
        String changed = template(resources("Member", user("ann"))).toString();
        earlier.setTemplateBody(changed);
        earlier.setProcessedTemplateBody(changed);

        execute("earlier", disablesRollback);

        assertEquals(ended, status());
        assertTrue(service.describeStackEvents(STACK, REGION).stream()
                .anyMatch(event -> REFUSED.equals(event.getResourceStatusReason())));
        if (disablesRollback) {
            CloudFormationServiceFixture.rollBack(service, STACK);
            assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        }
        assertOnlyTheGroupIsTheStacks();
    }

    /** An earlier image did such an update, and a rollback put back the resource but not its type. */
    @ParameterizedTest
    @ValueSource(strings = {"delete", "remove", "update"})
    void aResourceThatWasLeftWithAnotherTypeIsDeletedAsWhatItIs(String how) throws Exception {
        run("CREATE", resources("Member", group("team")));
        resource("Member").setResourceType("AWS::IAM::User");

        if ("remove".equals(how)) {
            run("UPDATE", resources("Other", group("other")));
            assertEquals("UPDATE_COMPLETE", status());
            assertEquals(Set.of("other"), groups());
        } else if ("update".equals(how)) {
            ObjectNode both = resources("Member", group("team"));
            both.set("Other", group("other"));
            run("UPDATE", both);
            assertEquals("UPDATE_COMPLETE", status());
            assertEquals("AWS::IAM::Group", resource("Member").getResourceType());
        }
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), groups());
        assertEquals(Set.of("team"), users());
    }

    /** An earlier image left the former resource beside the new one when the rollback was disabled. */
    @ParameterizedTest
    @ValueSource(strings = {"roll back", "continue", "update", "delete"})
    void anUpdateLeftFailedWithAnotherTypeIsUndone(String how) throws Exception {
        run("CREATE", resources("Member", group("team")));
        leaveFailedWithTheUser("ann");
        assertEquals(REFUSED, assertThrows(AwsException.class, () -> request("onward", false,
                template(resources("Member", user("ann"))))).getMessage());

        switch (how) {
            case "roll back" -> CloudFormationServiceFixture.rollBack(service, STACK);
            case "continue" -> {
                stack().setStatus("UPDATE_ROLLBACK_FAILED");
                service.continueUpdateRollback(STACK, List.of(), false, REGION, null).get(30, TimeUnit.SECONDS);
            }
            case "update" -> {
                request("back", false, template(resources("Member", group("team"))));
                execute("back", true);
            }
            default -> {
                service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
                assertEquals(Set.of(), groups());
                assertEquals(Set.of("team"), users());
                return;
            }
        }
        assertEquals("update".equals(how) ? "UPDATE_COMPLETE" : "UPDATE_ROLLBACK_COMPLETE", status());
        assertOnlyTheGroupIsTheStacks();
    }

    /** The group {@code ann} is not the stack's, whose failed update made a user of that name. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRollbackThatSkipsTheResourceLeavesTheStackTheFormerOne(boolean disabledRollback) throws Exception {
        run("CREATE", resources("Member", group("team")));
        leaveFailedWithTheUser("ann");
        iam.createGroup("ann", "/");
        Stack stack = stack();
        if (!disabledRollback) {
            stack.setUpdateRollbackSnapshot(stack.getLastStableState().storedByTheFailedUpdate());
            stack.setUpdateRollbackResourceIds(List.of("Member"));
            stack.setLastStableState(null);
            stack.setDeployedTemplateBody(null);
        }
        resource("Member").setStatus("UPDATE_FAILED");
        stack.setStatus("UPDATE_ROLLBACK_FAILED");

        service.continueUpdateRollback(STACK, List.of("Member"), false, REGION, null).get(30, TimeUnit.SECONDS);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals("team", resource("Member").getPhysicalId());
        assertEquals("AWS::IAM::Group", resource("Member").getResourceType());
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("ann"), groups());
        assertEquals(Set.of("team"), users());
    }

    /** With an earlier image a skipped resource kept the type and the ID of the failed update, or its type alone. */
    @ParameterizedTest
    @CsvSource({"delete, ann", "delete, team", "remove, ann", "remove, team", "leave, ann", "leave, team",
            "change, ann", "change, team"})
    void aResourceThatAnEarlierRollbackSkippedIsNeverDeleted(String how, String physicalId) throws Exception {
        run("CREATE", resources("Member", group("team")));
        skipped(physicalId);

        ObjectNode updated = resources("Other", group("other"));
        switch (how) {
            case "remove" -> run("UPDATE", updated);
            case "leave" -> {
                updated.set("Member", group("team"));
                run("UPDATE", updated);
                assertEquals(physicalId, resource("Member").getPhysicalId());
            }
            case "change" -> {
                updated.set("Member", group("renamed"));
                run("UPDATE", updated);
                assertEquals("renamed", resource("Member").getPhysicalId());
                assertEquals("AWS::IAM::Group", resource("Member").getResourceType());
            }
            default -> assertEquals("delete", how);
        }
        if (!"delete".equals(how)) {
            assertEquals("UPDATE_COMPLETE", status());
        }
        Stack stack = stack();
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("ann", "team"), groups());
        assertEquals(Set.of("ann", "team"), users());
        assertTrue(hasEvent(stack, "Member", "DELETE_SKIPPED"));
    }

    /** The preview of the update cannot tell that the ARN it reads moves. */
    @ParameterizedTest
    @CsvSource({"true, UPDATE_COMPLETE", "false, UPDATE_ROLLBACK_COMPLETE"})
    void aSkippedResourceThatReadsWhatTheUpdateMovesIsMadeAnew(boolean succeeds, String ended) throws Exception {
        run("CREATE", clockAndReaders("/a/"));
        skipped("ann");
        iam.deleteGroup("team");

        ObjectNode updated = clockAndReaders("/b/");
        ObjectNode later = group(succeeds ? "later" : "not a name");
        later.put("DependsOn", "Reader");
        updated.set("Later", later);
        run("UPDATE", updated);

        Stack stack = stack();
        assertEquals(ended, status());
        assertTrue(hasEvent(stack, "Member", "DELETE_SKIPPED"));
        assertTrue(hasEvent(stack, "Reader", "UPDATE_COMPLETE"));
        assertEquals(succeeds, groups().contains("team"));
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("ann"), groups());
        assertEquals(Set.of("ann", "team"), users());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSkippedResourceOfAStackThatIsLeftFailedIsNeverDeleted(boolean updates) throws Exception {
        run("CREATE", resources("Member", group("team")));
        skipped("ann");
        ObjectNode failing = resources("Member", group("team"));
        failing.set("Later", group("not a name"));
        paused(failing);
        assertEquals("UPDATE_FAILED", status());

        Stack stack = stack();
        if (updates) {
            paused(resources("Member", group("renamed")));
            assertEquals("UPDATE_COMPLETE", status());
            assertEquals("renamed", resource("Member").getPhysicalId());
        }
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("ann", "team"), groups());
        assertEquals(Set.of("ann", "team"), users());
        assertTrue(hasEvent(stack, "Member", "DELETE_SKIPPED"));
    }

    private void paused(ObjectNode resources) throws Exception {
        String name = "paused-" + System.nanoTime();
        request(name, false, template(resources));
        execute(name, true);
    }

    private ObjectNode clockAndReaders(String path) {
        ObjectNode clock = group("clock");
        ((ObjectNode) clock.path("Properties")).put("Path", path);
        ObjectNode resources = resources("Clock", clock);
        resources.set("Member", groupUnder("team", "{\"Fn::GetAtt\": [\"Clock\", \"Arn\"]}"));
        resources.set("Reader", groupUnder("reader", "{\"Ref\": \"Member\"}"));
        return resources;
    }

    private ObjectNode groupUnder(String name, String value) {
        ObjectNode group = group(name);
        ((ObjectNode) group.path("Properties")).set("Path",
                mapper.readTree("{\"Fn::Join\": [\"\", [\"/\", " + value + ", \"/\"]]}"));
        return group;
    }

    /** As an earlier image left a resource whose type the update had changed, when its rollback skipped it. */
    private void skipped(String physicalId) {
        iam.createGroup("ann", "/");
        iam.createUser("ann", "/");
        StackResource member = resource("Member");
        member.setResourceType("AWS::IAM::User");
        member.setPhysicalId(physicalId);
        member.setStatus("UPDATE_COMPLETE");
        member.setStatusReason("Resource skipped during UpdateRollback");
        if ("ann".equals(physicalId)) {
            member.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, DISPLACED);
        }
    }

    private static boolean hasEvent(Stack stack, String logicalId, String status) {
        return stack.eventsSnapshot().stream().anyMatch(event -> logicalId.equals(event.getLogicalResourceId())
                && status.equals(event.getResourceStatus()));
    }

    private void leaveFailedWithTheUser(String name) throws Exception {
        ObjectNode failing = resources("Member", group("team"));
        failing.set("Later", group("not a name"));
        request("failing", false, template(failing));
        execute("failing", true);
        assertEquals("UPDATE_FAILED", status());

        iam.createUser(name, "/");
        StackResource member = resource("Member");
        member.setResourceType("AWS::IAM::User");
        member.setPhysicalId(name);
        member.setStatus("UPDATE_COMPLETE");
        member.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        member.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, DISPLACED);
        stack().setDeployedTemplateBody(template(resources("Member", user(name))).toString());
    }

    private void assertOnlyTheGroupIsTheStacks() throws Exception {
        assertEquals("team", resource("Member").getPhysicalId());
        assertEquals("AWS::IAM::Group", resource("Member").getResourceType());
        assertEquals(Set.of("team"), groups());
        assertEquals(Set.of("team"), users());
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), groups());
        assertEquals(Set.of("team"), users());
    }

    private void run(String kind, ObjectNode resources) throws Exception {
        CloudFormationServiceFixture.deploy(service, STACK, kind, template(resources).toString());
    }

    /** What UpdateStack does before it answers, or CreateChangeSet. */
    private ChangeSet request(String name, boolean changeSet, ObjectNode template) {
        return changeSet
                ? service.createChangeSetForRequest(STACK, name, "UPDATE", template.toString(), null, Map.of(),
                        List.of("CAPABILITY_AUTO_EXPAND", "CAPABILITY_NAMED_IAM"), List.of(), Map.of(), REGION)
                : service.createChangeSet(STACK, name, "UPDATE", template.toString(), null, Map.of(),
                        List.of("CAPABILITY_AUTO_EXPAND", "CAPABILITY_NAMED_IAM"), Map.of(), REGION);
    }

    private void execute(String name, boolean disablesRollback) throws Exception {
        service.executeChangeSetWithToken(STACK, name, REGION, disablesRollback, null).get(30, TimeUnit.SECONDS);
    }

    private ObjectNode template(ObjectNode resources) {
        ObjectNode template = mapper.createObjectNode();
        template.set("Resources", resources);
        return template;
    }

    private ObjectNode resources(String logicalId, ObjectNode resource) {
        ObjectNode resources = mapper.createObjectNode();
        resources.set(logicalId, resource);
        return resources;
    }

    private ObjectNode group(String name) {
        ObjectNode group = mapper.createObjectNode().put("Type", "AWS::IAM::Group");
        group.putObject("Properties").put("GroupName", name);
        return group;
    }

    private ObjectNode user(String name) {
        ObjectNode user = mapper.createObjectNode().put("Type", "AWS::IAM::User");
        user.putObject("Properties").put("UserName", name);
        return user;
    }

    private Set<String> users() {
        return iam.listUsers("/").stream().map(IamUser::getUserName).collect(Collectors.toSet());
    }

    private Set<String> groups() {
        return iam.listGroups("/").stream().map(IamGroup::getGroupName).collect(Collectors.toSet());
    }

    private Stack stack() {
        return CloudFormationServiceFixture.stack(service, STACK);
    }

    private String status() {
        return stack().getStatus();
    }

    private StackResource resource(String logicalId) {
        return stack().getResources().get(logicalId);
    }

    private IamService iam() {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        storage = StorageFactories.open(config, "memory");
        IamService iam = spy(new IamService(storage, config, new RegionResolver(REGION, ACCOUNT), Clock.systemUTC()));
        iam.createUser("team", "/");
        doThrow(new AwsException("ValidationError", "Not a name", 400)).when(iam).createGroup("not a name", "/");
        return iam;
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }
}
