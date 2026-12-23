package io.floci.aws.services.ecr.registry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** CodeBuild's own image pull: the repository policy names its principal, and its project is the source. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcrCodeBuildPullAuthorizationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String PROJECT = "arn:aws:codebuild:us-east-1:111111111111:project/builder";
    private static final String REPOSITORY = "arn:aws:ecr:us-east-1:111111111111:repository/image";
    private static final String POLICY = """
            {"Statement":{"Effect":"Allow","Principal":{"Service":"codebuild.amazonaws.com"},
            "Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer","ecr:BatchCheckLayerAvailability"],
            "Resource":"*","Condition":{"ArnEquals":{"aws:SourceArn":"%s"},
            "StringEquals":{"aws:SourceAccount":"111111111111"}}}}
            """.formatted(PROJECT);
    private EcrRegistryAuthorization authorization;
    private IamService iam;
    private RequestContext request;
    private AccountAwareStorageBackend<EcrRegistryAuthorization.TokenRecord> storage;

    @BeforeEach
    void setUp() {
        iam = mock(IamService.class);
        request = mock(RequestContext.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        storage = AccountAwareStorageBackend.inMemory(ACCOUNT);
        authorization = new EcrRegistryAuthorization(storage, iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                request, config, Clock.systemUTC());
    }

    @Test
    void theDocumentedPullPolicyAdmitsTheBuildsProjectWithoutDescribeImagesOrAnIamRole() {
        try (EcrRegistryAuthorization.PullLease lease = issue(PROJECT, REPOSITORY, POLICY)) {
            EcrRegistryAuthorization.Identity identity = authorization.authenticate(header(lease), REGION);
            assertEquals("codebuild.amazonaws.com", identity.pullScope().servicePrincipal());
            assertEquals(PROJECT, identity.pullScope().sourceArn());
            assertNull(identity.caller());
            for (String action : List.of("ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer",
                    "ecr:BatchCheckLayerAvailability")) {
                assertDoesNotThrow(() -> authorization.requirePermission(identity, action, REPOSITORY, POLICY));
            }
            assertThrows(AwsException.class, () -> authorization.requirePermission(identity,
                    "ecr:DescribeImages", REPOSITORY, POLICY));
            assertThrows(AwsException.class, () -> authorization.requirePermission(identity,
                    "ecr:PutImage", REPOSITORY, POLICY));
            assertTrue(storage.isEmpty());
            verify(iam).accountClosed(ACCOUNT);
            verifyNoMoreInteractions(iam);
            verifyNoInteractions(request);
        }
    }

    @Test
    void anotherProjectAnotherServiceOrAnotherAccountsProjectCannotBorrowTheGrant() {
        assertThrows(AwsException.class, () -> issue(PROJECT.replace("builder", "other"), REPOSITORY, POLICY));
        assertThrows(AwsException.class, () -> issue(PROJECT.replace(ACCOUNT, "222222222222"), REPOSITORY, POLICY));
        assertThrows(AwsException.class, () -> issue(
                "arn:aws:codebuild:us-east-1:111111111111:build/builder:1", REPOSITORY, POLICY));
        assertThrows(AwsException.class, () -> issue(
                "arn:aws:emr-serverless:us-east-1:111111111111:/applications/app", REPOSITORY, POLICY));
        assertThrows(AwsException.class, () -> issue(PROJECT, REPOSITORY,
                POLICY.replace("codebuild.amazonaws.com", "lambda.amazonaws.com")));
        assertThrows(AwsException.class, () -> issue(PROJECT, REPOSITORY, null));
        verifyNoInteractions(iam, request);
    }

    @Test
    void aPolicyThatOmitsAPullActionCannotIssueACredential() {
        for (String action : List.of("ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer")) {
            assertThrows(AwsException.class, () -> issue(PROJECT, REPOSITORY, POLICY.replace(action, "ecr:ListImages")));
        }
    }

    private EcrRegistryAuthorization.PullLease issue(String project, String resource, String policy) {
        return authorization.issueCodeBuildPull(project, resource, policy, Map.of(), "localhost:4566");
    }

    private static String header(EcrRegistryAuthorization.PullLease lease) {
        return "Basic " + Base64.getEncoder().encodeToString(
                ("AWS:" + lease.credentials().getPassword()).getBytes(StandardCharsets.UTF_8));
    }
}
