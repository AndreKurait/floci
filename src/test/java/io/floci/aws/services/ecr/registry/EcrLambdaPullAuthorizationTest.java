package io.floci.aws.services.ecr.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A same-account Lambda image pull the repository policy grants to the Lambda service. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcrLambdaPullAuthorizationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::111111111111:role/fn";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:111111111111:function:f";
    private static final String REPOSITORY = "arn:aws:ecr:us-east-1:111111111111:repository/image";
    // As AWS documents repository policies: no Resource, the repository being implied.
    private static final String LAMBDA_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"LambdaECRImageRetrievalPolicy","Effect":"Allow",
            "Principal":{"Service":"lambda.amazonaws.com"},"Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer"],
            "Condition":{"StringLike":{"aws:sourceArn":"arn:aws:lambda:us-east-1:111111111111:function:*"}}}]}
            """;
    private EcrRegistryAuthorization authorization;

    @BeforeEach
    void setUp() {
        IamService iam = mock(IamService.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(iam.findRole(ACCOUNT, "fn")).thenReturn(Optional.of(new IamRole("AROAFN", "fn", "/", ROLE, "{}")));
        // The execution role itself grants no ECR access.
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        authorization = new EcrRegistryAuthorization(AccountAwareStorageBackend.inMemory(ACCOUNT), iam,
                new IamPolicyEvaluator(new ObjectMapper()), mock(RequestContext.class), config, Clock.systemUTC());
    }

    @Test
    void repositoryPolicyWithoutResourceGrantsTheLambdaService() {
        assertDoesNotThrow(() -> {
            try (EcrRegistryAuthorization.PullLease lease = authorization.issueLambdaPull(
                    ROLE, FUNCTION, REPOSITORY, LAMBDA_POLICY, new HashMap<>(), "localhost:4566")) {
                assertNotNull(lease.credentials());
            }
        });
    }

    @Test
    void repositoryPolicyForAnotherFunctionStillDenies() {
        String otherFunction = LAMBDA_POLICY.replace("function:*", "function:other");
        assertEquals(403, assertThrows(AwsException.class, () -> authorization.issueLambdaPull(
                ROLE, FUNCTION, REPOSITORY, otherFunction, new HashMap<>(), "localhost:4566")).getHttpStatus());
    }

    @Test
    void noRepositoryPolicyAndNoRoleGrantDenies() {
        assertEquals(403, assertThrows(AwsException.class, () -> authorization.issueLambdaPull(
                ROLE, FUNCTION, REPOSITORY, null, new HashMap<>(), "localhost:4566")).getHttpStatus());
    }
}
