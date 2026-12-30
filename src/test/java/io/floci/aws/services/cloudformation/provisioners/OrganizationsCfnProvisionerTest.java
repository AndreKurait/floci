package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.CreateAccountStatus;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationPolicy;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.services.organizations.model.Root;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The Organizations CFN provisioner in isolation, with only {@link OrganizationsService} mocked.
 *
 * <p>The assertions name the exact {@code Fn::GetAtt} keys rather than just checking that
 * provisioning succeeded: an unmapped attribute silently resolves to the literal
 * {@code "LogicalId.Attr"}, so a status-only assertion cannot tell a wired type from an unwired one.
 */
class OrganizationsCfnProvisionerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ORG_ID = "o-abcdefghij";
    private static final String ROOT_ID = "r-ab12";
    private static final String OU_PATH = ORG_ID + "/" + ROOT_ID + "/ou-ab12-abcd1234/";
    private static final String ACCOUNT_PATH = ORG_ID + "/" + ROOT_ID + "/123456789012/";
    private static final String ACCOUNT_ID = "123456789012";
    private static final String BASE = "'AccountName':'Dev','Email':'dev@example.com'";
    private static final String TAGS_AB = "'Tags':[{'Key':'a','Value':'1'},{'Key':'b','Value':'2'}]";
    private static final String TAGS_AC = "'Tags':[{'Key':'a','Value':'1'},{'Key':'c','Value':'3'}]";

    private static final String TEMPLATE_TARGETS = "__FlociOrganizationsPolicyTargets";
    private final OrganizationsService organizations = mock(OrganizationsService.class);
    private final OrganizationsCfnProvisioner provisioner = new OrganizationsCfnProvisioner(organizations,
            new RegionResolver("us-east-1", ACCOUNT));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return new ProvisionContext(engine(), "us-east-1", ACCOUNT, "my-stack", priorPhysicalId);
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** An update of the account, from the template whose properties are {@code previous}. */
    private ProvisionContext update(String previous) throws Exception {
        return update(ACCOUNT_ID, previous);
    }

    private ProvisionContext update(String physicalId, String previous) throws Exception {
        return new ProvisionContext(engine(), "us-east-1", ACCOUNT, "my-stack", physicalId, event -> { },
                mapper.readTree(previous));
    }

    private CloudFormationTemplateEngine engine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();
        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node.isString() ? node.asString() : node.toString();
        });
        return engine;
    }

    private Organization organization(String featureSet) {
        Organization organization = new Organization();
        organization.setId(ORG_ID);
        organization.setArn("arn:aws:organizations::" + ACCOUNT + ":organization/" + ORG_ID);
        organization.setFeatureSet(featureSet);
        organization.setMasterAccountId(ACCOUNT);
        organization.setMasterAccountArn("arn:aws:organizations::" + ACCOUNT + ":account/" + ORG_ID + "/" + ACCOUNT);
        organization.setMasterAccountEmail("master@example.com");
        Root root = new Root();
        root.setId(ROOT_ID);
        root.setArn("arn:aws:organizations::" + ACCOUNT + ":root/" + ORG_ID + "/" + ROOT_ID);
        organization.setRoot(root);
        return organization;
    }

    // ──────────────────────────── Organization ────────────────────────────

    @Test
    void organizationSetsPhysicalIdAndEveryGetAttAttribute() {
        when(organizations.createOrganization(ACCOUNT, "ALL")).thenReturn(organization("ALL"));
        StackResource r = resource("AWS::Organizations::Organization", "Org");

        provisioner.provision(r, mapper.createObjectNode().put("FeatureSet", "ALL"), ctx());

        assertEquals(ACCOUNT, r.getPhysicalId());
        assertEquals(ORG_ID, r.getAttributes().get("Id"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":organization/" + ORG_ID,
                r.getAttributes().get("Arn"));
        assertEquals(ACCOUNT, r.getAttributes().get("ManagementAccountId"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":account/" + ORG_ID + "/" + ACCOUNT,
                r.getAttributes().get("ManagementAccountArn"));
        assertEquals("master@example.com", r.getAttributes().get("ManagementAccountEmail"));
        assertEquals(ROOT_ID, r.getAttributes().get("RootId"));
    }

    @Test
    void organizationUpdateLeavesAnAlreadyUpgradedOrganizationAlone() {
        when(organizations.describeOrganization(ACCOUNT)).thenReturn(organization("ALL"));
        StackResource r = resource("AWS::Organizations::Organization", "Org");
        r.setPhysicalId(ACCOUNT);

        provisioner.provision(r, mapper.createObjectNode().put("FeatureSet", "ALL"), ctx());

        verify(organizations, never()).enableAllFeatures(anyString());
    }

    /** AWS's handler has no call that changes the feature set, and reads a template without one as asking for ALL. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{'FeatureSet':'CONSOLIDATED_BILLING'} | {'FeatureSet':'ALL'}",
            "{'FeatureSet':'CONSOLIDATED_BILLING'} | {}",
            "{'FeatureSet':'ALL'} | {'FeatureSet':'CONSOLIDATED_BILLING'}",
            "{} | {'FeatureSet':'CONSOLIDATED_BILLING'}"})
    void anUpdateThatChangesTheFeatureSetIsRefused(String previous, String current) throws Exception {
        StackResource r = resource("AWS::Organizations::Organization", "Org");
        r.setPhysicalId(ACCOUNT);
        ProvisionContext update = update(ACCOUNT, previous.replace('\'', '"'));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, ProvisionContexts.props(current.replace('\'', '"')), update));

        assertEquals("Update between ALL and CONSOLIDATED_BILLING feature set mode is not supported.",
                refused.getMessage());
        verifyNoInteractions(organizations);
        assertTrue(provisioner.rollbackUpdate(r));
        verifyNoInteractions(organizations);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{} | {'FeatureSet':'ALL'}", "{'FeatureSet':'ALL'} | {}",
            "{'FeatureSet':'CONSOLIDATED_BILLING'} | {'FeatureSet':'CONSOLIDATED_BILLING'}"})
    void anUpdateThatKeepsTheFeatureSetChangesNothing(String previous, String current) throws Exception {
        when(organizations.describeOrganization(ACCOUNT)).thenReturn(organization("ALL"));
        StackResource r = resource("AWS::Organizations::Organization", "Org");
        r.setPhysicalId(ACCOUNT);

        provisioner.provision(r, ProvisionContexts.props(current.replace('\'', '"')),
                update(ACCOUNT, previous.replace('\'', '"')));

        assertEquals(ACCOUNT, r.getPhysicalId());
        assertEquals(ORG_ID, r.getAttributes().get("Id"));
        verify(organizations).describeOrganization(ACCOUNT);
        verifyNoMoreInteractions(organizations);
    }

    // ──────────────────────────── Organizational unit ────────────────────────────

    @Test
    void organizationalUnitSetsPhysicalIdAndGetAttAttributes() {
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-ab12-abcd1234");
        unit.setArn("arn:aws:organizations::" + ACCOUNT + ":ou/" + ORG_ID + "/ou-ab12-abcd1234");
        unit.setName("Workloads");
        when(organizations.createOrganizationalUnit(eq(ACCOUNT), eq(ROOT_ID), eq("Workloads"), any()))
                .thenReturn(unit);
        when(organizations.organizationPath(ACCOUNT, "ou-ab12-abcd1234")).thenReturn(OU_PATH);

        StackResource r = resource("AWS::Organizations::OrganizationalUnit", "Ou");
        ObjectNode props = mapper.createObjectNode().put("Name", "Workloads").put("ParentId", ROOT_ID);

        provisioner.provision(r, props, ctx());

        assertEquals("ou-ab12-abcd1234", r.getPhysicalId());
        assertEquals("ou-ab12-abcd1234", r.getAttributes().get("Id"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":ou/" + ORG_ID + "/ou-ab12-abcd1234",
                r.getAttributes().get("Arn"));
        assertEquals(OU_PATH, r.getAttributes().get("Path"));
    }

    @Test
    void anOuWhosePathLookupFailsStaysOwnedByTheStackForRollback() {
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-ab12-abcd1234");
        when(organizations.createOrganizationalUnit(eq(ACCOUNT), eq(ROOT_ID), eq("Workloads"), any()))
                .thenReturn(unit);
        when(organizations.organizationPath(ACCOUNT, "ou-ab12-abcd1234"))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "gone", 400));

        StackResource r = resource("AWS::Organizations::OrganizationalUnit", "Ou");
        ObjectNode props = mapper.createObjectNode().put("Name", "Workloads").put("ParentId", ROOT_ID);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        // The OU is a real member of the organization by then. CloudFormationService only deletes a
        // CREATE_FAILED resource carrying both markers, so losing either strands the OU.
        assertEquals("ou-ab12-abcd1234", r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void organizationalUnitUpdateRenamesInsteadOfCreating() {
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-ab12-abcd1234");
        unit.setArn("arn:aws:organizations::" + ACCOUNT + ":ou/" + ORG_ID + "/ou-ab12-abcd1234");
        unit.setName("Renamed");
        when(organizations.describeOrganizationalUnit(ACCOUNT, "ou-ab12-abcd1234")).thenReturn(unit);

        StackResource r = resource("AWS::Organizations::OrganizationalUnit", "Ou");
        r.setPhysicalId("ou-ab12-abcd1234");
        ObjectNode props = mapper.createObjectNode().put("Name", "Renamed").put("ParentId", ROOT_ID);

        provisioner.provision(r, props, ctx());

        verify(organizations).updateOrganizationalUnit(ACCOUNT, "ou-ab12-abcd1234", "Renamed");
        verify(organizations, never()).createOrganizationalUnit(anyString(), anyString(), anyString(), any());
        assertEquals("ou-ab12-abcd1234", r.getPhysicalId());
    }

    @Test
    void anUpdateWhosePathLookupFailsPutsTheUnitBack() throws Exception {
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-ab12-abcd1234");
        unit.setName("Workloads");
        when(organizations.describeOrganizationalUnit(ACCOUNT, unit.getId())).thenReturn(unit);
        when(organizations.organizationPath(ACCOUNT, unit.getId()))
                .thenThrow(new AwsException("ServiceException", "unavailable", 500));
        StackResource r = resource("AWS::Organizations::OrganizationalUnit", "Ou");
        r.setPhysicalId(unit.getId());
        ProvisionContext update = update(unit.getId(), "{\"Name\": \"Workloads\"}");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, ProvisionContexts.props("{\"Name\": \"Renamed\"}"), update));

        InOrder names = inOrder(organizations);
        names.verify(organizations).updateOrganizationalUnit(ACCOUNT, unit.getId(), "Renamed");
        names.verify(organizations).updateOrganizationalUnit(ACCOUNT, unit.getId(), "Workloads");
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    /** An update that puts the unit of the stack under another parent, which makes {@code replacement}. */
    private StackResource moveUnit(OrganizationalUnit replacement) {
        when(organizations.createOrganizationalUnit(ACCOUNT, "ou-ab12-parent22", "Workloads", null))
                .thenReturn(replacement);
        for (String id : List.of("ou-ab12-old11111", "ou-ab12-new22222")) {
            when(organizations.findManagementAccountForResource(id)).thenReturn(Optional.of(ACCOUNT));
        }
        StackResource previous = resource("AWS::Organizations::OrganizationalUnit", "Ou");
        previous.setPhysicalId("ou-ab12-old11111");
        previous.getAttributes().putAll(Map.of("Id", "ou-ab12-old11111", "Path", OU_PATH));
        JsonNode before = ProvisionContexts.props("""
                {"Name": "Workloads", "ParentId": "ou-ab12-parent11"}""");
        return ProvisionContexts.provisionUpdate(provisioner, previous, ProvisionContexts.props("""
                {"Name": "Workloads", "ParentId": "ou-ab12-parent22"}"""), new ProvisionContext(engine(), "us-east-1",
                ACCOUNT, "my-stack", "ou-ab12-old11111", event -> { }, before));
    }

    private static OrganizationalUnit replacement() {
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-ab12-new22222");
        unit.setArn("arn:new");
        return unit;
    }

    @Test
    void anotherParentReplacesTheUnitAndDeletesTheOldOneOnlyWhenTheUpdateIsThrough() {
        when(organizations.organizationPath(ACCOUNT, "ou-ab12-new22222")).thenReturn("new/path/");

        StackResource r = moveUnit(replacement());

        assertEquals("ou-ab12-new22222", r.getPhysicalId());
        assertEquals("ou-ab12-new22222", r.getAttributes().get("Id"));
        assertEquals("new/path/", r.getAttributes().get("Path"));
        verify(organizations, never()).updateOrganizationalUnit(anyString(), anyString(), anyString());
        verify(organizations, never()).deleteOrganizationalUnit(anyString(), anyString());

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-old11111");
        verify(organizations, never()).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-new22222");
    }

    @Test
    void aFailedStackUpdateKeepsTheOldUnitAndDeletesItsReplacement() {
        StackResource r = moveUnit(replacement());

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("ou-ab12-old11111", r.getPhysicalId());
        assertEquals("ou-ab12-old11111", r.getAttributes().get("Id"));
        assertEquals(OU_PATH, r.getAttributes().get("Path"));
        verify(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-new22222");
        verify(organizations, never()).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-old11111");
    }

    @Test
    void aReplacementThatFailsAfterItWasMadeIsDeletedAtOnce() {
        when(organizations.organizationPath(ACCOUNT, "ou-ab12-new22222"))
                .thenThrow(new AwsException("AWSOrganizationsNotInUseException", "gone", 400));

        StackResource r = moveUnit(replacement());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-new22222");
        verify(organizations, never()).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-old11111");
    }

    // ──────────────────────────── Account ────────────────────────────

    private OrganizationAccount account(String parentId) {
        OrganizationAccount account = new OrganizationAccount();
        account.setId("123456789012");
        account.setArn("arn:aws:organizations::" + ACCOUNT + ":account/" + ORG_ID + "/123456789012");
        account.setName("Dev");
        account.setEmail("dev@example.com");
        account.setStatus("ACTIVE");
        account.setJoinedMethod("CREATED");
        account.setJoinedTimestamp(Instant.parse("2026-08-23T00:00:00Z"));
        account.setParentId(parentId);
        return account;
    }

    @Test
    void accountSetsPhysicalIdAndEveryGetAttAttribute() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setId("car-abcd1234");
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), eq("dev@example.com"), eq("Dev"), any(), isNull(), eq(false)))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(account(ROOT_ID));
        when(organizations.organizationPath(ACCOUNT, "123456789012")).thenReturn(ACCOUNT_PATH);

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");

        provisioner.provision(r, props, ctx());

        assertEquals("123456789012", r.getPhysicalId());
        assertEquals("123456789012", r.getAttributes().get("AccountId"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":account/" + ORG_ID + "/123456789012",
                r.getAttributes().get("Arn"));
        assertEquals("ACTIVE", r.getAttributes().get("Status"));
        assertEquals("ACTIVE", r.getAttributes().get("State"));
        assertEquals("CREATED", r.getAttributes().get("JoinedMethod"));
        assertEquals("2026-08-23T00:00:00Z", r.getAttributes().get("JoinedTimestamp"));
        assertEquals(ACCOUNT_PATH, r.getAttributes().get("Paths"));
        assertEquals(mapper.createArrayNode().add(ACCOUNT_PATH), provisioner.attributeValue(
                r.getResourceType(), "Paths", ACCOUNT_PATH));
    }

    @Test
    void theAccountsAccessRoleGetsTheNameTheTemplateGives() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(ACCOUNT, "dev@example.com", "Dev", null, "StackAdmin", false))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(account(ROOT_ID));

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        provisioner.provision(r, mapper.createObjectNode().put("AccountName", "Dev").put("Email", "dev@example.com")
                .put("RoleName", "StackAdmin"), ctx());

        assertEquals("123456789012", r.getPhysicalId());
    }

    /** Organizations has no call that changes them, and AWS's handler refuses each before it changes anything. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{'AccountName':'Dev','Email':'dev@example.com','RoleName':'Other','ParentIds':['ou-ab12-abcd1234']}",
            "{'AccountName':'Dev','Email':'dev@example.com'}",
            "{'AccountName':'Renamed','Email':'dev@example.com','RoleName':'StackAdmin'}",
            "{'AccountName':'Dev','Email':'other@example.com','RoleName':'StackAdmin'}"})
    void anUpdateThatChangesTheRoleNameNameOrEmailIsRefused(String changed) throws Exception {
        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId("123456789012");
        ProvisionContext update = ProvisionContexts.update("us-east-1", ACCOUNT, "my-stack", "123456789012",
                "{\"AccountName\":\"Dev\",\"Email\":\"dev@example.com\",\"RoleName\":\"StackAdmin\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, ProvisionContexts.props(changed.replace('\'', '"')), update));

        assertEquals("ValidationError", refused.getErrorCode());
        verifyNoInteractions(organizations);
    }

    @Test
    void anUpdateThatKeepsTheRoleNameLeavesTheAccountInPlace() throws Exception {
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(account(ROOT_ID));
        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId("123456789012");
        String same = "{\"AccountName\":\"Dev\",\"Email\":\"dev@example.com\",\"RoleName\":\"StackAdmin\"}";

        provisioner.provision(r, ProvisionContexts.props(same),
                ProvisionContexts.update("us-east-1", ACCOUNT, "my-stack", "123456789012", same));

        assertEquals("123456789012", r.getPhysicalId());
        verify(organizations, never()).createAccount(any(), any(), any(), any(), any(), anyBoolean());
    }

    /** Runs an update of the account from the previous template to the current one, in the stack's own context. */
    private StackResource updateAccount(String previous, String current) throws Exception {
        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId(ACCOUNT_ID);
        provisioner.provision(r, ProvisionContexts.props(("{" + current + "}").replace('\'', '"')),
                update(("{" + previous + "}").replace('\'', '"')));
        return r;
    }

    @Test
    void anUpdateThatDropsTheTagsRemovesTheTagsOfTheTemplate() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account(ROOT_ID));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(
                Map.of("a", "1", "b", "2", "outside", "3"));

        updateAccount(BASE + "," + TAGS_AB, BASE);

        verify(organizations).untagResource(ACCOUNT, ACCOUNT_ID, List.of("a", "b"));
        verify(organizations, never()).tagResource(anyString(), anyString(), any());
    }

    @Test
    void anUpdateOfATemplateThatNeverDeclaredTagsLeavesTheTagsAlone() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account(ROOT_ID));

        updateAccount(BASE, BASE);

        verify(organizations, never()).listTagsForResource(anyString(), anyString());
        verify(organizations, never()).untagResource(anyString(), anyString(), any());
        verify(organizations, never()).tagResource(anyString(), anyString(), any());
    }

    @Test
    void anUpdateThatChangesTheTagsUntagsWhatWasDroppedAndTagsWhatIsDeclared() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account(ROOT_ID));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(
                Map.of("a", "1", "b", "2", "outside", "3"));

        updateAccount(BASE + "," + TAGS_AB, BASE + "," + TAGS_AC);

        verify(organizations).untagResource(ACCOUNT, ACCOUNT_ID, List.of("b"));
        verify(organizations).tagResource(ACCOUNT, ACCOUNT_ID, Map.of("a", "1", "c", "3"));
    }

    @Test
    void anUpdateThatChangesTheParentMovesTheAccountFromTheOneItIsIn() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account("ou-ab12-one11111"));

        updateAccount(BASE + ",'ParentIds':['ou-ab12-one11111']", BASE + ",'ParentIds':['ou-ab12-two22222']");

        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-one11111", "ou-ab12-two22222");
    }

    @Test
    void anUpdateThatDropsTheParentIdsMovesTheAccountToTheRoot() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account("ou-ab12-one11111"));
        when(organizations.describeOrganization(ACCOUNT)).thenReturn(organization("ALL"));

        updateAccount(BASE + ",'ParentIds':['ou-ab12-one11111']", BASE);

        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-one11111", ROOT_ID);
    }

    @Test
    void anUpdateThatDropsTheParentIdsOfAnAccountInTheRootMovesNothing() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account(ROOT_ID));
        when(organizations.describeOrganization(ACCOUNT)).thenReturn(organization("ALL"));

        StackResource r = updateAccount(BASE + ",'ParentIds':['ou-ab12-one11111']", BASE);

        verify(organizations, never()).moveAccount(anyString(), anyString(), anyString(), anyString());
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateThatChangesNothingTouchesNeitherTheTagsNorTheParent() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account("ou-ab12-one11111"));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(
                Map.of("a", "1", "b", "2", "outside", "3"));
        String same = BASE + ",'ParentIds':['ou-ab12-one11111']," + TAGS_AB;

        StackResource r = updateAccount(same, same);

        verify(organizations, never()).moveAccount(anyString(), anyString(), anyString(), anyString());
        verify(organizations, never()).untagResource(anyString(), anyString(), any());
        verify(organizations, never()).tagResource(anyString(), anyString(), any());
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aFailedStackUpdatePutsTheParentAndTheTagsOfAnUpdatedAccountBack() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(
                account("ou-ab12-one11111"), account("ou-ab12-two22222"));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(
                Map.of("a", "1", "b", "2"), Map.of("a", "1", "b", "2"), Map.of("a", "1", "c", "3"));

        StackResource r = updateAccount(BASE + ",'ParentIds':['ou-ab12-one11111']," + TAGS_AB,
                BASE + ",'ParentIds':['ou-ab12-two22222']," + TAGS_AC);
        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-one11111", "ou-ab12-two22222");

        boolean restored = provisioner.rollbackUpdate(r);

        assertTrue(restored);
        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-two22222", "ou-ab12-one11111");
        verify(organizations).untagResource(ACCOUNT, ACCOUNT_ID, List.of("c"));
        verify(organizations).tagResource(ACCOUNT, ACCOUNT_ID, Map.of("a", "1", "b", "2"));
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aStepThatFailsAfterTheMovePutsTheAccountBackBeforeTheFailurePropagates() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(
                account("ou-ab12-one11111"), account("ou-ab12-two22222"));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(Map.of("a", "1", "b", "2"));
        doThrow(new AwsException("ConstraintViolationException", "too many tags", 400)).doNothing()
                .when(organizations).tagResource(anyString(), anyString(), any());

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId(ACCOUNT_ID);
        String previous = ("{" + BASE + ",'ParentIds':['ou-ab12-one11111']," + TAGS_AB + "}").replace('\'', '"');
        String current = ("{" + BASE + ",'ParentIds':['ou-ab12-two22222']," + TAGS_AC + "}").replace('\'', '"');
        ProvisionContext update = update(previous);

        assertThrows(AwsException.class, () -> provisioner.provision(r, ProvisionContexts.props(current), update));

        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-two22222", "ou-ab12-one11111");
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
        assertNull(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void anUpdateWhosePathLookupFailsPutsTheAccountBack() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(
                account("ou-ab12-one11111"), account("ou-ab12-two22222"));
        when(organizations.organizationPath(ACCOUNT, ACCOUNT_ID))
                .thenThrow(new AwsException("ServiceException", "unavailable", 500));

        assertThrows(AwsException.class, () -> updateAccount(BASE + ",'ParentIds':['ou-ab12-one11111']",
                BASE + ",'ParentIds':['ou-ab12-two22222']"));

        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-one11111", "ou-ab12-two22222");
        verify(organizations).moveAccount(ACCOUNT, ACCOUNT_ID, "ou-ab12-two22222", "ou-ab12-one11111");
    }

    @Test
    void anUndoThatFailsKeepsTheSnapshotAndTheReasonForAContinueUpdateRollback() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(
                account("ou-ab12-one11111"), account("ou-ab12-two22222"));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(Map.of("a", "1", "b", "2"));
        doThrow(new AwsException("ConstraintViolationException", "too many tags", 400))
                .when(organizations).tagResource(anyString(), anyString(), any());
        doNothing().doThrow(new AwsException("ServiceException", "unavailable", 500))
                .when(organizations).moveAccount(anyString(), anyString(), anyString(), anyString());

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId(ACCOUNT_ID);
        String previous = ("{" + BASE + ",'ParentIds':['ou-ab12-one11111']," + TAGS_AB + "}").replace('\'', '"');
        String current = ("{" + BASE + ",'ParentIds':['ou-ab12-two22222']," + TAGS_AC + "}").replace('\'', '"');
        ProvisionContext update = update(previous);

        assertThrows(AwsException.class, () -> provisioner.provision(r, ProvisionContexts.props(current), update));

        String snapshot = r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR);
        assertTrue(snapshot != null && snapshot.contains("ou-ab12-one11111"));
        assertTrue(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        StackResource restoredPrevious = resource("AWS::Organizations::Account", "Dev");
        provisioner.mergeFailedUpdateResourceTracking(restoredPrevious, r);
        assertEquals(snapshot, restoredPrevious.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
        restoredPrevious.setStatus("UPDATE_FAILED");
        assertTrue(provisioner.requiresUpdateRecovery(restoredPrevious));
    }

    @Test
    void anAccountNoUpdateChangedIsReportedAsRestoredWithoutAnyCall() {
        StackResource r = resource("AWS::Organizations::Account", "Dev");
        r.setPhysicalId(ACCOUNT_ID);

        assertTrue(provisioner.rollbackUpdate(r));

        verifyNoInteractions(organizations);
    }

    /** A key the template looks up outside the stack reads the same in both templates once it changed there. */
    @Test
    void anUpdateRemovesTheTagTheLastDeploymentGaveTheAccount() throws Exception {
        when(organizations.describeAccount(ACCOUNT, ACCOUNT_ID)).thenReturn(account(ROOT_ID));
        when(organizations.listTagsForResource(ACCOUNT, ACCOUNT_ID)).thenReturn(Map.of(), Map.of(),
                Map.of("a", "1", "b", "2"));
        StackResource r = updateAccount(BASE, BASE + "," + TAGS_AB);
        clearInvocations(organizations);

        String current = ("{" + BASE + "," + TAGS_AC + "}").replace('\'', '"');
        provisioner.provision(r, ProvisionContexts.props(current), update(current));

        verify(organizations).untagResource(ACCOUNT, ACCOUNT_ID, List.of("b"));
        verify(organizations).tagResource(ACCOUNT, ACCOUNT_ID, Map.of("a", "1", "c", "3"));
    }

    @Test
    void aFailedStackUpdatePutsTheContentAndTheTagsOfAResourcePolicyBack() throws Exception {
        stubPutResourcePolicy();
        when(organizations.listTagsForResource(ACCOUNT, "rp-abcd1234")).thenReturn(Map.of("a", "1", "outside", "3"));
        StackResource r = resource("AWS::Organizations::ResourcePolicy", "Rp");
        r.setPhysicalId("rp-abcd1234");
        provisioner.provision(r, ProvisionContexts.props("""
                {"Content": {"Version": "2012-10-17"}, "Tags": [{"Key": "b", "Value": "2"}]}"""),
                update("rp-abcd1234", "{\"Content\": {}, \"Tags\": [{\"Key\": \"a\", \"Value\": \"1\"}]}"));
        verify(organizations).putResourcePolicy(ACCOUNT, "{\"Version\":\"2012-10-17\"}", null);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(organizations).putResourcePolicy(ACCOUNT, "{}", null);
        verify(organizations).untagResource(ACCOUNT, "rp-abcd1234", List.of("b"));
        verify(organizations).tagResource(ACCOUNT, "rp-abcd1234", Map.of("a", "1"));
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aClosedAccountsStateGetAttIsClosed() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), eq("dev@example.com"), eq("Dev"), any(), isNull(), eq(false)))
                .thenReturn(status);
        OrganizationAccount closed = account(ROOT_ID);
        closed.setStatus("SUSPENDED");
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(closed);

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        provisioner.provision(r, mapper.createObjectNode().put("AccountName", "Dev").put("Email", "dev@example.com"),
                ctx());

        assertEquals("SUSPENDED", r.getAttributes().get("Status"));
        assertEquals("CLOSED", r.getAttributes().get("State"));
    }

    @Test
    void accountPathsNameTheParentTheAccountWasMovedInto() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), anyString(), anyString(), any(), isNull(), eq(false)))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012"))
                .thenReturn(account(ROOT_ID), account("ou-ab12-abcd1234"));
        when(organizations.organizationPath(ACCOUNT, "123456789012")).thenReturn(OU_PATH + "123456789012/");

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");
        props.putArray("ParentIds").add("ou-ab12-abcd1234");

        provisioner.provision(r, props, ctx());

        // Accounts are always created under the root and moved afterwards, so reading the path
        // before the move would publish the root path for an account that no longer lives there.
        InOrder order = inOrder(organizations);
        order.verify(organizations).moveAccount(ACCOUNT, "123456789012", ROOT_ID, "ou-ab12-abcd1234");
        order.verify(organizations).organizationPath(ACCOUNT, "123456789012");
        assertEquals(OU_PATH + "123456789012/", r.getAttributes().get("Paths"));
    }

    @Test
    void accountWithParentIdsIsMovedOutOfTheRoot() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), anyString(), anyString(), any(), isNull(), eq(false)))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012"))
                .thenReturn(account(ROOT_ID), account("ou-ab12-abcd1234"));

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");
        props.putArray("ParentIds").add("ou-ab12-abcd1234");

        provisioner.provision(r, props, ctx());

        verify(organizations).moveAccount(ACCOUNT, "123456789012", ROOT_ID, "ou-ab12-abcd1234");
    }

    @Test
    void accountAlreadyInTheRequestedParentIsNotMoved() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), anyString(), anyString(), any(), isNull(), eq(false)))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(account("ou-ab12-abcd1234"));

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");
        props.putArray("ParentIds").add("ou-ab12-abcd1234");

        provisioner.provision(r, props, ctx());

        verify(organizations, never()).moveAccount(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anAccountThatFailsToMoveStillCarriesItsPhysicalIdForRollback() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("SUCCEEDED");
        status.setAccountId("123456789012");
        when(organizations.createAccount(eq(ACCOUNT), anyString(), anyString(), any(), isNull(), eq(false)))
                .thenReturn(status);
        when(organizations.describeAccount(ACCOUNT, "123456789012")).thenReturn(account(ROOT_ID));
        // A ParentIds entry pointing at an OU that isn't there — a broken Ref or a stale literal.
        doThrow(new AwsException("DestinationParentNotFoundException", "no such parent", 400))
                .when(organizations).moveAccount(anyString(), anyString(), anyString(), anyString());

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");
        props.putArray("ParentIds").add("ou-ab12-missing1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        // CreateAccount already succeeded, so the account is a real member of the organization.
        // Without the physical id, CloudFormation's rollback has nothing to call delete() with and
        // the account is stranded outside the stack.
        assertEquals("123456789012", r.getPhysicalId());
    }

    @Test
    void aPolicyThatFailsToAttachStillCarriesItsPhysicalIdForRollback() {
        when(organizations.createPolicy(eq(ACCOUNT), anyString(), any(), anyString(), anyString(), any()))
                .thenReturn(policy());
        doThrow(new AwsException("TargetNotFoundException", "no such target", 400))
                .when(organizations).attachPolicy(anyString(), anyString(), anyString());

        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        ObjectNode props = mapper.createObjectNode()
                .put("Name", "scp").put("Type", "SERVICE_CONTROL_POLICY").put("Content", "{}");
        props.putArray("TargetIds").add("ou-ab12-missing1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("p-abcd1234", r.getPhysicalId());
    }

    @Test
    void aFailedCreateAccountFailsTheResource() {
        CreateAccountStatus status = new CreateAccountStatus();
        status.setState("FAILED");
        status.setFailureReason("EMAIL_ALREADY_EXISTS");
        when(organizations.createAccount(eq(ACCOUNT), anyString(), anyString(), any(), isNull(), eq(false)))
                .thenReturn(status);

        StackResource r = resource("AWS::Organizations::Account", "Dev");
        ObjectNode props = mapper.createObjectNode()
                .put("AccountName", "Dev").put("Email", "dev@example.com");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ConstraintViolationException", error.getErrorCode());
    }

    // ──────────────────────────── Policy ────────────────────────────

    private OrganizationPolicy policy(String... targets) {
        OrganizationPolicy policy = new OrganizationPolicy();
        policy.setId("p-abcd1234");
        policy.setArn("arn:aws:organizations::" + ACCOUNT + ":policy/" + ORG_ID
                + "/service_control_policy/p-abcd1234");
        policy.setName("DenyEc2");
        policy.setType("SERVICE_CONTROL_POLICY");
        policy.getTargets().addAll(List.of(targets));
        return policy;
    }

    @Test
    void policySetsPhysicalIdAndGetAttAttributesAndAttachesTargets() {
        when(organizations.createPolicy(eq(ACCOUNT), anyString(), any(), eq("DenyEc2"),
                eq("SERVICE_CONTROL_POLICY"), any())).thenReturn(policy());

        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        ObjectNode props = mapper.createObjectNode()
                .put("Name", "DenyEc2").put("Type", "SERVICE_CONTROL_POLICY");
        props.putObject("Content").put("Version", "2012-10-17");
        props.putArray("TargetIds").add(ROOT_ID);

        provisioner.provision(r, props, ctx());

        assertEquals("p-abcd1234", r.getPhysicalId());
        assertEquals("p-abcd1234", r.getAttributes().get("Id"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":policy/" + ORG_ID
                + "/service_control_policy/p-abcd1234", r.getAttributes().get("Arn"));
        assertEquals("false", r.getAttributes().get("AwsManaged"));
        verify(organizations).attachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
    }

    @Test
    void policyContentGivenAsAnInlineObjectIsSerializedForTheService() {
        when(organizations.createPolicy(eq(ACCOUNT), eq("{\"Version\":\"2012-10-17\"}"), any(),
                anyString(), anyString(), any())).thenReturn(policy());

        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        ObjectNode props = mapper.createObjectNode()
                .put("Name", "DenyEc2").put("Type", "SERVICE_CONTROL_POLICY");
        props.putObject("Content").put("Version", "2012-10-17");

        provisioner.provision(r, props, ctx());

        verify(organizations).createPolicy(ACCOUNT, "{\"Version\":\"2012-10-17\"}", "",
                "DenyEc2", "SERVICE_CONTROL_POLICY", null);
    }

    // Catches: a description that stays on the policy once the template no longer has it, one that an update of the
    // name takes off, and a rollback that leaves the policy without the one it had.
    @Test
    void policyUpdateEmptiesADroppedDescriptionAndLeavesOneItDoesNotName() throws Exception {
        String described = policyProperties("DenyEc2", "Deny EC2");
        String plain = policyProperties("DenyEc2", null);
        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        r.setPhysicalId("p-abcd1234");
        OrganizationPolicy held = policy();
        held.setDescription("Deny EC2");
        held.setContent("{}");
        when(organizations.describePolicy(ACCOUNT, "p-abcd1234")).thenReturn(held);

        provisioner.provision(r, mapper.readTree(plain), update("p-abcd1234", described));
        verify(organizations).updatePolicy(ACCOUNT, "p-abcd1234", null, "", null);
        provisioner.rollbackUpdate(r);
        verify(organizations).updatePolicy(ACCOUNT, "p-abcd1234", "DenyEc2", "Deny EC2", "{}");

        provisioner.provision(r, mapper.readTree(policyProperties("Renamed", null)), update("p-abcd1234", plain));
        verify(organizations).updatePolicy(ACCOUNT, "p-abcd1234", "Renamed", null, null);
    }

    private static String policyProperties(String name, String description) {
        return "{\"Name\": \"" + name + "\", \"Type\": \"SERVICE_CONTROL_POLICY\", \"Content\": {}"
                + (description == null ? "}" : ", \"Description\": \"" + description + "\"}");
    }

    @Test
    void policyUpdateAttachesNewTargetsAndDetachesDroppedOnes() throws Exception {
        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        updateTargets(r, List.of(ROOT_ID, "ou-ab12-stale111", "ou-ab12-outside1"),
                List.of(ROOT_ID, "ou-ab12-stale111", "ou-ab12-taken111"),
                List.of(ROOT_ID, "ou-ab12-newone11", "ou-ab12-taken111"));

        verify(organizations).attachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-newone11");
        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-stale111");
        verify(organizations, times(1)).attachPolicy(anyString(), anyString(), anyString());
        verify(organizations, times(1)).detachPolicy(anyString(), anyString(), anyString());
    }

    @Test
    void aFailedStackUpdatePutsBackOnlyTheTargetsItChanged() throws Exception {
        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        updateTargets(r, List.of(ROOT_ID, "ou-ab12-outside1"), List.of(ROOT_ID), List.of("ou-ab12-newone11"));
        when(organizations.listTargetsForPolicy(ACCOUNT, "p-abcd1234")).thenReturn(List.of(
                new OrganizationsService.PolicyTarget("ou-ab12-newone11", "arn:new", "New", "ORGANIZATIONAL_UNIT"),
                new OrganizationsService.PolicyTarget("ou-ab12-outside1", "arn:ou", "Outside", "ORGANIZATIONAL_UNIT"),
                new OrganizationsService.PolicyTarget("ou-ab12-since111", "arn:late", "Late", "ORGANIZATIONAL_UNIT")));
        clearInvocations(organizations);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(organizations).attachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-newone11");
        verify(organizations, times(1)).attachPolicy(anyString(), anyString(), anyString());
        verify(organizations, times(1)).detachPolicy(anyString(), anyString(), anyString());
    }

    /** A stored one has every target and tag the policy had, and not what its update changed. */
    @Test
    void anOlderSnapshotPutsBackEveryTargetAndTagThePolicyHad() {
        StackResource r = attachedPolicy();
        r.getAttributes().put(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR, """
                {"caller": "%s", "tags": {"a": "1"}, "name": "n", "content": "{}",
                 "targets": ["%s", "ou-ab12-before11"]}""".formatted(ACCOUNT, ROOT_ID));
        when(organizations.listTagsForResource(ACCOUNT, "p-abcd1234")).thenReturn(Map.of("b", "2"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(organizations).attachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-before11");
        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-outside1");
        verify(organizations, times(1)).attachPolicy(anyString(), anyString(), anyString());
        verify(organizations, times(1)).detachPolicy(anyString(), anyString(), anyString());
        verify(organizations).untagResource(ACCOUNT, "p-abcd1234", List.of("b"));
        verify(organizations).tagResource(ACCOUNT, "p-abcd1234", Map.of("a", "1"));
        assertNull(r.getAttributes().get(CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR));
    }

    /** A target the template looks up outside the stack reads the same in both templates once it changed there. */
    @Test
    void policyUpdateDetachesTheTargetTheLastDeploymentAttached() throws Exception {
        StackResource r = resource("AWS::Organizations::Policy", "Scp");
        updateTargets(r, List.of(), List.of(), List.of(ROOT_ID));
        clearInvocations(organizations);
        when(organizations.describePolicy(ACCOUNT, "p-abcd1234")).thenReturn(policy(ROOT_ID));
        JsonNode props = mapper.readTree("""
                {"Name": "DenyEc2", "Type": "SERVICE_CONTROL_POLICY", "Content": "{}",
                 "TargetIds": ["ou-ab12-newone11"]}""");
        // The engine keeps what the template looked up, and says that it moved.
        PropertyChanges moved = PropertyChanges.between("AWS::Organizations::Policy", true, props, props)
                .withMoved(change -> change.name().equals("TargetIds"));

        provisioner.provision(r, props, new ProvisionContext(engine(), "us-east-1", ACCOUNT, "my-stack",
                "p-abcd1234", event -> { }, props, moved));

        verify(organizations).attachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-newone11");
        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
    }

    /** Updates a policy that is on the {@code live} targets, from a template that names {@code previous}. */
    private void updateTargets(StackResource r, List<String> live, List<String> previous, List<String> desired)
            throws Exception {
        when(organizations.describePolicy(ACCOUNT, "p-abcd1234")).thenReturn(policy(live.toArray(String[]::new)));
        r.setPhysicalId("p-abcd1234");
        String properties = "{\"Name\": \"DenyEc2\", \"Type\": \"SERVICE_CONTROL_POLICY\", \"Content\": \"{}\","
                + " \"TargetIds\": %s}";
        provisioner.provision(r, mapper.readTree(properties.formatted(mapper.valueToTree(desired))),
                update("p-abcd1234", properties.formatted(mapper.valueToTree(previous))));
    }

    /** An update that changes the type of a policy the template puts on the root, which makes another policy. */
    private StackResource changePolicyType() {
        OrganizationPolicy made = policy();
        made.setId("p-new22222");
        made.setArn("arn:new");
        when(organizations.createPolicy(eq(ACCOUNT), anyString(), any(), anyString(), eq("TAG_POLICY"), any()))
                .thenReturn(made);
        when(organizations.listTargetsForPolicy(ACCOUNT, "p-abcd1234")).thenReturn(List.of(
                new OrganizationsService.PolicyTarget(ROOT_ID, "arn:root", "Root", "ROOT"),
                new OrganizationsService.PolicyTarget("ou-ab12-outside1", "arn:ou", "Outside", "ORGANIZATIONAL_UNIT")));
        when(organizations.listTargetsForPolicy(ACCOUNT, "p-new22222")).thenReturn(List.of(
                new OrganizationsService.PolicyTarget(ROOT_ID, "arn:root", "Root", "ROOT")));
        for (String id : List.of("p-abcd1234", "p-new22222")) {
            when(organizations.findManagementAccountForResource(id)).thenReturn(Optional.of(ACCOUNT));
        }
        StackResource previous = resource("AWS::Organizations::Policy", "Policy");
        previous.setPhysicalId("p-abcd1234");
        previous.getAttributes().putAll(Map.of("Id", "p-abcd1234", "Arn", "arn:old"));
        String properties = "{\"Name\": \"n\", \"Type\": \"%s\", \"Content\": \"{}\", \"TargetIds\": [\"" + ROOT_ID
                + "\"]}";
        return ProvisionContexts.provisionUpdate(provisioner, previous,
                ProvisionContexts.props(properties.formatted("TAG_POLICY")), new ProvisionContext(engine(),
                        "us-east-1", ACCOUNT, "my-stack", "p-abcd1234", event -> { },
                        ProvisionContexts.props(properties.formatted("SERVICE_CONTROL_POLICY"))));
    }

    @Test
    void anotherTypeReplacesThePolicyAndTakesTheOldOneOffTheTargetsOfTheTemplateOnly() {
        StackResource r = changePolicyType();

        assertEquals("p-new22222", r.getPhysicalId());
        assertEquals("arn:new", r.getAttributes().get("Arn"));
        verify(organizations).attachPolicy(ACCOUNT, "p-new22222", ROOT_ID);
        verify(organizations, never()).updatePolicy(anyString(), anyString(), any(), any(), any());
        verify(organizations, never()).detachPolicy(anyString(), anyString(), anyString());

        provisioner.completeUpdate(r);

        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
        verify(organizations, never()).detachPolicy(ACCOUNT, "p-abcd1234", "ou-ab12-outside1");
        verify(organizations).deletePolicy(ACCOUNT, "p-abcd1234");
        verify(organizations, never()).deletePolicy(ACCOUNT, "p-new22222");
        provisioner.clearUpdate(r);
        assertEquals("{\"p-new22222\":[\"" + ROOT_ID + "\"]}",
                r.getAttributes().get(TEMPLATE_TARGETS));
    }

    @Test
    void aFailedStackUpdateKeepsTheOldPolicyAndDeletesItsReplacement() {
        StackResource r = changePolicyType();

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("p-abcd1234", r.getPhysicalId());
        assertEquals("arn:old", r.getAttributes().get("Arn"));
        verify(organizations).detachPolicy(ACCOUNT, "p-new22222", ROOT_ID);
        verify(organizations).deletePolicy(ACCOUNT, "p-new22222");
        verify(organizations, never()).detachPolicy(eq(ACCOUNT), eq("p-abcd1234"), anyString());
        verify(organizations, never()).deletePolicy(ACCOUNT, "p-abcd1234");
    }

    /** It is deleted by the next update instead, which knows the targets it has to take it off. */
    @Test
    void aReplacementThatCouldNotBeDeletedIsTakenOffItsTargetsLater() {
        doThrow(new AwsException("ServiceException", "unavailable", 500)).when(organizations)
                .attachPolicy(ACCOUNT, "p-new22222", ROOT_ID);
        doThrow(new AwsException("ServiceException", "unavailable", 500)).doNothing().when(organizations)
                .deletePolicy(ACCOUNT, "p-new22222");
        StackResource attempted = changePolicyType();
        assertEquals("CREATE_FAILED", attempted.getStatus());
        StackResource previous = resource("AWS::Organizations::Policy", "Policy");
        previous.setPhysicalId("p-abcd1234");
        clearInvocations(organizations);

        ReplacementCleanup.mergeDisplaced(previous, attempted);
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        provisioner.completeUpdate(previous);

        verify(organizations).detachPolicy(ACCOUNT, "p-new22222", ROOT_ID);
        verify(organizations).deletePolicy(ACCOUNT, "p-new22222");
        verify(organizations, never()).detachPolicy(eq(ACCOUNT), eq("p-abcd1234"), anyString());
        provisioner.clearUpdate(previous);
        assertEquals("{\"p-abcd1234\":[\"" + ROOT_ID + "\"]}", previous.getAttributes().get(TEMPLATE_TARGETS));
    }

    // ──────────────────────────── Resource policy ────────────────────────────

    private void stubPutResourcePolicy() {
        OrganizationsService.ResourcePolicyView policy = new OrganizationsService.ResourcePolicyView("rp-abcd1234",
                "arn:aws:organizations::" + ACCOUNT + ":resourcepolicy/" + ORG_ID + "/rp-abcd1234", "{}", Map.of());
        when(organizations.putResourcePolicy(eq(ACCOUNT), anyString(), any())).thenReturn(policy);
        when(organizations.describeResourcePolicy(ACCOUNT)).thenReturn(policy);
    }

    @Test
    void resourcePolicySetsPhysicalIdAndGetAttAttributes() {
        stubPutResourcePolicy();

        StackResource r = resource("AWS::Organizations::ResourcePolicy", "Rp");
        ObjectNode props = mapper.createObjectNode();
        props.putObject("Content").put("Version", "2012-10-17");

        provisioner.provision(r, props, ctx());

        assertEquals("rp-abcd1234", r.getPhysicalId());
        assertEquals("rp-abcd1234", r.getAttributes().get("Id"));
        assertEquals("arn:aws:organizations::" + ACCOUNT + ":resourcepolicy/" + ORG_ID + "/rp-abcd1234",
                r.getAttributes().get("Arn"));
    }

    @Test
    void resourcePolicyCreatePassesItsTagsToPut() {
        stubPutResourcePolicy();

        StackResource r = resource("AWS::Organizations::ResourcePolicy", "Rp");
        ObjectNode props = mapper.createObjectNode();
        props.putObject("Content").put("Version", "2012-10-17");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        provisioner.provision(r, props, ctx());

        verify(organizations).putResourcePolicy(eq(ACCOUNT), anyString(), eq(Map.of("env", "test")));
        verify(organizations, never()).tagResource(anyString(), anyString(), any());
        verify(organizations, never()).untagResource(anyString(), anyString(), any());
    }

    @Test
    void resourcePolicyUpdateConvergesTagsThroughTagAndUntagResource() throws Exception {
        stubPutResourcePolicy();
        when(organizations.listTagsForResource(ACCOUNT, "rp-abcd1234"))
                .thenReturn(Map.of("env", "test", "owner", "platform", "outside", "kept"));

        StackResource r = resource("AWS::Organizations::ResourcePolicy", "Rp");
        r.setPhysicalId("rp-abcd1234");
        ObjectNode props = mapper.createObjectNode();
        props.putObject("Content").put("Version", "2012-10-17");
        // env changes, owner is dropped and team is added.
        props.putArray("Tags")
                .add(mapper.createObjectNode().put("Key", "env").put("Value", "prod"))
                .add(mapper.createObjectNode().put("Key", "team").put("Value", "red"));

        provisioner.provision(r, props, update("rp-abcd1234", """
                {"Content": {"Version": "2008-10-17"}, "Tags": [{"Key": "env", "Value": "test"},
                 {"Key": "owner", "Value": "platform"}]}"""));

        // PutResourcePolicy applies Tags only when it creates the policy, so an update leaves them out.
        verify(organizations).putResourcePolicy(eq(ACCOUNT), anyString(), isNull());
        verify(organizations).untagResource(ACCOUNT, "rp-abcd1234", List.of("owner"));
        verify(organizations).tagResource(ACCOUNT, "rp-abcd1234", Map.of("env", "prod", "team", "red"));
    }

    @Test
    void resourcePolicyUpdateWithUnchangedTagsRemovesNone() {
        stubPutResourcePolicy();
        when(organizations.listTagsForResource(ACCOUNT, "rp-abcd1234")).thenReturn(Map.of("env", "test"));

        StackResource r = resource("AWS::Organizations::ResourcePolicy", "Rp");
        r.setPhysicalId("rp-abcd1234");
        ObjectNode props = mapper.createObjectNode();
        props.putObject("Content").put("Version", "2012-10-17");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        provisioner.provision(r, props, ctx("rp-abcd1234"));

        verify(organizations).putResourcePolicy(eq(ACCOUNT), anyString(), isNull());
        verify(organizations, never()).untagResource(anyString(), anyString(), any());
    }

    // ──────────────────────────── Delete ────────────────────────────

    @Test
    void deleteAsksAsTheCaller() {
        when(organizations.findManagementAccountForResource("ou-ab12-abcd1234"))
                .thenReturn(Optional.of("111111111111"));

        provisioner.delete("AWS::Organizations::OrganizationalUnit", "ou-ab12-abcd1234", "us-east-1");

        verify(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-abcd1234");
    }

    @Test
    void deletingAPolicyTakesItOffTheTargetsOfTheTemplateFirst() {
        StackResource r = attachedPolicy();
        r.getAttributes().put(TEMPLATE_TARGETS, "{\"p-abcd1234\":[\"" + ROOT_ID + "\",\"ou-ab12-gone1111\"]}");
        doThrow(new AwsException("PolicyInUseException", "still attached", 400))
                .when(organizations).deletePolicy(ACCOUNT, "p-abcd1234");

        assertEquals("PolicyInUseException",
                assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1")).getErrorCode());

        verify(organizations).detachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
        verify(organizations, times(1)).detachPolicy(anyString(), anyString(), anyString());
        assertEquals("[{\"PolicyId\":\"p-abcd1234\",\"TargetId\":\"" + ROOT_ID + "\"}]",
                provisioner.deleteRequests(r, "us-east-1").get("organizations:DetachPolicy").toString());
    }

    /** One from before its targets were recorded has them from its template, unless that looks them up elsewhere. */
    @ParameterizedTest
    @CsvSource({ROOT_ID + ",1", "{{resolve:ssm:/target}},0"})
    void aPolicyWithoutRecordedTargetsHasThoseOfItsTemplate(String target, int detached) {
        StackResource r = attachedPolicy();
        assertTrue(provisioner.requiresOwnershipRecovery(r));
        provisioner.recoverOwnership(r, mapper.createObjectNode().set("TargetIds",
                mapper.createArrayNode().add(target)), ctx("p-abcd1234"));
        assertEquals(detached == 0, provisioner.requiresOwnershipRecovery(r));

        provisioner.delete(r, "us-east-1");

        verify(organizations, times(detached)).detachPolicy(ACCOUNT, "p-abcd1234", ROOT_ID);
        verify(organizations, times(detached)).detachPolicy(anyString(), anyString(), anyString());
        verify(organizations).deletePolicy(ACCOUNT, "p-abcd1234");
    }

    /** A policy that is attached to the root and to a unit. */
    private StackResource attachedPolicy() {
        when(organizations.findManagementAccountForResource("p-abcd1234")).thenReturn(Optional.of(ACCOUNT));
        when(organizations.listTargetsForPolicy(ACCOUNT, "p-abcd1234")).thenReturn(List.of(
                new OrganizationsService.PolicyTarget(ROOT_ID, "arn:root", "Root", "ROOT"),
                new OrganizationsService.PolicyTarget("ou-ab12-outside1", "arn:ou", "Outside", "ORGANIZATIONAL_UNIT")));
        StackResource r = resource("AWS::Organizations::Policy", "Policy");
        r.setPhysicalId("p-abcd1234");
        return r;
    }

    @Test
    void deletingAnAlreadyGoneResourceIsANoOp() {
        when(organizations.findManagementAccountForResource("ou-ab12-abcd1234")).thenReturn(Optional.empty());

        provisioner.delete("AWS::Organizations::OrganizationalUnit", "ou-ab12-abcd1234", "us-east-1");

        verify(organizations).findManagementAccountForResource("ou-ab12-abcd1234");
        verifyNoMoreInteractions(organizations);
    }

    @Test
    void deleteToleratesAResourceThatDisappearedBetweenLookupAndDelete() {
        when(organizations.findManagementAccountForResource("ou-ab12-abcd1234"))
                .thenReturn(Optional.of(ACCOUNT));
        Mockito.doThrow(new AwsException("OrganizationalUnitNotFoundException", "gone", 400))
                .when(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-abcd1234");

        provisioner.delete("AWS::Organizations::OrganizationalUnit", "ou-ab12-abcd1234", "us-east-1");
    }

    @Test
    void deleteRethrowsARealFailure() {
        when(organizations.findManagementAccountForResource("ou-ab12-abcd1234"))
                .thenReturn(Optional.of(ACCOUNT));
        Mockito.doThrow(new AwsException("OrganizationalUnitNotEmptyException", "busy", 400))
                .when(organizations).deleteOrganizationalUnit(ACCOUNT, "ou-ab12-abcd1234");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.delete(
                "AWS::Organizations::OrganizationalUnit", "ou-ab12-abcd1234", "us-east-1"));
        assertEquals("OrganizationalUnitNotEmptyException", error.getErrorCode());
    }

    @Test
    void everyRegistrySchemaTypeIsServed() {
        assertEquals(Set.of(
                        "AWS::Organizations::Organization",
                        "AWS::Organizations::OrganizationalUnit",
                        "AWS::Organizations::Account",
                        "AWS::Organizations::Policy",
                        "AWS::Organizations::ResourcePolicy"),
                provisioner.resourceTypes());
    }
}
