package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.PullThroughCacheRule;
import io.floci.aws.services.ecr.model.RepositoryCreationTemplate;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The two ECR types of a repository prefix against an in-memory registry, which is read back. */
class EcrPrefixCfnProvisionerTest {

    private static final String CACHE_RULE = "AWS::ECR::PullThroughCacheRule";
    private static final String TEMPLATE = "AWS::ECR::RepositoryCreationTemplate";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
    private static final String FULL = template("team", """
            ,"Description":"for the team","CustomRoleArn":"arn:aws:iam::000000000000:role/ecr",
            "ResourceTags":[{"Key":"env","Value":"dev"}],"ImageTagMutability":"IMMUTABLE_WITH_EXCLUSION",
            "ImageTagMutabilityExclusionFilters":[{"ImageTagMutabilityExclusionFilterType":"WILDCARD",
              "ImageTagMutabilityExclusionFilterValue":"dev-*"}],
            "RepositoryPolicy":"{}","EncryptionConfiguration":{"EncryptionType":"KMS","KmsKey":"%s"}"""
            .formatted(KEY));

    private EcrService registry;
    private EcrPrefixCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        registry = new EcrService(factory, mock(EcrRegistryManager.class), config, new RegionResolver(REGION, ACCOUNT));
        provisioner = new EcrPrefixCfnProvisioner(new EcrJsonHandler(registry, JacksonConfig.jsonMapper()), registry);
    }

    @Test
    void aPrefixThatHasARuleOrATemplateFailsTheCreate() {
        provisioned(CACHE_RULE, rule("team", "public.ecr.aws"));
        provisioned(TEMPLATE, template("team", ""));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::ECR::PullThroughCacheRule' with "
                + "identifier 'team' already exists.", () -> provisioned(CACHE_RULE, rule("team", "quay.io")));
        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::ECR::RepositoryCreationTemplate' with "
                + "identifier 'team' already exists.", () -> provisioned(TEMPLATE, FULL));

        assertEquals("public.ecr.aws", rules().getFirst().getUpstreamRegistryUrl());
        assertNull(held().getDescription());
    }

    @Test
    void aRuleIsOnlyReplacedUnderAnotherPrefix() {
        String before = rule("team", "public.ecr.aws");
        StackResource created = provisioned(CACHE_RULE, before);
        assertEquals("team", updated(created, before, before).getPhysicalId());

        AwsRefusals.assertRefused("ValidationError", "CloudFormation cannot update a stack when a custom-named "
                + "resource requires replacing. Rename team and update the stack again.",
                () -> provisioner.provision(created, ProvisionContexts.json(rule("team", "quay.io")),
                        ProvisionContexts.standalone("team", ProvisionContexts.json(before))));
        assertEquals("public.ecr.aws", rules().getFirst().getUpstreamRegistryUrl());

        StackResource replaced = updated(created, before, rule("other", "quay.io"));
        assertEquals("other", replaced.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(replaced));
        assertEquals(List.of("team"), rules().stream().map(PullThroughCacheRule::getEcrRepositoryPrefix).toList());
    }

    @Test
    void aPropertyTheTemplateDropsGoesBackToItsDefaultAndARollbackPutsTheValueBack() {
        StackResource created = provisioned(TEMPLATE, FULL);
        assertFull();

        StackResource updated = updated(created, FULL, template("team", ""));
        RepositoryCreationTemplate plain = held();
        assertNull(plain.getDescription());
        assertNull(plain.getCustomRoleArn());
        assertNull(plain.getRepositoryPolicy());
        assertEquals(List.of(), plain.getResourceTags());
        assertEquals("MUTABLE", plain.getImageTagMutability());
        assertNull(plain.getImageTagMutabilityExclusionFilters());
        assertEquals(new RepositoryCreationTemplate.EncryptionConfiguration("AES256", null),
                plain.getEncryptionConfiguration());

        assertTrue(provisioner.rollbackUpdate(updated));
        assertFull();
    }

    @Test
    void anUpdateDoesNotMakeATemplateSomebodyRemoved() {
        StackResource created = provisioned(TEMPLATE, FULL);
        registry.deleteRepositoryCreationTemplate("team", REGION);

        AwsRefusals.assertRefused("NotFound", 404, "Resource of type 'AWS::ECR::RepositoryCreationTemplate' with "
                + "identifier 'team' was not found.", () -> provisioner.provision(created,
                ProvisionContexts.json(FULL), ProvisionContexts.standalone("team", ProvisionContexts.json(FULL))));
    }

    @Test
    void aTemplateWithoutARequiredPropertyMakesNothing() {
        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [AppliedFor] not found)",
                () -> provisioned(TEMPLATE, "{\"Prefix\":\"team\"}"));

        assertEquals(List.of(), registry.describeRepositoryCreationTemplates(null, null, null, REGION).items());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreatedAt", "UpdatedAt"})
    void aTemplateThatSetsAReadOnlyPropertyMakesNothing(String property) {
        AwsRefusals.assertRefused("InvalidRequest",
                property + " is a ReadOnly property which cannot be specified in the template",
                () -> provisioned(TEMPLATE, template("team", ",\"" + property + "\":\"2026-01-01T00:00:00Z\"")));

        assertEquals(List.of(), registry.describeRepositoryCreationTemplates(null, null, null, REGION).items());
    }

    /** ECR refuses the name of a stub, which a stack from before these types had a provisioner holds. */
    @ParameterizedTest
    @ValueSource(strings = {CACHE_RULE, TEMPLATE})
    void aStubIsDeletedWithoutARequest(String type) {
        StackResource stub = provisioned(type, CACHE_RULE.equals(type) ? rule("team", "public.ecr.aws") : FULL);
        stub.setPhysicalId("Prefix-0a1b2c3d");
        stub.setAttributes(Map.of("Arn", "arn:aws:stub:::Prefix"));

        assertDoesNotThrow(() -> provisioner.delete(stub, REGION));
    }

    private void assertFull() {
        RepositoryCreationTemplate template = held();
        assertEquals("for the team", template.getDescription());
        assertEquals("arn:aws:iam::000000000000:role/ecr", template.getCustomRoleArn());
        assertEquals("{}", template.getRepositoryPolicy());
        assertEquals(List.of(new RepositoryCreationTemplate.ResourceTag("env", "dev")), template.getResourceTags());
        assertEquals("IMMUTABLE_WITH_EXCLUSION", template.getImageTagMutability());
        assertEquals(List.of(new RepositoryCreationTemplate.ExclusionFilter("WILDCARD", "dev-*")),
                template.getImageTagMutabilityExclusionFilters());
        assertEquals(new RepositoryCreationTemplate.EncryptionConfiguration("KMS", KEY),
                template.getEncryptionConfiguration());
    }

    private List<PullThroughCacheRule> rules() {
        return registry.describePullThroughCacheRules(null, null, null, null, REGION).items();
    }

    private RepositoryCreationTemplate held() {
        return registry.describeRepositoryCreationTemplates(List.of("team"), null, null, REGION).items().getFirst();
    }

    private static String rule(String prefix, String upstream) {
        return "{\"EcrRepositoryPrefix\":\"%s\",\"UpstreamRegistryUrl\":\"%s\"}".formatted(prefix, upstream);
    }

    private static String template(String prefix, String more) {
        return "{\"Prefix\":\"%s\",\"AppliedFor\":[\"PULL_THROUGH_CACHE\"]%s}".formatted(prefix, more);
    }

    private StackResource provisioned(String type, String properties) {
        StackResource r = new StackResource();
        r.setLogicalId("Prefix");
        r.setResourceType(type);
        provisioner.provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String before, String after) {
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, current, ProvisionContexts.json(after),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json(before)));
        assertNull(updated.getStatusReason());
        return updated;
    }
}
