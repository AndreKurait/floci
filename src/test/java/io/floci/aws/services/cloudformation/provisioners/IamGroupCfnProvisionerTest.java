package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** {@code AWS::IAM::Group} and {@code AWS::IAM::UserToGroupAddition} over an IAM service in memory. */
class IamGroupCfnProvisionerTest {

    private static final String READ = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String AUDIT = "arn:aws:iam::aws:policy/SecurityAudit";
    private static final String OUTSIDE = "arn:aws:iam::aws:policy/job-function/ViewOnlyAccess";
    private static final String BEFORE = "{'GroupName':'team','Path':'/old/','ManagedPolicyArns':['" + READ
            + "'],'Policies':[" + inline("changed", "s3:Get*") + "," + inline("dropped", "sns:*") + "]}";
    private static final String AFTER = "{'GroupName':'team','ManagedPolicyArns':['" + AUDIT + "'],'Policies':["
            + inline("changed", "s3:Put*") + "," + inline("added", "sqs:*") + "]}";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private IamService iam;
    private IamGroupCfnProvisioner groups;
    private IamUserToGroupAdditionCfnProvisioner additions;

    @BeforeEach
    void openIam() {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        storage = StorageFactories.open(config, "memory");
        iam = new IamService(storage, config, new RegionResolver("us-east-1", "000000000000"), Clock.systemUTC());
        groups = new IamGroupCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));
        additions = new IamUserToGroupAdditionCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aGroupIsCreatedWithItsPoliciesAndDeletedWithAllOfThem() {
        StackResource group = createdGroup(BEFORE);

        assertEquals("team", group.getPhysicalId());
        assertEquals("arn:aws:iam::000000000000:group/old/team", group.getAttributes().get("Arn"));
        assertHolds("/old/", Set.of(READ), Map.of("changed", document("s3:Get*"), "dropped", document("sns:*")));

        iam.attachGroupPolicy("team", OUTSIDE);
        groups.delete("AWS::IAM::Group", "team", "us-east-1");
        assertEquals(List.of(), iam.listGroups("/"));
        groups.delete("AWS::IAM::Group", "team", "us-east-1");
    }

    @Test
    void aGroupWithoutANameGetsAGeneratedOneThatAnUpdateKeeps() {
        StackResource group = createdGroup("{}");
        assertTrue(group.getPhysicalId().startsWith("my-stack-Resource-"), group.getPhysicalId());

        StackResource updated = updated(groups, group, "{}", "{'Path':'/new/'}");

        assertEquals(group.getPhysicalId(), updated.getPhysicalId());
        assertEquals("/new/", iam.getGroup(group.getPhysicalId()).getPath());
    }

    @Test
    void anUpdateChangesWhatTheStackDeclaredAndARollbackPutsItBack() {
        StackResource group = createdGroup(BEFORE);
        iam.attachGroupPolicy("team", OUTSIDE);
        iam.putGroupPolicy("team", "outside", document("ec2:*"));

        StackResource updated = updated(groups, group, BEFORE, AFTER);

        assertEquals("arn:aws:iam::000000000000:group/team", updated.getAttributes().get("Arn"));
        assertHolds("/", Set.of(AUDIT, OUTSIDE), Map.of("changed", document("s3:Put*"), "added", document("sqs:*"),
                "outside", document("ec2:*")));
        assertTrue(groups.rollbackUpdate(updated));
        assertEquals("arn:aws:iam::000000000000:group/old/team", updated.getAttributes().get("Arn"));
        assertHolds("/old/", Set.of(READ, OUTSIDE), Map.of("changed", document("s3:Get*"),
                "dropped", document("sns:*"), "outside", document("ec2:*")));

        // What the stack owns is known again, so the next update drops it.
        updated(groups, updated, BEFORE, "{'GroupName':'team'}");
        assertHolds("/", Set.of(OUTSIDE), Map.of("outside", document("ec2:*")));
    }

    @Test
    void anUpdateThatFailsHalfwayLeavesTheGroupAsItWas() {
        StackResource group = createdGroup(BEFORE);
        String failing = AFTER.replace("sqs:*", "no action");

        assertEquals("CREATE_FAILED", updated(groups, group, BEFORE, failing).getStatus());

        assertHolds("/old/", Set.of(READ), Map.of("changed", document("s3:Get*"), "dropped", document("sns:*")));
    }

    /** An inline policy made by hand under a name that the failed update did not reach is not the stack's. */
    @Test
    void theUpdateAfterAFailedUndoTakesOffOnlyWhatTheFailedOneGave() {
        StackResource group = createdGroup(BEFORE);
        IamService refusing = spy(iam);
        doThrow(new AwsException("LimitExceeded", "refused", 409))
                .when(refusing).putGroupPolicy("team", "added", document("sqs:*"));
        doThrow(new AwsException("AccessDenied", "refused", 403)).when(refusing).detachGroupPolicy("team", AUDIT);
        StackResource failed = updated(new IamGroupCfnProvisioner(CfnResourceAccesses.uncheckedIam(refusing)), group,
                BEFORE, AFTER);
        assertEquals("CREATE_FAILED", failed.getStatus());
        assertHolds("/old/", Set.of(READ, AUDIT),
                Map.of("changed", document("s3:Get*"), "dropped", document("sns:*")));
        iam.putGroupPolicy("team", "added", document("ec2:*"));

        updated(groups, failed, BEFORE, "{'GroupName':'team'}");

        assertHolds("/", Set.of(), Map.of("added", document("ec2:*")));
    }

    /** A document from before IAM's check of it is put back as it was. */
    @Test
    void aRollbackPutsBackADocumentThatWouldBeRefusedToday() {
        StackResource group = createdGroup(BEFORE);
        iam.restoreGroupPolicy("team", "changed", document("no action"));

        assertTrue(groups.rollbackUpdate(updated(groups, group, BEFORE, AFTER)));

        assertHolds("/old/", Set.of(READ), Map.of("changed", document("no action"), "dropped", document("sns:*")));
    }

    @Test
    void aGroupWithUsersIsNotDeletedAndKeepsItsPolicies() {
        createdGroup(BEFORE);
        iam.createUser("ann", "/");
        iam.addUserToGroup("team", "ann");

        AwsException refused = assertThrows(AwsException.class,
                () -> groups.delete("AWS::IAM::Group", "team", "us-east-1"));

        assertEquals("DeleteConflict", refused.getErrorCode());
        assertHolds("/old/", Set.of(READ), Map.of("changed", document("s3:Get*"), "dropped", document("sns:*")));
    }

    @Test
    void aCreateThatFailsHalfwayLeavesNoGroup() {
        assertThrows(AwsException.class, () -> createdGroup(AFTER.replace("sqs:*", "no action")));

        assertEquals(List.of(), iam.listGroups("/"));
    }

    @Test
    void anotherNameReplacesTheGroup() {
        StackResource group = createdGroup(BEFORE);
        String renamed = BEFORE.replace("'team'", "'crew'");

        StackResource replaced = updated(groups, group, BEFORE, renamed);
        assertEquals("crew", replaced.getPhysicalId());
        assertTrue(groups.rollbackUpdate(replaced));
        assertEquals("team", replaced.getPhysicalId());
        assertEquals(List.of("team"), iam.listGroups("/").stream().map(IamGroup::getGroupName).toList());
        assertEquals("crew", updated(groups, replaced, BEFORE, renamed.replace("changed", "other")).getPhysicalId());

        StackResource committed = createdGroup(BEFORE.replace("'team'", "'third'"));
        committed = updated(groups, committed, BEFORE.replace("'team'", "'third'"), BEFORE.replace("'team'", "'last'"));
        groups.completeUpdate(committed);
        assertEquals(List.of("crew", "last", "team"),
                iam.listGroups("/").stream().map(IamGroup::getGroupName).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'Path':'no slash'} | ValidationError
            {'Policies':[{'PolicyName':'a'}]} | ValidationError
            {'Policies':[{'PolicyDocument':{'Version':'2012-10-17','Statement':[]}}]} | ValidationError
            {'ManagedPolicyArns':['arn:aws:iam::000000000000:policy/none']} | NoSuchEntity
            {'GroupName':'TAKEN'} | EntityAlreadyExists
            """)
    void whatIamRefusesCreatesNoGroup(String properties, String code) {
        iam.createGroup("taken", "/");

        AwsException refused = assertThrows(AwsException.class, () -> createdGroup(properties));

        assertEquals(code, refused.getErrorCode());
        assertEquals(1, iam.listGroups("/").size());
    }

    @Test
    void twoInlinePoliciesOfOneNameAreRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> createdGroup("{'GroupName':'team','Policies':["
                + inline("same", "s3:*") + "," + inline("same", "sns:*") + "]}"));

        assertEquals("Group team has more than one inline policy named same.", refused.getMessage());
    }

    @Test
    void usersAreAddedToTheGroupAndRemovedWithTheResource() {
        members("one", "outside");
        StackResource addition = createdAddition("{'GroupName':'one','Users':['ann','bob']}");

        assertTrue(addition.getPhysicalId().startsWith("my-stack-Resource-"), addition.getPhysicalId());
        assertEquals(List.of("outside", "ann", "bob"), iam.getGroup("one").getUserNames());
        assertEquals(List.of("one"), iam.getUser("ann").getGroupNames());

        iam.removeUserFromGroup("one", "bob");
        additions.delete(addition, "us-east-1");
        assertEquals(List.of("outside"), iam.getGroup("one").getUserNames());
    }

    @Test
    void anUpdateMovesTheUsersAndARollbackMovesThemBack() {
        members("one");
        members("two", "bob");
        String before = "{'GroupName':'one','Users':['ann','outside']}";
        StackResource addition = createdAddition(before);

        StackResource updated = updated(additions, addition, before, "{'GroupName':'two','Users':['ann','bob']}");

        assertEquals(addition.getPhysicalId(), updated.getPhysicalId());
        assertEquals(List.of(), iam.getGroup("one").getUserNames());
        assertEquals(List.of("bob", "ann"), iam.getGroup("two").getUserNames());
        assertTrue(additions.rollbackUpdate(updated));
        assertEquals(Set.of("ann", "outside"), Set.copyOf(iam.getGroup("one").getUserNames()));
        assertEquals(List.of("bob"), iam.getGroup("two").getUserNames(), "bob was a member before the update");

        additions.delete(updated, "us-east-1");
        assertEquals(List.of(), iam.getGroup("one").getUserNames());
    }

    /** A user is in ten groups at most: one the update moves from a group to another stays within them. */
    @Test
    void anUpdateMovesAUserOfTenGroupsFromOneToAnother() {
        members("one");
        members("two");
        for (int number = 1; number < 10; number++) {
            members("other" + number, "ann");
        }
        String before = "{'GroupName':'one','Users':['ann']}";
        StackResource addition = createdAddition(before);

        StackResource updated = updated(additions, addition, before, "{'GroupName':'two','Users':['ann']}");

        assertEquals(List.of("ann"), iam.getGroup("two").getUserNames());
        assertEquals(10, iam.getUser("ann").getGroupNames().size());
        assertTrue(additions.rollbackUpdate(updated));
        assertEquals(List.of("ann"), iam.getGroup("one").getUserNames());
        assertEquals(List.of(), iam.getGroup("two").getUserNames());
        assertEquals("LimitExceeded", assertThrows(AwsException.class,
                () -> createdAddition("{'GroupName':'two','Users':['ann']}")).getErrorCode());
    }

    @Test
    void anUnknownUserOrGroupLeavesNoMembership() {
        members("one");

        for (String properties : new String[] {"{'GroupName':'one','Users':['ann','nobody']}",
                "{'GroupName':'none','Users':['ann']}"}) {
            AwsException refused = assertThrows(AwsException.class, () -> createdAddition(properties));
            assertEquals("NoSuchEntity", refused.getErrorCode());
        }
        assertThrows(AwsException.class, () -> createdAddition("{'GroupName':'one'}"));
        assertEquals(List.of(), iam.getGroup("one").getUserNames());
    }

    private void members(String groupName, String... userNames) {
        iam.createGroup(groupName, "/");
        for (String user : new String[] {"ann", "bob", "outside"}) {
            if (iam.listUsers("/").stream().noneMatch(existing -> user.equals(existing.getUserName()))) {
                iam.createUser(user, "/");
            }
        }
        for (String user : userNames) {
            iam.addUserToGroup(groupName, user);
        }
    }

    private void assertHolds(String path, Set<String> managedArns, Map<String, String> inlinePolicies) {
        IamGroup group = iam.getGroup("team");
        assertEquals(path, group.getPath());
        assertEquals(managedArns, Set.copyOf(group.getAttachedPolicyArns()));
        assertEquals(inlinePolicies, group.getInlinePolicies());
    }

    private StackResource createdGroup(String properties) {
        return created(groups, "AWS::IAM::Group", properties);
    }

    private StackResource createdAddition(String properties) {
        return created(additions, "AWS::IAM::UserToGroupAddition", properties);
    }

    private static StackResource created(CfnResourceProvisioner provisioner, String type, String properties) {
        StackResource resource = ProvisionContexts.resource(type, "Resource");
        provisioner.provision(resource, props(properties), standalone(null, null));
        return resource;
    }

    private static StackResource updated(CfnResourceProvisioner provisioner, StackResource resource, String before,
                                         String after) {
        return provisionUpdate(provisioner, resource, props(after),
                standalone(resource.getPhysicalId(), props(before)));
    }

    private static JsonNode props(String properties) {
        return json(properties.replace('\'', '"'));
    }

    private static String inline(String name, String action) {
        return "{'PolicyName':'" + name + "','PolicyDocument':" + document(action) + "}";
    }

    private static String document(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\"}]}";
    }
}
