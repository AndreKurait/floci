package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * A failed update had added a resource that its rollback cannot delete. The rollback is done all the same, and the
 * stack keeps the resource until the next update or the delete of the stack has deleted it.
 */
class CfnUndeletedCreateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "undeleted";
    private static final String QUEUE = "AWS::SQS::Queue";
    private static final String POLICY = "AWS::IAM::Policy";
    private static final String GROUP = "AWS::Cognito::UserPoolGroup";
    private static final String ADDITION = "AWS::IAM::UserToGroupAddition";
    private static final String SNAPSHOT = "__FlociTestUpdateSnapshot";

    private static final List<String> ROLES = List.of("auditor", "reader", "writer");
    private static final List<String> USERS = List.of("ann", "ben");
    private static final String TRUST = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                                                     "Principal": {"Service": "ec2.amazonaws.com"}}]}""";

    @TempDir
    static Path directory;

    private StorageFactory storage;
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Set<String> queues = new TreeSet<>();
    /** The groups, each as its user pool and its name. */
    private final Set<String> groups = new TreeSet<>();
    /** The ARNs of the other resources that the last queue was made beside. */
    private Set<String> others = Set.of();
    private boolean mayDelete = true;
    private int failingDeletes;
    private boolean undoFails;
    private boolean writesOver;
    private boolean disablesRollback;
    private String addedType = QUEUE;
    /** The condition of the resource {@code Added}, or null for none. */
    private Boolean adds;
    private int created;
    private int changeSets;
    private final IamService iam = iam();
    private final CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(new Queues(), new Groups(),
                    new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)),
                    new IamUserToGroupAdditionCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)))),
            mock(CfnDynamicReferences.class), null,
            CfnResourceAccesses.enforcing(() -> """
                    {"Statement": [{"Effect": "Allow", "Resource": "*", "Action": "*"},
                                   {"Effect": "Deny", "Resource": "*", "Action": "%s"}]}"""
                    .formatted(mayDelete ? "none:None" : "sqs:DeleteQueue"))));

    @ParameterizedTest
    @CsvSource({"true, next", "true, again", "true, delete", "false, next", "false, again", "false, delete"})
    void theNextUpdateOrTheDeleteOfTheStackDeletesIt(boolean mayDelete, String then) throws Exception {
        run("CREATE", "Kept", "1");
        addAndFail(mayDelete);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(Set.of("Kept-1", "Added-2"), queues);
        StackResource added = resource("Added");
        assertEquals("DELETE_FAILED", added.getStatus());
        assertTrue(added.getStatusReason().contains(mayDelete ? "Not now" : refusalOf("sqs:DeleteQueue")),
                added.getStatusReason());
        assertEquals(List.of(added.getStatusReason()), service.describeStackEvents(STACK, REGION).stream()
                .filter(event -> "DELETE_FAILED".equals(event.getResourceStatus())
                        && "Added-2".equals(event.getPhysicalResourceId()))
                .map(StackEvent::getResourceStatusReason).toList());

        this.mayDelete = true;
        failingDeletes = 0;
        switch (then) {
            case "next" -> {
                run("UPDATE", "Kept", "2");
                assertEquals(Set.of("Kept-1"), queues);
            }
            case "again" -> {
                run("UPDATE", "Kept", "1", "Added", "1");
                assertEquals(Set.of("Kept-1", "Added-3"), queues);
                assertEquals("Added-3", resource("Added").getPhysicalId());
            }
            default -> {
                service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
                assertEquals(Set.of(), queues);
                return;
            }
        }
        assertEquals("UPDATE_COMPLETE", status());
    }

    /** The first try, as the update begins, fails. The resource is made anew, and the cleanup deletes the other one. */
    @Test
    void anUpdateThatCannotDeleteItAtOnceMakesTheResourceAnewAndDeletesItAfterwards() throws Exception {
        run("CREATE", "Kept", "1");
        addAndFail(true);

        failingDeletes = 1;
        run("UPDATE", "Kept", "1", "Added", "1");

        assertEquals("UPDATE_COMPLETE", status());
        assertEquals("Added-3", resource("Added").getPhysicalId());
        assertEquals("CREATE_COMPLETE", resource("Added").getStatus());
        assertEquals(Set.of("Kept-1", "Added-3"), queues);
        assertEquals(Set.of("Kept-1", "Added-2"), others);
    }

    /** Its create was rolled back, so the policy keeps it no more than one that the rollback deleted. */
    @ParameterizedTest
    @CsvSource({"0, delete", "0, next", "1, next"})
    void retainExceptOnCreateDoesNotKeepIt(int failingDeletes, String then) throws Exception {
        run("CREATE", "Kept", "1");
        this.failingDeletes = 1;
        ObjectNode added = mapper.createObjectNode().put("Type", QUEUE).put("DeletionPolicy", "RetainExceptOnCreate");
        added.putObject("Properties").put("VisibilityTimeout", "1");
        update(added, true);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(Set.of("Kept-1", "Added-2"), queues);

        this.failingDeletes = failingDeletes;
        if ("delete".equals(then)) {
            service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
            assertEquals(Set.of(), queues);
        } else {
            run("UPDATE", "Kept", "2");
            assertEquals(Set.of("Kept-1"), queues);
        }
    }

    @Test
    void anUpdateThatMadeTheResourceAnewAndFailedStillOwesTheDelete() throws Exception {
        run("CREATE", "Kept", "1");
        addAndFail(true);

        failingDeletes = 1;
        run("UPDATE", "Kept", "1", "Added", "1", "Failing", "fail");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(Set.of("Kept-1", "Added-2"), queues);
        assertEquals("Added-2", resource("Added").getPhysicalId());
        assertEquals("DELETE_FAILED", resource("Added").getStatus());

        failingDeletes = 2;
        run("UPDATE", "Kept", "1", "Added", "1", "Failing", "fail");
        assertEquals(Set.of("Kept-1", "Added-2", "Added-4"), queues);

        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), queues);
    }

    /** The resource stays as one whose create failed, which the next operation deletes with what it owes. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void anUpdateThatFailedWithRollbackDisabledLeavesTheDeleteToTheNextOne(int failingThen) throws Exception {
        run("CREATE", "Kept", "1");
        addAndFail(true);

        failingDeletes = 1;
        disablesRollback = true;
        run("UPDATE", "Kept", "1", "Added", "fail");
        assertEquals("UPDATE_FAILED", status());
        assertEquals("CREATE_FAILED", resource("Added").getStatus());
        assertEquals(Set.of("Kept-1", "Added-2"), queues);

        failingDeletes = failingThen;
        run("UPDATE", "Kept", "2");
        assertEquals("UPDATE_COMPLETE", status());
        assertEquals(Set.of("Kept-1"), queues);
        assertNull(resource("Added"));
    }

    /** It is no resource of the other type, so the update must neither change it as one nor forget it. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aResourceOfAnotherTypeTakesItsLogicalIdButNotItsDelete(int failingDeletes) throws Exception {
        run("CREATE", "Kept", "1");
        addAndFail(true);

        addedType = "AWS::SNS::Topic";
        this.failingDeletes = failingDeletes;
        run("UPDATE", "Kept", "1", "Added", "1");
        assertEquals("UPDATE_COMPLETE", status());
        assertEquals("AWS::SNS::Topic", resource("Added").getResourceType());
        assertEquals("Added-3", resource("Added").getPhysicalId());
        assertEquals(failingDeletes == 1 ? Set.of("Kept-1", "Added-3") : Set.of("Kept-1", "Added-2", "Added-3"),
                queues);

        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), queues);
    }

    /** Its physical ID is the name of the policy, which the new one has too, and its delete needs the principals. */
    @ParameterizedTest
    @CsvSource({"1, update", "2, delete", "2, next"})
    void aPolicyThatIsMadeAnewForOtherRolesIsTakenOffTheOnesBefore(int failingDeletes, String then) throws Exception {
        run("CREATE", "Kept", "1");
        this.failingDeletes = 1;
        update(policy("reads", "reader", "auditor"), true);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(Map.of("auditor", "reads", "reader", "reads"), rolePolicies());

        this.failingDeletes = failingDeletes;
        update(policy("changes", "auditor", "writer"), false);
        assertEquals("UPDATE_COMPLETE", status());
        Stack stored = mapper.readValue(mapper.writeValueAsString(
                service.describeStacks(STACK, REGION, ACCOUNT).getFirst()), Stack.class);
        assertEquals("update".equals(then) ? List.of() : List.of("reader\nauditor"),
                stored.undeletedResourcesSnapshot().stream()
                        .map(left -> left.getAttributes().get("InlineRoleTargets")).toList());
        if (!"update".equals(then)) {
            assertEquals(Map.of("auditor", "changes", "reader", "reads", "writer", "changes"), rolePolicies());
        }
        if ("delete".equals(then)) {
            service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
            assertEquals(Map.of(), rolePolicies());
            return;
        }
        if ("next".equals(then)) {
            update(policy("removes", "auditor", "writer"), false);
        }
        assertEquals(Map.of("auditor", "next".equals(then) ? "removes" : "changes",
                "writer", "next".equals(then) ? "removes" : "changes"), rolePolicies());
    }

    /** It finds its user in the group, so the delete of the other one has to leave that one there. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void anAdditionThatIsMadeAnewKeepsItsUserInTheGroup(int failingDeletes) throws Exception {
        run("CREATE", "Kept", "1");
        this.failingDeletes = 1;
        update(addition("ann", "ben"), true);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(Set.of("ann", "ben"), members());

        this.failingDeletes = failingDeletes;
        update(addition("ann"), false);
        assertEquals("UPDATE_COMPLETE", status());
        assertEquals(failingDeletes == 1 ? Set.of("ann") : Set.of("ann", "ben"), members());

        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), members());
    }

    /** A group of the same name is another one in another user pool, and the one there was in the same. */
    @ParameterizedTest
    @CsvSource({"first, first/admins", "second, second/admins"})
    void aNameIsTheSameResourceOnlyInTheSameParent(String poolThen, String left) throws Exception {
        run("CREATE", "Kept", "1");
        failingDeletes = 1;
        update(group("first"), true);
        assertEquals(Set.of("first/admins"), groups);

        failingDeletes = 1;
        update(group(poolThen), false);
        assertEquals("UPDATE_COMPLETE", status());
        assertEquals(Set.of(left), groups);

        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(), groups);
    }

    private ObjectNode policy(String action, String... roles) {
        ObjectNode policy = mapper.createObjectNode().put("Type", POLICY);
        ArrayNode names = policy.putObject("Properties").put("PolicyName", "access").putArray("Roles");
        List.of(roles).forEach(names::add);
        policy.withObject("/Properties/PolicyDocument").put("Version", "2012-10-17").putArray("Statement").addObject()
                .put("Effect", "Allow").put("Action", "s3:" + action).put("Resource", "*");
        return policy;
    }

    private ObjectNode addition(String... users) {
        ObjectNode addition = mapper.createObjectNode().put("Type", ADDITION);
        ArrayNode names = addition.putObject("Properties").put("GroupName", "team").putArray("Users");
        List.of(users).forEach(names::add);
        return addition;
    }

    private ObjectNode group(String pool) {
        ObjectNode group = mapper.createObjectNode().put("Type", GROUP);
        group.putObject("Properties").put("UserPoolId", pool).put("GroupName", "admins");
        return group;
    }

    private void update(ObjectNode added, boolean fails) throws Exception {
        ObjectNode template = template("Kept", "1");
        template.withObject("/Resources").set("Added", added);
        if (fails) {
            template.withObject("/Resources/Failing").put("Type", QUEUE).put("DependsOn", "Added")
                    .putObject("Properties").put("VisibilityTimeout", "fail");
        }
        execute(change("UPDATE", template));
    }

    /** With a condition, as the template of the stack names it all along then. */
    @Test
    void aChangeSetTakesAResourceThatOnlyHasItsDeleteLeftForOneNotCreatedYet() throws Exception {
        adds = false;
        run("CREATE", "Kept", "1", "Added", "1");
        adds = true;
        addAndFail(true);
        assertEquals("DELETE_FAILED", resource("Added").getStatus());

        assertEquals(List.of("Add Added"), changes("Kept", "1", "Added", "1"));
        adds = false;
        assertEquals(List.of(), changes("Kept", "1", "Added", "1"));
    }

    private List<String> changes(String... queues) {
        ChangeSet changeSet = service.describeChangeSet(STACK, change("UPDATE", queues), REGION);
        return service.computeChangeSetChanges(changeSet, REGION).stream()
                .map(change -> change.action() + " " + change.logicalResourceId()).toList();
    }

    /** One that is not back can use what the update added, which is deleted after it then. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aContinuedRollbackDeletesItOnceTheOthersAreBack(boolean deletesThen) throws Exception {
        run("CREATE", "Kept", "1");
        failingDeletes = 1;
        undoFails = true;
        run("UPDATE", "Kept", "2", "Added", "1", "Failing", "fail");
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        assertEquals("UPDATE_FAILED", resource("Kept").getStatus());
        assertEquals("UPDATE_FAILED", resource("Added").getStatus());
        assertEquals("Not now", resource("Added").getStatusReason());

        undoFails = false;
        failingDeletes = deletesThen ? 0 : 1;
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(30, TimeUnit.SECONDS);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertEquals(deletesThen ? Set.of("Kept-1") : Set.of("Kept-1", "Added-2"), queues);
        if (deletesThen) {
            assertNull(resource("Added"));
        } else {
            assertEquals("DELETE_FAILED", resource("Added").getStatus());
        }
    }

    /** What was there before the update is not as it was then, which is more than a new resource that stays. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theRollbackFailsWhileWhatTheCreateWroteOverIsNotBack(boolean mayDelete) throws Exception {
        run("CREATE", "Kept", "1");
        writesOver = true;
        addAndFail(mayDelete);
        assertEquals("UPDATE_ROLLBACK_FAILED", status());
        assertEquals("UPDATE_FAILED", resource("Added").getStatus());

        this.mayDelete = true;
        failingDeletes = 0;
        service.continueUpdateRollback(STACK, List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status());
        assertFalse(queues.contains("Added-2"));
    }

    private void addAndFail(boolean mayDelete) throws Exception {
        this.mayDelete = mayDelete;
        failingDeletes = 1;
        run("UPDATE", "Kept", "1", "Added", "1", "Failing", "fail");
    }

    /** @param queues logical IDs, each with its {@code VisibilityTimeout}, made one after the other */
    private void run(String kind, String... queues) throws Exception {
        execute(change(kind, queues));
    }

    private void execute(String name) throws Exception {
        service.executeChangeSetWithToken(STACK, name, REGION, disablesRollback, null).get(30, TimeUnit.SECONDS);
    }

    private String change(String kind, String... queues) {
        return change(kind, template(queues));
    }

    private ObjectNode template(String... queues) {
        ObjectNode template = mapper.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        for (int i = 0; i < queues.length; i += 2) {
            ObjectNode queue = resources.putObject(queues[i])
                    .put("Type", "Added".equals(queues[i]) ? addedType : QUEUE);
            queue.putObject("Properties").put("VisibilityTimeout", queues[i + 1]);
            if (i > 0) {
                queue.put("DependsOn", queues[i - 2]);
            }
            if (adds != null && "Added".equals(queues[i])) {
                queue.put("Condition", "Adds");
                template.withObject("/Conditions/Adds").putArray("Fn::Equals").add(adds.toString()).add("true");
            }
        }
        return template;
    }

    private String change(String kind, ObjectNode template) {
        String name = "change-" + ++changeSets;
        service.createChangeSet(STACK, name, kind, template.toString(), null, Map.of(), List.of(), Map.of(), REGION);
        return name;
    }

    /** The roles that have a policy, each with the action the one it has allows. */
    private Map<String, String> rolePolicies() {
        Map<String, String> actions = new TreeMap<>();
        for (String role : ROLES) {
            iam.getRole(role).getInlinePolicies().values().forEach(document -> actions.put(role,
                    JsonNodes.asText(mapper.readTree(document).at("/Statement/0/Action"))
                            .substring("s3:".length())));
        }
        return actions;
    }

    private Set<String> members() {
        return Set.copyOf(iam.getGroup("team").getUserNames());
    }

    private IamService iam() {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        storage = StorageFactories.open(config, "memory");
        IamService iam = spy(new IamService(storage, config, new RegionResolver(REGION, ACCOUNT), Clock.systemUTC()));
        Answer<Object> delete = call -> {
            if (failingDeletes-- > 0) {
                throw new AwsException("InternalFailure", "Not now", 500);
            }
            return call.callRealMethod();
        };
        doAnswer(delete).when(iam).deleteRolePolicy(anyString(), anyString());
        doAnswer(delete).when(iam).removeUserFromGroup(anyString(), anyString());
        iam.createGroup("team", "/");
        USERS.forEach(user -> iam.createUser(user, "/"));
        ROLES.forEach(role -> iam.createRole(role, "/", TRUST, null, 3600, Map.of()));
        return iam;
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    private String status() {
        return service.describeStacks(STACK, REGION, ACCOUNT).getFirst().getStatus();
    }

    private StackResource resource(String logicalId) {
        return service.describeStacks(STACK, REGION, ACCOUNT).getFirst().getResources().get(logicalId);
    }

    /** What a group is deleted by is its user pool, too. */
    private final class Groups implements CfnResourceProvisioner {

        private static final String POOL = "__FlociTestPool";

        @Override
        public Set<String> resourceTypes() {
            return Set.of(GROUP);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            resource.setPhysicalId(ctx.resolveOptional(properties, "GroupName"));
            resource.getAttributes().put(POOL, ctx.resolveOptional(properties, "UserPoolId"));
            groups.add(resource.getAttributes().get(POOL) + "/" + resource.getPhysicalId());
        }

        @Override
        public void delete(StackResource resource, String region) {
            if (failingDeletes-- > 0) {
                throw new AwsException("InternalFailure", "Not now", 500);
            }
            groups.remove(resource.getAttributes().get(POOL) + "/" + resource.getPhysicalId());
        }
    }

    private final class Queues implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return Set.of(QUEUE, "AWS::SNS::Topic");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if ("fail".equals(JsonNodes.asText(properties.path("VisibilityTimeout")))) {
                throw new AwsException("InternalFailure", "It failed", 500);
            }
            if (ctx.isUpdate()) {
                resource.getAttributes().put(SNAPSHOT, "before");
                return;
            }
            resource.setPhysicalId(resource.getLogicalId() + "-" + ++created);
            resource.getAttributes().put("Arn", resource.getPhysicalId());
            if (writesOver) {
                resource.getAttributes().put(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR, "{}");
            }
            queues.add(resource.getPhysicalId());
            others = CfnWrittenPolicy.peersOf(ctx, resource).stream().map(each -> each.get("Arn"))
                    .collect(Collectors.toSet());
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            if (undoFails) {
                throw new AwsException("InternalFailure", "Not back", 500);
            }
            resource.getAttributes().remove(SNAPSHOT);
            return true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            if (failingDeletes-- > 0) {
                throw new AwsException("InternalFailure", "Not now", 500);
            }
            queues.remove(physicalId);
        }
    }
}
