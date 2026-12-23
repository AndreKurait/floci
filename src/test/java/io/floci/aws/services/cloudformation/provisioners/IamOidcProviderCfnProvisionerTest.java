package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.ssoadmin.SsoAdminService;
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
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code AWS::IAM::OIDCProvider} over an IAM service in memory. */
class IamOidcProviderCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::OIDCProvider";
    private static final String ARN = "arn:aws:iam::000000000000:oidc-provider/idp.example.com/one";
    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-1234567890abcdef";
    private static final String STORE = "arn:aws:identitystore::000000000000:identitystore/d-1234567890";
    private static final String FIRST = "1".repeat(40);
    private static final String SECOND = "2".repeat(40);
    private static final String URL = "'Url':'https://idp.example.com/one'";
    private static final String BEFORE = "{" + URL + ",'ClientIdList':['kept','dropped'],'ThumbprintList':['" + FIRST
            + "'],'ContextProvider':{'SubjectSourceKey':'sub','SubjectTypeValue':'user','KeyDefinitionList':"
            + "[{'SourceKey':'department','TargetKey':'team'}]},'IdentityCenterInstanceArn':'" + INSTANCE
            + "','Tags':[{'Key':'stage','Value':'old'},{'Key':'gone','Value':'x'}]}";
    private static final String AFTER = "{" + URL + ",'ClientIdList':['kept','added'],'ThumbprintList':['" + SECOND
            + "'],'ContextProvider':{'SubjectSourceKey':'email','SubjectTypeValue':'','SubjectTypeSourceKey':'kind'},"
            + "'Tags':[{'Key':'stage','Value':'new'}]}";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private IamService iam;
    private IamOidcProviderCfnProvisioner provisioner;

    @BeforeEach
    void openIam() {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        storage = StorageFactories.open(config, "memory");
        iam = new IamService(storage, config, new RegionResolver("us-east-1", "000000000000"), Clock.systemUTC());
        SsoAdminService identityCenter = mock(SsoAdminService.class);
        when(identityCenter.resolveIdentityStoreArn(any(), any())).thenReturn(Optional.empty());
        when(identityCenter.resolveIdentityStoreArn("000000000000", INSTANCE)).thenReturn(Optional.of(STORE));
        provisioner = new IamOidcProviderCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam), identityCenter);
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aProviderIsCreatedWithItsSettingsAndDeleted() {
        StackResource provider = created(BEFORE);

        assertEquals(ARN, provider.getPhysicalId());
        assertEquals(ARN, provider.getAttributes().get("Arn"));
        assertEquals(STORE, provider.getAttributes().get("IdentityStoreArn"));
        assertHoldsBefore(Map.of("stage", "old", "gone", "x"));

        provisioner.delete(TYPE, ARN, "us-east-1");
        assertEquals(List.of(), iam.listOpenIDConnectProviders());
        provisioner.delete(TYPE, ARN, "us-east-1");
    }

    @Test
    void anUpdateChangesTheSettingsAndARollbackPutsThemBack() {
        StackResource provider = created(BEFORE);
        iam.tagOpenIDConnectProvider(ARN, Map.of("outside", "kept"));

        StackResource updated = updated(provider, BEFORE, AFTER);

        OpenIDConnectProvider held = iam.getOpenIDConnectProvider(ARN);
        assertEquals(ARN, updated.getPhysicalId());
        assertEquals(List.of("kept", "added"), held.getClientIdList());
        assertEquals(List.of(SECOND), held.getThumbprintList());
        ContextProvider context = held.getContextProvider();
        assertEquals("email", context.getSubjectSourceKey());
        assertNull(context.getSubjectTypeValue());
        assertEquals("kind", context.getSubjectTypeSourceKey());
        assertEquals(List.of(), context.getKeyDefinitionList());
        assertEquals(INSTANCE, held.getIdentityCenterInstanceArn(), "not in the template, so left as it is");
        assertEquals(Map.of("stage", "new", "outside", "kept"), held.getTags());

        assertTrue(provisioner.rollbackUpdate(updated));
        assertHoldsBefore(Map.of("stage", "old", "gone", "x", "outside", "kept"));

        // Which tags are the stack's is known again, so the next update drops them.
        updated(updated, BEFORE, "{" + URL + "}");
        assertHoldsBefore(Map.of("outside", "kept"));
    }

    @Test
    void aRollbackTakesOffTheContextProviderAndInstanceTheUpdateSet() {
        String plain = "{" + URL + "}";
        StackResource provider = created(plain);

        StackResource updated = updated(provider, plain, BEFORE);
        assertEquals(STORE, updated.getAttributes().get("IdentityStoreArn"));
        assertTrue(provisioner.rollbackUpdate(updated));

        OpenIDConnectProvider held = iam.getOpenIDConnectProvider(ARN);
        assertEquals(List.of(), held.getClientIdList());
        assertNull(held.getContextProvider());
        assertNull(held.getIdentityCenterInstanceArn());
        assertEquals(Map.of(), held.getTags());
        assertFalse(updated.getAttributes().containsKey("IdentityStoreArn"));
    }

    @Test
    void anUpdateThatFailsHalfwayLeavesTheProviderAsItWas() {
        StackResource provider = created(BEFORE);
        String failing = AFTER.replace("'Tags'", "'IdentityCenterInstanceArn':'arn:aws:sso:::other/none','Tags'");

        assertEquals("CREATE_FAILED", updated(provider, BEFORE, failing).getStatus());

        assertHoldsBefore(Map.of("stage", "old", "gone", "x"));
    }

    @Test
    void anotherUrlReplacesTheProvider() {
        StackResource provider = created(BEFORE);
        String moved = BEFORE.replace("/one", "/two");

        StackResource replaced = updated(provider, BEFORE, moved);
        assertEquals(ARN.replace("/one", "/two"), replaced.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(replaced));
        assertEquals(ARN, replaced.getPhysicalId());
        assertHoldsBefore(Map.of("stage", "old", "gone", "x"));
        assertEquals(1, iam.listOpenIDConnectProviders().size());

        StackResource committed = updated(replaced, BEFORE, BEFORE.replace("/one", "/three"));
        provisioner.completeUpdate(committed);
        assertEquals(List.of(ARN.replace("/one", "/three")),
                iam.listOpenIDConnectProviders().stream().map(OpenIDConnectProvider::getArn).toList());
    }

    @Test
    void aProviderDeletedOutsideTheStackIsMadeAgainAndARollbackRemovesIt() {
        StackResource provider = created(BEFORE);
        iam.deleteOpenIDConnectProvider(ARN);

        StackResource updated = updated(provider, BEFORE, AFTER);

        assertEquals(List.of("kept", "added"), iam.getOpenIDConnectProvider(ARN).getClientIdList());
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(List.of(), iam.listOpenIDConnectProviders());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'ClientIdList':['a']} | ValidationError
            {'Url':'http://idp.example.com'} | ValidationError
            {'Url':'https://taken.example.com'} | EntityAlreadyExists
            {'Url':'https://idp.example.com','ThumbprintList':['short']} | ValidationError
            {'Url':'https://idp.example.com','ContextProvider':{'SubjectTypeValue':'user'}} | ValidationError
            {'Url':'https://idp.example.com','IdentityCenterInstanceArn':'arn:aws:sso:::instance/ssoins-1234567890abcdef'} | InvalidInput
            """)
    void whatIamRefusesCreatesNoProvider(String properties, String code) {
        iam.createOpenIDConnectProvider("https://taken.example.com", List.of(), List.of(), Map.of());

        AwsException refused = assertThrows(AwsException.class, () -> created(properties));

        assertEquals(code, refused.getErrorCode());
        assertEquals(1, iam.listOpenIDConnectProviders().size());
    }

    private void assertHoldsBefore(Map<String, String> tags) {
        OpenIDConnectProvider held = iam.getOpenIDConnectProvider(ARN);
        assertEquals(List.of("dropped", "kept"), held.getClientIdList().stream().sorted().toList());
        assertEquals(List.of(FIRST), held.getThumbprintList());
        ContextProvider context = held.getContextProvider();
        assertEquals("sub", context.getSubjectSourceKey());
        assertEquals("user", context.getSubjectTypeValue());
        assertNull(context.getSubjectTypeSourceKey());
        assertEquals("department", context.getKeyDefinitionList().getFirst().getSourceKey());
        assertEquals("team", context.getKeyDefinitionList().getFirst().getTargetKey());
        assertEquals(INSTANCE, held.getIdentityCenterInstanceArn());
        assertEquals(tags, held.getTags());
    }

    private StackResource created(String properties) {
        StackResource resource = ProvisionContexts.resource(TYPE, "Resource");
        provisioner.provision(resource, props(properties), standalone(null, null));
        return resource;
    }

    private StackResource updated(StackResource resource, String before, String after) {
        return provisionUpdate(provisioner, resource, props(after),
                standalone(resource.getPhysicalId(), props(before)));
    }

    private static JsonNode props(String properties) {
        return json(properties.replace('\'', '"'));
    }
}
