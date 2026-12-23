package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApsResourcePolicyProviderTest {

    private static final String CALLER = "222222222222";
    private static final String OWNER = "111111111111";
    private static final String CALLER_ARN = "arn:aws:aps:us-east-1:" + CALLER + ":workspace/ws-shared";
    private static final String OWNER_ARN = "arn:aws:aps:us-east-1:" + OWNER + ":workspace/ws-shared";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"AWS":"arn:aws:iam::222222222222:root"},"Action":"aps:RemoteWrite"}]}""";

    private final ApsService service = mock(ApsService.class);
    private final ApsResourcePolicyProvider provider = new ApsResourcePolicyProvider(service,
            JacksonConfig.jsonMapper());

    @Test
    void aWorkspacesPolicyIsSuppliedForThePrometheusCompatibleApisAloneOwnedByItsArnsAccount() {
        when(service.resourcePolicyOf(OWNER_ARN)).thenReturn(Optional.of(POLICY));

        for (String action : List.of("aps:RemoteWrite", "aps:QueryMetrics", "aps:GetLabels", "aps:GetSeries",
                "aps:GetMetricMetadata")) {
            List<ResourcePolicy> policies = provider.getResourcePolicies("aps", action, OWNER_ARN);
            assertEquals(1, policies.size(), action);
            assertEquals(OWNER, policies.get(0).ownerAccountId(), action);
            assertTrue(policies.get(0).policyDocument().contains("\"Resource\":\"" + OWNER_ARN + "\""), action);
        }
        // "You can add non-Prometheus-compatible APIs to the policy, but they will be ignored." The guide's page of
        // the compatible ones doesn't list PreviewAnomalyDetector, which the data plane serves beside them.
        for (String action : List.of("aps:DescribeWorkspace", "aps:DeleteWorkspace", "aps:PutRuleGroupsNamespace",
                "aps:PutResourcePolicy", "aps:TagResource", "aps:PreviewAnomalyDetector")) {
            assertEquals(List.of(), provider.getResourcePolicies("aps", action, OWNER_ARN), action);
        }
        assertEquals(List.of(), provider.getResourcePolicies("aps", OWNER_ARN));
    }

    @Test
    void aStatementNamingItsResourceIsSuppliedAsStored() {
        String stored = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"" + CALLER
                + "\"},\"Action\":\"aps:QueryMetrics\",\"Resource\":\"" + OWNER_ARN + "\"}]}";
        when(service.resourcePolicyOf(OWNER_ARN)).thenReturn(Optional.of(stored));

        assertEquals(List.of(new ResourcePolicy(stored, OWNER)),
                provider.getResourcePolicies("aps", "aps:QueryMetrics", OWNER_ARN));
    }

    @Test
    void aWorkspaceWithoutAPolicyIsStillItsArnsAccounts() {
        when(service.resourcePolicyOf(OWNER_ARN)).thenReturn(Optional.empty());

        // No document, but the owner: another account's request is then decided across accounts, where nothing grants it.
        assertEquals(List.of(new ResourcePolicy(null, OWNER)),
                provider.getResourcePolicies("aps", "aps:RemoteWrite", OWNER_ARN));
    }

    @Test
    void noPolicyIsSuppliedForAnArnNamingNoOneWorkspace() {
        when(service.resourcePolicyOf(anyString())).thenReturn(Optional.of(POLICY));
        for (String arn : List.of("arn:aws:aps:us-east-1:" + OWNER + ":workspace/*",
                "arn:aws:aps:us-east-1:" + OWNER + ":workspace/",
                "arn:aws:aps:us-east-1:" + OWNER + ":rulegroupsnamespace/ws-shared/rules",
                "arn:aws:aps:us-east-1:" + OWNER + ":scraper/s-1",
                "arn:aws:sns:us-east-1:" + OWNER + ":workspace/ws-shared")) {
            assertEquals(List.of(), provider.getResourcePolicies("aps", "aps:RemoteWrite", arn), arn);
        }
    }

    @Test
    void aPrometheusCompatibleApiNamingAWorkspaceOneOtherAccountHoldsIsDecidedOnThatAccountsArn() {
        when(service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-shared")).thenReturn(Optional.of(OWNER));

        assertEquals(OWNER_ARN, provider.resolveResourceArn("aps", "aps:RemoteWrite", CALLER_ARN));
        assertEquals(OWNER_ARN, provider.resolveResourceArn("aps", "aps:QueryMetrics", CALLER_ARN));
    }

    @Test
    void anyOtherRequestKeepsItsOwnAccountsArn() {
        when(service.sharedWorkspaceHolder(anyString(), anyString(), anyString())).thenReturn(Optional.of(OWNER));

        // The control plane is never decided on another account's workspace, nor is the detector preview.
        for (String action : List.of("aps:DescribeWorkspace", "aps:PutRuleGroupsNamespace",
                "aps:DescribeResourcePolicy", "aps:DeleteWorkspace", "aps:PreviewAnomalyDetector")) {
            assertEquals(CALLER_ARN, provider.resolveResourceArn("aps", action, CALLER_ARN), action);
        }
        assertEquals(CALLER_ARN, provider.resolveResourceArn("aps", CALLER_ARN));
        assertEquals(CALLER_ARN, provider.resolveResourceArn("s3", "aps:RemoteWrite", CALLER_ARN));
        String pattern = "arn:aws:aps:us-east-1:" + CALLER + ":workspace/*";
        assertEquals(pattern, provider.resolveResourceArn("aps", "aps:RemoteWrite", pattern));
        verify(service, never()).sharedWorkspaceHolder(CALLER, "us-east-1", "*");

        // No account but the caller's, or more than one, holds it: ApsService names none.
        when(service.sharedWorkspaceHolder(CALLER, "us-east-1", "ws-shared")).thenReturn(Optional.empty());
        assertEquals(CALLER_ARN, provider.resolveResourceArn("aps", "aps:RemoteWrite", CALLER_ARN));
    }
}
