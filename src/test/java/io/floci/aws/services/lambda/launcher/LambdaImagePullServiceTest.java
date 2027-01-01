package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryAuthorization;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaImagePullServiceTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::111111111111:role/pull";
    private static final String SOURCE = "arn:aws:lambda:us-east-1:111111111111:function:image";
    private static final String IMAGE = "111111111111.dkr.ecr.us-east-1.amazonaws.com/image:latest";
    private static final String RESOURCE = "arn:aws:ecr:us-east-1:111111111111:repository/image";
    private static final String READ = """
            {"Statement":{"Effect":"Allow","Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer"],"Resource":"*"}}
            """;
    private static final String SERVICE = """
            {"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":["ecr:BatchGetImage",
            "ecr:GetDownloadUrlForLayer"],"Resource":"*","Condition":{"ArnLike":{"aws:sourceARN":
            "arn:aws:lambda:us-east-1:111111111111:function:image*"}}}
            """;
    private EmulatorConfig config;
    private IamService iam;
    private EcrService ecr;
    private RequestContext request;
    private Repository repository;
    private IamRole role;
    private LambdaFunction function;
    private EcrRegistryAuthorization auth;
    private LambdaImagePullService pulls;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        ecr = mock(EcrService.class);
        request = mock(RequestContext.class);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        role = new IamRole("AROAPULL", "pull", "/", ROLE, """
                {"Statement":{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}}
                """);
        when(iam.findRole(ACCOUNT, "pull")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(READ)));
        ServiceRoleAuthorizer roles = ServiceRoleAuthorizers.over(config, iam);
        auth = new EcrRegistryAuthorization(new InMemoryStorageFactory(ACCOUNT), iam, evaluator, request, config);
        pulls = new LambdaImagePullService(config, roles, new EcrWorkloadImagePull(ecr, auth));
        repository = new Repository();
        repository.setRepositoryName("image");
        when(ecr.registryRepository(eq("image"), anyString(), eq(REGION))).thenReturn(Optional.of(repository));
        when(ecr.shownRepositoryPolicy(any())).thenCallRealMethod();
        function = new LambdaFunction();
        function.setAccountId(ACCOUNT);
        function.setFunctionArn(SOURCE);
        function.setRole(ROLE);
        function.setPackageType("Image");
        function.setImageUri(IMAGE);
    }

    @Test
    void sameAccountExecutionRoleReadGrantNeedsNeitherRepositoryGrantNorAuthorizationTokenPermission() {
        assertPulled(IMAGE);
        verifyNoInteractions(request);
    }

    /** The first attempt asks the registry; only an image it says it does not have may come from the Docker host. */
    @Test
    void anImageByDigestThatOnlyTheDockerHostHasStartsAfterTheRegistryWasAsked() {
        String deployed = IMAGE.replaceFirst(":latest$", "@sha256:" + "a".repeat(64));
        when(ecr.isOnlyOnDockerHost(any(), eq(deployed))).thenReturn(true);
        function.setResolvedImageUri(deployed);
        assertEquals("host", startsFrom(deployed, new NotFoundException("manifest unknown")));
        assertEquals("host", startsFrom(deployed, new DockerClientException("Could not pull image: x: not found")));
    }

    @Test
    void theDockerHostsImageNeverReplacesARefusalATagOrAnImageNobodyHas() {
        String deployed = IMAGE.replaceFirst(":latest$", "@sha256:" + "a".repeat(64));
        when(ecr.isOnlyOnDockerHost(any(), anyString())).thenReturn(true);
        function.setResolvedImageUri(deployed);
        assertSame(NotFoundException.class, refusal(IMAGE, new NotFoundException("manifest unknown")));
        assertSame(NotFoundException.class, refusal(deployed, new NotFoundException("pull access denied, not found")));
        assertSame(AwsException.class, refusal(deployed, new AwsException("AccessDenied", "not found", 403)));
        when(ecr.isOnlyOnDockerHost(any(), anyString())).thenReturn(false);
        assertSame(NotFoundException.class, refusal(deployed, new NotFoundException("manifest unknown")));
        when(ecr.isOnlyOnDockerHost(any(), anyString())).thenReturn(true);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertDenied(deployed);
    }

    @Test
    void theDockerHostsImageStandsInOnlyForTheDigestTheFunctionRecorded() {
        String deployed = IMAGE.replaceFirst(":latest$", "@sha256:" + "a".repeat(64));
        when(ecr.isOnlyOnDockerHost(any(), anyString())).thenReturn(true);
        function.setImageUri(deployed);
        for (String recorded : new String[] {null, IMAGE, IMAGE.replaceFirst(":latest$", "@sha256:" + "b".repeat(64))}) {
            function.setResolvedImageUri(recorded);
            assertSame(NotFoundException.class, refusal(deployed, new NotFoundException("manifest unknown")));
        }
        function.setResolvedImageUri(deployed);
        assertEquals("host", startsFrom(deployed, new NotFoundException("manifest unknown")));
    }

    /** Docker's containerd image store keeps the ID alone of an image whose tag names another one. */
    @Test
    void theDockerHostsImageWithoutANameIsTheRecordedOneByItsId() {
        String id = "sha256:" + "a".repeat(64);
        String deployed = IMAGE.replaceFirst(":latest$", "@" + id);
        NotFoundException missing = new NotFoundException("manifest unknown");
        function.setResolvedImageUri(deployed);
        assertEquals(Optional.empty(), untagged(deployed, missing), "the host does not have it either");

        when(ecr.isOnlyOnDockerHost(any(), eq(id))).thenReturn(true);
        assertEquals(Optional.of(id), untagged(deployed, missing));
        assertEquals(Optional.of(id), untagged(deployed,
                new DockerClientException("Could not pull image: x: not found")));

        for (RuntimeException other : List.of(new NotFoundException("pull access denied, not found"),
                new AwsException("AccessDenied", "not found", 403), new IllegalStateException("no answer"))) {
            assertEquals(Optional.empty(), untagged(deployed, other), other.getMessage());
        }
        assertEquals(Optional.empty(), untagged(IMAGE, missing), "a tag");
        for (String recorded : new String[] {null, IMAGE, IMAGE.replaceFirst(":latest$", "@sha256:" + "b".repeat(64))}) {
            function.setResolvedImageUri(recorded);
            assertEquals(Optional.empty(), untagged(deployed, missing), recorded);
        }
    }

    @Test
    void anImageUriThatNamesADigestHasNoImageByItsId() {
        String id = "sha256:" + "a".repeat(64);
        String deployed = IMAGE.replaceFirst(":latest$", "@" + id);
        NotFoundException missing = new NotFoundException("manifest unknown");
        when(ecr.isOnlyOnDockerHost(any(), eq(id))).thenReturn(true);
        function.setResolvedImageUri(deployed);
        for (String image : new String[] {deployed, IMAGE + "@" + id, null, "busybox:latest"}) {
            function.setImageUri(image);
            assertEquals(Optional.empty(), untagged(deployed, missing), image);
        }
        for (String image : List.of(IMAGE, IMAGE.replaceFirst(":latest$", ""))) {
            function.setImageUri(image);
            assertEquals(Optional.of(id), untagged(deployed, missing), image);
        }
    }

    private Optional<String> untagged(String image, RuntimeException failure) {
        return pulls.untaggedImage(new LambdaFunctionStore.DeployedImage(
                function.getImageUri(), function.getResolvedImageUri()), image, failure);
    }

    private Class<?> refusal(String image, RuntimeException failure) {
        return assertThrows(RuntimeException.class, () -> startsFrom(image, failure)).getClass();
    }

    private String startsFrom(String image, RuntimeException failure) {
        return pulls.pull(function, image, credentials -> {
            if (credentials != null) {
                throw failure;
            }
            return "host";
        });
    }

    @Test
    void sameAccountServiceGrantWorksWithoutExecutionRoleEcrPermissions() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        repository.setRepositoryPolicyText(policy(SERVICE));
        assertPulled(IMAGE);
    }

    @Test
    void serviceGrantIsEvaluatedAsAServiceRatherThanAsTheExecutionRole() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Deny","Action":"ecr:*","Resource":"*"}}
                """)));
        repository.setRepositoryPolicyText(policy(SERVICE));
        assertPulled(IMAGE);
    }

    @Test
    void serviceGrantCannotSatisfyConditionsThatNameAnIamPrincipalArn() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        repository.setRepositoryPolicyText(policy(SERVICE.replace("\"ArnLike\":",
                "\"ArnEquals\":{\"aws:PrincipalArn\":\"" + ROLE + "\"},\"ArnLike\":")));
        assertDenied(IMAGE);
    }

    @Test
    void serviceSourceConditionsUseTheOwnedFunctionIncludingItsQualifier() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        repository.setRepositoryPolicyText(policy(SERVICE));
        function.setFunctionArn(SOURCE + ":7");
        assertPulled(IMAGE);
        function.setFunctionArn(SOURCE.replace("function:image", "function:other"));
        assertDenied(IMAGE);
    }

    @Test
    void rolePolicyDoesNotReceiveInventedServiceSourceConditions() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(READ.replace(
                "\"Resource\":\"*\"", "\"Resource\":\"*\",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\""
                        + SOURCE + "\"}}"))));
        assertDenied(IMAGE);
    }

    @Test
    void crossAccountNeedsRoleOwnerGrantAndLambdaServiceGrant() {
        String foreign = IMAGE.replace(ACCOUNT, "222222222222");
        repository.setRepositoryPolicyText(policy(SERVICE));
        assertDenied(foreign);
        String account = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::111111111111:root"},"Action":["ecr:BatchGetImage",
                "ecr:GetDownloadUrlForLayer"],"Resource":"*"}
                """;
        repository.setRepositoryPolicyText(policy(account));
        assertDenied(foreign);
        repository.setRepositoryPolicyText(policy(account + "," + SERVICE));
        assertPulled(foreign);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertDenied(foreign);
    }

    @Test
    void universalRepositoryDenyBlocksBothGrantPaths() {
        repository.setRepositoryPolicyText(policy(SERVICE + """
                ,{"Effect":"Deny","Principal":"*","Action":"ecr:*","Resource":"*"}
                """));
        assertDenied(IMAGE);
    }

    @Test
    void wireRequestsReevaluateCurrentRepositoryPolicyWithoutCachedGrant() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        repository.setRepositoryPolicyText(policy(SERVICE));
        pulls.pull(function, IMAGE, credentials -> {
            EcrRegistryAuthorization.Identity identity = auth.authenticate(header(credentials), REGION);
            assertDoesNotThrow(() -> auth.requirePermission(identity, "ecr:BatchGetImage",
                    RESOURCE, repository.getRepositoryPolicyText()));
            repository.setRepositoryPolicyText(null);
            assertThrows(AwsException.class, () -> auth.requirePermission(identity, "ecr:BatchGetImage", RESOURCE, null));
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"ecr:PutImage", "ecr:ListImages", "ecr:InitiateLayerUpload"})
    void lambdaLeaseNeverAllowsWritesOrListing(String action) {
        pulls.pull(function, IMAGE, credentials -> {
            EcrRegistryAuthorization.Identity identity = auth.authenticate(header(credentials), REGION);
            assertThrows(AwsException.class, () -> auth.requirePermission(identity, action, RESOURCE, null));
            return null;
        });
    }

    @Test
    void sourceRegionAndStoredOwnerMustMatchTheImageAndFunction() {
        function.setFunctionArn(SOURCE.replace(REGION, "us-west-2"));
        assertDenied(IMAGE);
        function.setFunctionArn(SOURCE);
        function.setAccountId("222222222222");
        assertDenied(IMAGE);
    }

    @Test
    void roleMustStillExistAndTrustLambdaEvenWithServiceRepositoryGrant() {
        repository.setRepositoryPolicyText(policy(SERVICE));
        role.setAssumeRolePolicyDocument(role.getAssumeRolePolicyDocument().replace("lambda.amazonaws.com", "ecs-tasks.amazonaws.com"));
        assertDenied(IMAGE);
        when(iam.findRole(ACCOUNT, "pull")).thenReturn(Optional.empty());
        assertDenied(IMAGE);
    }

    @Test
    void trustCheckAndCredentialUseTheSameRoleSnapshot() {
        ServiceRoleAuthorizer authorizer = mock(ServiceRoleAuthorizer.class);
        EcrWorkloadImagePull credentials = mock(EcrWorkloadImagePull.class);
        LambdaFunction changing = mock(LambdaFunction.class);
        when(changing.getFunctionArn()).thenReturn(SOURCE);
        when(changing.getAccountId()).thenReturn(ACCOUNT);
        when(changing.getRole()).thenReturn(ROLE, ROLE + "-changed");
        when(authorizer.refusal(eq(ROLE), eq(ACCOUNT), anyString(), eq(SOURCE), eq(List.of())))
                .thenReturn(Optional.empty());

        new LambdaImagePullService(config, authorizer, credentials).pull(changing, IMAGE, ignored -> "pulled");

        verify(credentials).withLambdaPull(eq(IMAGE), eq(ROLE), eq(SOURCE), isNull(), any());
        verify(changing, times(1)).getRole();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "127.0.0.1:4566/111111111111/us-east-1/image:latest",
            "[::1]:4566/111111111111/us-east-1/image:latest",
            "111111111111.dkr.ecr.us-east-1.amazonaws.com:443/image:latest",
            "127.0.0.2:4566/111111111111/us-east-1/image:latest",
            "111111111111.dkr.ecr.us-east-1.localhost/image:latest"
    })
    void alternateRoutableEcrEndpointsCannotSkipTheRoleCheck(String image) {
        assertPulled(image);
        when(iam.findRole(ACCOUNT, "pull")).thenReturn(Optional.empty());
        assertDenied(image);
    }

    @Test
    void iamOffAndNonEcrPreserveTheOriginalCredentialPath() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals("original", pulls.pull(function, IMAGE, credentials -> {
            assertNull(credentials);
            return "original";
        }));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        assertNull(pulls.pull(function, "example.invalid/image:1", credentials -> credentials));
        verifyNoInteractions(iam, ecr, request);
    }

    /**
     * A path-style reference on a host Floci serves under ({@code floci.hostname}, here {@code floci:4566}) takes the
     * role check; the same layout on a third-party registry is not an ECR image and is never given a pull lease.
     */
    @Test
    void aServedPathStyleHostTakesTheRoleCheckAndAThirdPartyHostGetsNoLease() {
        String served = "floci:4566/111111111111/us-east-1/image:latest";
        String thirdParty = "registry.example.com/111111111111/us-east-1/image:latest";
        assertNull(pulls.pull(function, served, credentials -> credentials));
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(config.port()).thenReturn(4566);

        assertPulled(served);
        assertNull(pulls.pull(function, thirdParty, credentials -> credentials));
        when(iam.findRole(ACCOUNT, "pull")).thenReturn(Optional.empty());
        assertDenied(served);
    }

    private void assertPulled(String image) {
        AtomicReference<String> issued = new AtomicReference<>();
        assertEquals("pulled", pulls.pull(function, image, credentials -> {
            assertNotNull(credentials);
            issued.set(header(credentials));
            EcrRegistryAuthorization.Identity identity = auth.authenticate(issued.get(), REGION);
            String resource = RESOURCE.replace(ACCOUNT, EcrRegistryManager.ecrImage(image, config).orElseThrow().registryId());
            assertDoesNotThrow(() -> auth.requirePermission(identity,
                    "ecr:BatchGetImage", resource, repository.getRepositoryPolicyText()));
            assertDoesNotThrow(() -> auth.requirePermission(identity,
                    "ecr:BatchCheckLayerAvailability", resource, repository.getRepositoryPolicyText()));
            return "pulled";
        }));
        assertThrows(AwsException.class, () -> auth.authenticate(issued.get(), REGION));
    }

    private void assertDenied(String image) {
        assertThrows(AwsException.class, () -> pulls.pull(function, image, credentials -> fail("Denied before cache access")));
    }

    private static String policy(String statements) {
        return "{\"Statement\":[" + statements + "]}";
    }

    private static String header(Supplier<AuthConfig> credentials) {
        return header(credentials.get());
    }

    private static String header(AuthConfig credentials) {
        return "Basic " + Base64.getEncoder().encodeToString(
                ("AWS:" + credentials.getPassword()).getBytes(StandardCharsets.UTF_8));
    }
}
