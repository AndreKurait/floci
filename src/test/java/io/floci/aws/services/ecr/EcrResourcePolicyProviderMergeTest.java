package io.floci.aws.services.ecr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EcrResourcePolicyProviderMergeTest {
    private static final String OWNER = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String REPOSITORY = "arn:aws:ecr:us-east-1:111122223333:repository/team/app";
    private static final String CALLER = "arn:aws:iam::444455556666:user/publisher";
    private static final String ACTION = "ecr:BatchGetImage";
    private static final String IDENTITY = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"ecr:*\",\"Resource\":\"*\"}}";
    private static final String ATTACHED = "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
            + CALLER + "\"},\"Action\":\"ecr:BatchGetImage\"}}";
    private static final String REGISTRY = "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
            + CALLER + "\"},\"Action\":\"ecr:BatchGetImage\",\"Resource\":\"" + REPOSITORY + "\"}}";

    @ParameterizedTest
    @CsvSource({"aws,us-east-1", "aws-us-gov,us-gov-west-1", "aws-cn,cn-north-1"})
    void legacyConstructorKeepsTheOwnerOfAnAbsentRepository(String partition, String region) {
        EcrService ecr = mock(EcrService.class);
        String arn = "arn:" + partition + ":ecr:" + region + ":" + OWNER + ":repository/absent";
        List<ResourcePolicy> policies = new EcrResourcePolicyProvider(ecr).getResourcePolicies("states", arn);
        assertEquals(List.of(new ResourcePolicy(null, OWNER)), policies);
        assertEquals(OWNER, ResourcePolicyProviders.ownerAccount(policies, arn));
        verify(ecr).storedRepositoryPolicy(arn);
        verify(ecr).storedRegistryPolicy(OWNER, region);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "arn:aws:s3:::bucket", "arn:aws:ecr::111122223333:repository/app",
            "arn:aws:ecr:us-east-1:bad:repository/app", "arn:aws:ecr:us-east-1:111122223333:*",
            "arn:aws:ecr:us-east-1:111122223333:other/app"})
    void unrelatedAndMalformedResourcesNeverReadPolicies(String arn) {
        EcrService ecr = mock(EcrService.class);
        assertTrue(new EcrResourcePolicyProvider(ecr).getResourcePolicies("ecr", arn).isEmpty());
        verifyNoInteractions(ecr);
    }

    @Test
    void repositoryPolicyWithoutResourceAndRegistryPolicyBothApply() throws Exception {
        EcrService ecr = mock(EcrService.class);
        when(ecr.storedRepositoryPolicy(REPOSITORY)).thenReturn(Optional.of(ATTACHED));
        when(ecr.storedRegistryPolicy(OWNER, REGION)).thenReturn(Optional.of(REGISTRY));
        List<ResourcePolicy> policies = new EcrResourcePolicyProvider(ecr, JacksonConfig.jsonMapper())
                .getResourcePolicies("ecr", REPOSITORY);
        assertEquals(2, policies.size());
        assertEquals(REPOSITORY, JacksonConfig.jsonMapper().readTree(policies.getFirst().policyDocument())
                .path("Statement").path("Resource").stringValue(null));
        assertEquals(REGISTRY, policies.get(1).policyDocument());
        assertTrue(policies.stream().allMatch(policy -> OWNER.equals(policy.ownerAccountId())));
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,true", "false,true,true", "true,true,true"})
    void crossAccountNeedsAnOwnerGrantBesideTheIdentityGrant(boolean repositoryGrant, boolean registryGrant,
                                                            boolean allowed) {
        EcrService ecr = mock(EcrService.class);
        when(ecr.storedRepositoryPolicy(REPOSITORY))
                .thenReturn(repositoryGrant ? Optional.of(ATTACHED) : Optional.empty());
        when(ecr.storedRegistryPolicy(OWNER, REGION))
                .thenReturn(registryGrant ? Optional.of(REGISTRY) : Optional.empty());
        List<String> documents = new EcrResourcePolicyProvider(ecr).getResourcePolicies("ecr", REPOSITORY).stream()
                .map(ResourcePolicy::policyDocument).filter(document -> document != null).toList();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        CallerContext caller = new CallerContext(List.of(IDENTITY), null, null, null, CALLER);
        assertEquals(allowed ? Decision.ALLOW : Decision.DENY, evaluator.evaluateResolvedResourcePolicy(caller,
                evaluator.evaluateResourcePolicy(documents, CALLER, ACTION, REPOSITORY, Map.of()),
                ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, REPOSITORY, Map.of()));
        CallerContext ungranted = new CallerContext(List.of(), null, null, null, CALLER);
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(ungranted,
                evaluator.evaluateResourcePolicy(documents, CALLER, ACTION, REPOSITORY, Map.of()),
                ResourceAccountRelationship.CROSS_ACCOUNT, ACTION, REPOSITORY, Map.of()));
    }
}
