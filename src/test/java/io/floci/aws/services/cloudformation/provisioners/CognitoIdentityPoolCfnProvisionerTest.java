package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Identity pools and the maps of their principal tags, provisioned into a real identity pool service. */
class CognitoIdentityPoolCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String POOL = "AWS::Cognito::IdentityPool";
    private static final String CLAIMS = "AWS::Cognito::IdentityPoolPrincipalTag";
    private static final String OLD = """
            {"IdentityPoolName":"old","AllowUnauthenticatedIdentities":true,"AllowClassicFlow":true,
             "DeveloperProviderName":"login.example","SupportedLoginProviders":{"graph.facebook.com":"123"},
             "CognitoIdentityProviders":[{"ProviderName":"cognito-idp.us-east-1.amazonaws.com/us-east-1_a",
               "ClientId":"client","ServerSideTokenCheck":"true"}],
             "IdentityPoolTags":[{"Key":"team","Value":"a"},{"Key":"stage","Value":"old"}]}""";
    private static final String NEW = """
            {"AllowUnauthenticatedIdentities":"false","OpenIdConnectProviderARNs":["arn:oidc"],
             "SamlProviderARNs":["arn:saml"],"IdentityPoolTags":[{"Key":"stage","Value":"new"}]}""";
    private static final String TEAM = """
            {"IdentityPoolId":"%s","IdentityProviderName":"a.example","PrincipalTags":{"team":"aud"}}""";
    private static final String DEFAULTS = """
            {"IdentityPoolId":"%s","IdentityProviderName":"%s","UseDefaults":true}""";

    private final CognitoIdentityService pools = new CognitoIdentityService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(), mock(CognitoService.class),
            Clock.systemUTC());
    private final CfnResourceProvisioner ofPools = new CognitoIdentityPoolCfnProvisioner(pools);
    private final CfnResourceProvisioner ofClaims = new CognitoIdentityPoolPrincipalTagCfnProvisioner(pools);

    @Test
    void anUpdateResetsWhatTheTemplateLeavesOutAndItsRollbackPutsThePoolBack() {
        StackResource created = provisioned(POOL, OLD);
        String id = created.getPhysicalId();
        String before = shape(id);
        assertEquals("old", created.getAttributes().get("Name"));
        assertTrue(pools.describeIdentityPool(id, REGION).getCognitoIdentityProviders().getFirst()
                .isServerSideTokenCheck());
        tag(id, "hand", "made");

        StackResource updated = updated(created, OLD, NEW);

        assertEquals(id, updated.getPhysicalId());
        IdentityPool pool = pools.describeIdentityPool(id, REGION);
        assertEquals(List.of("old", "login.example"),
                List.of(pool.getIdentityPoolName(), pool.getDeveloperProviderName()), "what can't be left out stays");
        assertEquals(List.of(false, false),
                List.of(pool.isAllowUnauthenticatedIdentities(), pool.isAllowClassicFlow()));
        assertEquals(List.of(Map.of(), List.of(), List.of("arn:oidc"), List.of("arn:saml")),
                List.of(pool.getSupportedLoginProviders(), pool.getCognitoIdentityProviders(),
                        pool.getOpenIdConnectProviderArns(), pool.getSamlProviderArns()));
        assertEquals(Map.of("stage", "new", "hand", "made"), pool.getIdentityPoolTags());

        tag(id, "hand", "later");
        ofPools.rollbackUpdate(updated);

        assertEquals(Map.of("team", "a", "stage", "old", "hand", "later"),
                pools.describeIdentityPool(id, REGION).getIdentityPoolTags());
        pools.untagResource(pools.describeIdentityPool(id, REGION).getArn(), List.of("hand"), REGION);
        assertEquals(before, shape(id));
        assertEquals(created.getAttributes(), updated.getAttributes());
    }

    @Test
    void anUpdateThePoolServiceRefusesChangesNothing() {
        StackResource created = provisioned(POOL, OLD);
        String before = shape(created.getPhysicalId());

        StackResource failed = updated(created, OLD, OLD.replace("\"old\"", "\"no/slash\""));
        ofPools.rollbackUpdate(failed);

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals(before, shape(created.getPhysicalId()));
    }

    /** As AWS's evaluation suite records it: a Name in the template is not applied. */
    @Test
    void aPoolWithoutANameIsNamedAfterItsLogicalId() {
        StackResource created = provisioned(POOL,
                "{\"AllowUnauthenticatedIdentities\":true,\"Name\":\"planted\"}");

        String name = created.getAttributes().get("Name");
        assertTrue(name.matches("Logical_[0-9a-zA-Z]{12}"), name);
        assertEquals(name, pools.describeIdentityPool(created.getPhysicalId(), REGION).getIdentityPoolName());
        assertEquals(created.getPhysicalId(), created.getAttributes().get("Id"));

        StackResource longest = provisioned("L".repeat(255), POOL, "{\"AllowUnauthenticatedIdentities\":true}");
        assertEquals(128, longest.getAttributes().get("Name").length());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"IdentityPoolName":"pool"} | InvalidRequest \
            | Model validation failed (#: required key [AllowUnauthenticatedIdentities] not found)
            {"AllowUnauthenticatedIdentities":true,"CognitoIdentityProviders":[{"ProviderName":"p"}]} | InvalidRequest \
            | Model validation failed (#/CognitoIdentityProviders/0: required key [ClientId] not found)
            {"AllowUnauthenticatedIdentities":true,"IdentityPoolName":"no/slash"} | InvalidParameterException \
            | IdentityPoolName must be 1-128 characters matching [\\w\\s+=,.@-]+.
            {"AllowUnauthenticatedIdentities":true,"Id":"us-east-1:mine"} | InvalidRequest \
            | Id is a ReadOnly property which cannot be specified in the template
            """)
    void aTemplateTheTypeDoesNotTakeMakesNoPool(String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message, () -> provisioned(POOL, properties));

        assertEquals(List.of(), pools.listIdentityPools(null, null, REGION).identityPools());
    }

    /** A stack from before the types had a provisioner names no pool and no map. */
    @Test
    void stubsGetTheirPoolAndMapAndWhatIsGoneIsDeleted() {
        StackResource pool = updated(stub(POOL, ofPools), OLD, OLD);
        String id = pool.getPhysicalId();
        StackResource claims = updated(stub(CLAIMS, ofClaims), TEAM.formatted(id), TEAM.formatted(id));
        assertClaims(id, "a.example", false, Map.of("team", "aud"));

        ofPools.delete(pool, REGION);
        ofClaims.delete(claims, REGION);
        ofPools.delete(pool, REGION);

        assertEquals(List.of(), pools.listIdentityPools(null, null, REGION).identityPools());
    }

    @Test
    void claimsChangeInPlaceAndGoToAnotherProvider() {
        String pool = provisioned(POOL, OLD).getPhysicalId();
        String team = TEAM.formatted(pool);
        StackResource created = provisioned(CLAIMS, team);
        assertEquals(pool + "|a.example", created.getPhysicalId());

        StackResource updated = updated(created, team, DEFAULTS.formatted(pool, "a.example"));
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertClaims(pool, "a.example", true, Map.of());
        ofClaims.rollbackUpdate(updated);
        assertClaims(pool, "a.example", false, Map.of("team", "aud"));
        assertEquals(created.getAttributes(), updated.getAttributes());

        StackResource moved = updated(created, team, DEFAULTS.formatted(pool, "b|example"));
        assertEquals(pool + "|b|example", moved.getPhysicalId());
        assertClaims(pool, "a.example", false, Map.of("team", "aud"));
        ofClaims.completeUpdate(moved);
        assertClaims(pool, "a.example", false, Map.of());
        assertClaims(pool, "b|example", true, Map.of());
        ofClaims.delete(moved, REGION);
        assertClaims(pool, "b|example", false, Map.of());
    }

    @Test
    void aMapThatIsThereAndOneThatIsNoMapAreRefused() {
        String pool = provisioned(POOL, OLD).getPhysicalId();
        String notAMap = TEAM.formatted(pool).replace("{\"team\":\"aud\"}", "[\"aud\"]");
        AwsRefusals.assertRefused("SerializationException", "PrincipalTags must be a map of strings.",
                () -> provisioned(CLAIMS, notAMap));
        pools.setPrincipalTagAttributeMap(pool, "a.example", false, Map.of("own", "sub"), REGION);

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + CLAIMS + "' with identifier '" + pool
                + "|a.example' already exists.", () -> provisioned(CLAIMS, TEAM.formatted(pool)));

        assertClaims(pool, "a.example", false, Map.of("own", "sub"));
    }

    private void assertClaims(String pool, String provider, boolean useDefaults, Map<String, String> tags) {
        assertEquals(useDefaults, pools.getPrincipalTagAttributeMap(pool, provider, REGION).isUseDefaults());
        assertEquals(tags, pools.getPrincipalTagAttributeMap(pool, provider, REGION).getPrincipalTags());
    }

    private void tag(String pool, String key, String value) {
        pools.tagResource(pools.describeIdentityPool(pool, REGION).getArn(), Map.of(key, value), REGION);
    }

    private String shape(String pool) {
        return JacksonConfig.jsonMapper().writeValueAsString(pools.describeIdentityPool(pool, REGION));
    }

    private static StackResource stub(String type, CfnResourceProvisioner provisioner) {
        StackResource stub = new StackResource();
        stub.setLogicalId("Logical");
        stub.setResourceType(type);
        stub.getAttributes().put("Arn", "arn:aws:stub:::Logical");
        stub.setPhysicalId("Logical-0123abcd");
        provisioner.delete(stub, REGION);
        return stub;
    }

    private CfnResourceProvisioner of(String type) {
        return POOL.equals(type) ? ofPools : ofClaims;
    }

    private StackResource provisioned(String type, String properties) {
        return provisioned("Logical", type, properties);
    }

    private StackResource provisioned(String logicalId, String type, String properties) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        of(type).provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String before, String after) {
        return ProvisionContexts.provisionUpdate(of(current.getResourceType()), current,
                ProvisionContexts.json(after),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json(before)));
    }
}
