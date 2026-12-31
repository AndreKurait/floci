package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityJsonHandler;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::Cognito::IdentityPool} and its role attachment over an identity pool service in memory. */
class CognitoIdentityPoolCfnProvisionerTest {

    private static final String POOL = "AWS::Cognito::IdentityPool";
    private static final String ROLES = "AWS::Cognito::IdentityPoolRoleAttachment";
    private static final String REGION = "us-east-1";
    private static final String BEFORE = "{'IdentityPoolName':'before','AllowUnauthenticatedIdentities':'true',"
            + "'AllowClassicFlow':true,'SupportedLoginProviders':{'graph.facebook.com':'1'},"
            + "'OpenIdConnectProviderARNs':['arn:oidc'],"
            + "'CognitoIdentityProviders':[{'ProviderName':'p','ClientId':'c','ServerSideTokenCheck':'true'}],"
            + "'IdentityPoolTags':[{'Key':'stage','Value':'old'},{'Key':'dropped','Value':'x'}]}";
    private static final String AFTER = "{'AllowUnauthenticatedIdentities':false,'SamlProviderARNs':['arn:saml'],"
            + "'DeveloperProviderName':'login.example','IdentityPoolTags':[{'Key':'stage','Value':'new'}]}";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private CognitoIdentityService pools;
    private CognitoIdentityPoolCfnProvisioner poolProvisioner;
    private CognitoIdentityPoolRolesCfnProvisioner rolesProvisioner;

