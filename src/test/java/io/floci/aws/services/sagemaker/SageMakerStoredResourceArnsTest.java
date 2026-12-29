package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess.KeyUse;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A call one service makes for another, such as an API Gateway integration's, is checked as the role it runs as
 * before it runs in its target's account and Region, on a thread that may serve no request at all. The user profile it
 * names, in whatever case, is checked as the profile SageMaker acts on.
 */
class SageMakerStoredResourceArnsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TARGET_REGION = "eu-west-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);

    @Test
    void aRoleRunCallNamingAProfileInAnotherCaseIsRefusedByADenyOnTheProfilesArn() throws Exception {
        // The service as a thread outside any request sees it: its account and Region are the resolver's own,
        // us-east-1, while the call is made in eu-west-1.
        SageMakerDomainService domains = new SageMakerDomainService(
                AccountAwareStorageBackend.<DomainResource>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<UserProfileResource>inMemory(ACCOUNT),
                new RegionResolver("us-east-1", ACCOUNT), mapper, Clock.systemUTC());
        String domainId = domains.createDomain(mapper.readTree("""
                {"DomainName":"studio","AuthMode":"IAM","DefaultUserSettings":{}}
                """), TARGET_REGION, KeyUse.UNASKED).path("DomainId").asText();
        String alice = domains.createUserProfile(mapper.readTree("""
                {"DomainId":"%s","UserProfileName":"Alice"}
                """.formatted(domainId)), TARGET_REGION).path("UserProfileArn").asText();
        SageMakerStoredResourceArns stored = new SageMakerStoredResourceArns(mock(SageMakerService.class), domains,
                mock(SageMakerNotebookService.class), mock(SageMakerModelPackageGroupService.class));

        List<RequestChecks.Check> checks = RequestChecks.of("sagemaker:DeleteUserProfile", mapper.readTree("""
                {"DomainId":"%s","UserProfileName":"alice"}
                """.formatted(domainId)), "aws", TARGET_REGION, ACCOUNT, stored,
                new PassedRoleLookups(null, List.of()));

        assertFalse(checks.isEmpty());
        assertTrue(checks.stream().allMatch(check -> check.resource().equals(alice)), checks.toString());
        String role = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sagemaker:*","Resource":"*"},
                  {"Effect":"Deny","Action":"sagemaker:DeleteUserProfile","Resource":"%s"}]}
                """.formatted(alice);
        for (RequestChecks.Check check : checks) {
            assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(role)), null, check.action(),
                    check.resource(), check.context()), check.toString());
        }
    }
}