    @BeforeEach
    void openService() {
        storage = StorageFactories.open(StorageFactories.config(directory, "000000000000"), "memory");
        pools = new CognitoIdentityService(storage, new RegionResolver(REGION, "000000000000"));
        poolProvisioner = new CognitoIdentityPoolCfnProvisioner(pools, CfnResourceAccesses.unchecked());
        rolesProvisioner = new CognitoIdentityPoolRolesCfnProvisioner(pools, CfnResourceAccesses.unchecked());
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aPoolHasTheSettingsOfItsTemplateAndIsDeleted() {
        StackResource resource = created(POOL, BEFORE);

        IdentityPool pool = pool(resource);
        assertEquals(json(("{'IdentityPoolId':'" + pool.getIdentityPoolId() + "','IdentityPoolName':'before',"
                + "'AllowUnauthenticatedIdentities':true,'AllowClassicFlow':true,"
                + "'SupportedLoginProviders':{'graph.facebook.com':'1'},'OpenIdConnectProviderARNs':['arn:oidc'],"
                + "'SamlProviderARNs':[],'IdentityPoolTags':{'stage':'old','dropped':'x'},'CognitoIdentityProviders':"
                + "[{'ProviderName':'p','ClientId':'c','ServerSideTokenCheck':true}]}").replace('\'', '"')),
                CognitoIdentityJsonHandler.identityPoolNode(pool));
        assertEquals("before", resource.getAttributes().get("Name"));
        assertEquals(resource.getPhysicalId(), resource.getAttributes().get("Id"));

        poolProvisioner.delete(POOL, resource.getPhysicalId(), REGION);
        assertEquals(List.of(), pools.listIdentityPools(null, null, REGION).identityPools());
        poolProvisioner.delete(POOL, resource.getPhysicalId(), REGION);
        poolProvisioner.delete(POOL, "Resource-0a1b2c3d", REGION);
    }

    @Test
    void anUpdateDropsWhatTheTemplateDropsAndARollbackPutsItBack() {
        StackResource resource = created(POOL, BEFORE);
        String id = resource.getPhysicalId();
        pools.tagResource(pool(resource).getArn(), Map.of("outside", "kept"), REGION);
        JsonNode before = CognitoIdentityJsonHandler.identityPoolNode(pool(resource));

        StackResource updated = updated(resource, BEFORE, AFTER);

        assertEquals(id, updated.getPhysicalId());
        IdentityPool pool = pool(updated);
        assertEquals("before", pool.getIdentityPoolName());
        assertFalse(pool.isAllowUnauthenticatedIdentities());
        assertNull(pool.getAllowClassicFlow());
        assertEquals(Map.of(), pool.getSupportedLoginProviders());
        assertEquals(List.of(), pool.getOpenIdConnectProviderArns());
        assertEquals(List.of(), pool.getCognitoIdentityProviders());
        assertEquals(List.of("arn:saml"), pool.getSamlProviderArns());
        assertEquals(Map.of("stage", "new", "outside", "kept"), pool.getIdentityPoolTags());

        assertTrue(poolProvisioner.rollbackUpdate(updated));
        IdentityPool restored = pool(updated);
        assertEquals("login.example", restored.getDeveloperProviderName());
        restored.setDeveloperProviderName(null);
        assertEquals(before, CognitoIdentityJsonHandler.identityPoolNode(restored));
    }

    @Test
    void anUpdateThatChangesNoPropertyWritesNothing() {
        StackResource resource = created(POOL, BEFORE);
        pools.tagResource(pool(resource).getArn(), Map.of("stage", "outside"), REGION);

        updated(resource, BEFORE, BEFORE);

        assertEquals("outside", pool(resource).getIdentityPoolTags().get("stage"));
    }

    @Test
    void anUpdateKeepsTheRolesOfThePool() {
        StackResource resource = created(POOL, BEFORE);
        created(ROLES, roles(resource, "'Roles':{'authenticated':'arn:a'}"));

        updated(resource, BEFORE, AFTER);

        assertEquals(Map.of("authenticated", "arn:a"), pool(resource).getRoles());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'IdentityPoolName':'a'} | ValidationError
            {'AllowUnauthenticatedIdentities':'maybe'} | ValidationError
            {'AllowUnauthenticatedIdentities':true,'CognitoIdentityProviders':[{'ProviderName':'p'}]} | ValidationError
            {'AllowUnauthenticatedIdentities':true,'SupportedLoginProviders':'graph.facebook.com'} | ValidationError
            {'AllowUnauthenticatedIdentities':true,'IdentityPoolName':'a/b'} | InvalidParameterException
            """)
    void aPoolThatIsNotValidIsNotMade(String properties, String code) {
        AwsException refused = assertThrows(AwsException.class, () -> created(POOL, properties));

        assertEquals(code, refused.getErrorCode());
        assertEquals(List.of(), pools.listIdentityPools(null, null, REGION).identityPools());
    }

    @Test
    void anAttachmentSetsTheRolesAndTakesThemOff() {
        StackResource pool = created(POOL, BEFORE);

        StackResource attachment = created(ROLES, roles(pool, "'Roles':{'authenticated':'arn:a'},'RoleMappings':{"
                + "'facebook':{'IdentityProvider':'graph.facebook.com','Type':'Token','AmbiguousRoleResolution':'Deny'},"
                + "'other':{'Type':'Token','AmbiguousRoleResolution':'Deny'}}"));

        assertEquals(pool.getPhysicalId(), attachment.getPhysicalId());
        assertEquals(Map.of("authenticated", "arn:a"), pool(pool).getRoles());
        String token = "{\"Type\":\"Token\",\"AmbiguousRoleResolution\":\"Deny\"}";
        assertEquals(json("{\"graph.facebook.com\":" + token + ",\"other\":" + token + "}"),
                pool(pool).getRoleMappings());

        rolesProvisioner.delete(ROLES, pool.getPhysicalId(), REGION);
        assertNoRoles(pool);
        poolProvisioner.delete(POOL, pool.getPhysicalId(), REGION);
        rolesProvisioner.delete(ROLES, pool.getPhysicalId(), REGION);
        rolesProvisioner.delete(ROLES, "Resource-0a1b2c3d", REGION);
    }

    @Test
    void anUpdateReplacesTheRolesAndARollbackPutsThemBack() {
        StackResource pool = created(POOL, BEFORE);
        String given = "'RoleMappings':{'other':{'Type':'Token','AmbiguousRoleResolution':'Deny'}}";
        String before = roles(pool, "'Roles':{'unauthenticated':'arn:a'}," + given);
        StackResource attachment = created(ROLES, before);
        // As the pool kept it before SetIdentityPoolRoles asked for AmbiguousRoleResolution.
        pool(pool).setRoleMappings(json("{\"other\":{\"Type\":\"Token\"}}"));

        StackResource updated = updated(attachment, before, roles(pool, "'Roles':{'authenticated':'arn:b'}"));

        assertEquals(Map.of("authenticated", "arn:b"), pool(pool).getRoles());
        assertTrue(pool(pool).getRoleMappings().isEmpty());
        assertTrue(rolesProvisioner.rollbackUpdate(updated));
        assertEquals(Map.of("unauthenticated", "arn:a"), pool(pool).getRoles());
        assertEquals(json("{\"other\":{\"Type\":\"Token\"}}"), pool(pool).getRoleMappings());
    }

    // Catches: a stack that cannot change the pool's roles, as its mapping was stored without AmbiguousRoleResolution.
    @Test
    void aMappingStoredWithoutAmbiguousRoleResolutionStaysBesideOtherChanges() {
        StackResource pool = created(POOL, BEFORE);
        StackResource attachment = created(ROLES, roles(pool, "'Roles':{'authenticated':'arn:a'}"));
        JsonNode stored = json("{\"other\":{\"Type\":\"Token\"}}");
        pool(pool).setRoleMappings(stored);
        String mapped = ",'RoleMappings':{'other':{'Type':'Token'}}";

        updated(attachment, roles(pool, "'Roles':{'authenticated':'arn:a'}" + mapped),
                roles(pool, "'Roles':{'authenticated':'arn:b'}" + mapped));

        assertEquals(Map.of("authenticated", "arn:b"), pool(pool).getRoles());
        assertEquals(stored, pool(pool).getRoleMappings());
    }

    @Test
    void anotherPoolReplacesTheAttachment() {
        StackResource first = created(POOL, BEFORE);
        StackResource second = created(POOL, BEFORE);
        String before = roles(first, "'Roles':{'authenticated':'arn:a'}");
        String after = roles(second, "'Roles':{'authenticated':'arn:a'}");
        StackResource attachment = created(ROLES, before);

        StackResource replaced = updated(attachment, before, after);
        assertEquals(second.getPhysicalId(), replaced.getPhysicalId());
        assertTrue(rolesProvisioner.rollbackUpdate(replaced));
        assertNoRoles(second);
        assertEquals(first.getPhysicalId(), replaced.getPhysicalId());
        assertEquals(Map.of("authenticated", "arn:a"), pool(first).getRoles());

        rolesProvisioner.completeUpdate(updated(replaced, before, after));
        assertNoRoles(first);
        assertEquals(Map.of("authenticated", "arn:a"), pool(second).getRoles());
    }

    @Test
    void thePoolsRolesAreNotTheStacksToOverwrite() {
        StackResource pool = created(POOL, BEFORE);
        pools.setIdentityPoolRoles(pool.getPhysicalId(), Map.of("authenticated", "arn:a"), null, REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> created(ROLES, roles(pool, "'Roles':{'authenticated':'arn:b'}")));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals(Map.of("authenticated", "arn:a"), pool(pool).getRoles());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'Roles':{'admin':'arn:a'} | InvalidParameterException
            'Roles':{'authenticated':['arn:a']} | ValidationError
            'Roles':'arn:a' | ValidationError
            'RoleMappings':{'a':{'Type':'Rules'}} | InvalidParameterException
            'RoleMappings':{'a':{'Type':'Token'}} | InvalidParameterException
            'RoleMappings':{'a':{'Type':'Token'},'b':{'Type':'Token','IdentityProvider':'a'}} | ValidationError
            """)
    void rolesThatAreNotValidAreNotSet(String properties, String code) {
        StackResource pool = created(POOL, BEFORE);

        AwsException refused = assertThrows(AwsException.class, () -> created(ROLES, roles(pool, properties)));

        assertEquals(code, refused.getErrorCode());
        assertNoRoles(pool);
    }

    private static String roles(StackResource pool, String properties) {
        return "{'IdentityPoolId':'" + pool.getPhysicalId() + "'," + properties + "}";
    }

    private void assertNoRoles(StackResource pool) {
        assertEquals(Map.of(), pool(pool).getRoles());
        assertTrue(pool(pool).getRoleMappings() == null || pool(pool).getRoleMappings().isEmpty());
    }

    private IdentityPool pool(StackResource resource) {
        return pools.describeIdentityPool(resource.getPhysicalId(), REGION);
    }

    private CfnResourceProvisioner provisioner(String type) {
        return POOL.equals(type) ? poolProvisioner : rolesProvisioner;
    }

    private StackResource created(String type, String properties) {
        StackResource resource = ProvisionContexts.resource(type, "Resource");
        provisioner(type).provision(resource, props(properties), standalone(null, null));
        return resource;
    }

    private StackResource updated(StackResource resource, String before, String after) {
        return provisionUpdate(provisioner(resource.getResourceType()), resource, props(after),
                standalone(resource.getPhysicalId(), props(before)));
    }

    private static JsonNode props(String properties) {
        return json(properties.replace('\'', '"'));
    }
}
