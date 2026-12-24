package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement a function's execution role must be one Lambda can assume: its trust policy has to let
 * {@code lambda.amazonaws.com} assume it, read with the function's ARN as {@code aws:SourceArn} and its account as
 * {@code aws:SourceAccount}. CreateFunction and UpdateFunctionConfiguration refuse another role as Lambda does, and
 * no execution-role session is minted for one whose trust policy changed since.
 */
class LambdaExecutionRoleTrustTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String ORDERS = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:orders";
    private static final String BILLING = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:billing";
    private static final String CANNOT_BE_ASSUMED = "The role defined for the function cannot be assumed by Lambda.";
    private static final String TRUSTS_LAMBDA = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String TRUSTS_EC2_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String TRUSTS_LAMBDA_FOR_ORDERS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole",
              "Condition":{"ArnLike":{"aws:SourceArn":"%s"},"StringEquals":{"aws:SourceAccount":"%s"}}}]}"""
            .formatted(ORDERS, ACCOUNT);

    @TempDir
    Path code;

    private IamService iamService;
    private EmulatorConfig config;
    private EmulatorConfig.IamServiceConfig iamConfig;
    private LambdaExecutionRoleTrust trust;

    @BeforeEach
    void setUp() {
        iamService = mock(IamService.class);
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.defaultTimeoutSeconds()).thenReturn(3);
        when(lambda.defaultMemoryMb()).thenReturn(LambdaFunction.MIN_MEMORY_MB);
        when(lambda.executor()).thenReturn("docker");
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        trust = new LambdaExecutionRoleTrust(config, iamService, new AssumeRolePolicyEvaluator(
                JacksonConfig.jsonMapper(), new IamPolicyEvaluator(JacksonConfig.jsonMapper())));
    }

    private String role(String name, String trustPolicy) {
        return role(ACCOUNT, name, trustPolicy);
    }

    private String role(String account, String name, String trustPolicy) {
        String arn = "arn:aws:iam::" + account + ":role/" + name;
        IamRole role = new IamRole();
        role.setRoleName(name);
        role.setRoleId("AROA" + name.toUpperCase());
        role.setArn(arn);
        role.setAssumeRolePolicyDocument(trustPolicy);
        when(iamService.findRole(account, name)).thenReturn(Optional.of(role));
        return arn;
    }

    // Catches: a function's role ARN of another partition taken for the stored role, which passes its trust check and
    // mints its execution-role session.
    @Test
    void aRoleArnOfAnotherPartitionIsNoRoleLambdaCanAssumeOrMintASessionFor() {
        String held = role("lambda", TRUSTS_LAMBDA);
        String otherPartition = "arn:aws-cn:" + held.substring("arn:aws:".length());

        assertThrows(AwsException.class, () -> trust.requireAssumable(otherPartition, ORDERS));
        assertDoesNotThrow(() -> trust.requireAssumable(held, ORDERS));

        LambdaExecutionRoleCredentials credentials = new LambdaExecutionRoleCredentials(iamService,
                mock(LambdaExecutionRoleTrust.class), config);
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("orders");
        function.setFunctionArn(ORDERS);
        function.setAccountId(ACCOUNT);
        function.setRole(otherPartition);

        assertThrows(IllegalArgumentException.class, () -> credentials.forFunction(function));
        verify(iamService, never()).registerLambdaExecutionRoleSession(anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any(), any(), any());
        function.setRole(held);
        assertTrue(credentials.forFunction(function).isPresent());
    }

    @Test
    void aRoleTrustingOnlyAnotherServiceCannotBeAssumedByLambda() {
        String role = role("ec2-only", TRUSTS_EC2_ONLY);

        AwsException refused = assertThrows(AwsException.class, () -> trust.requireAssumable(role, ORDERS));

        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        assertDoesNotThrow(() -> trust.requireAssumable(role("lambda", TRUSTS_LAMBDA), ORDERS));
    }

    @Test
    void aTrustPolicyNamingOneFunctionAdmitsThatFunctionAndItsVersionsOnly() {
        String role = role("orders-only", TRUSTS_LAMBDA_FOR_ORDERS);

        assertDoesNotThrow(() -> trust.requireAssumable(role, ORDERS));
        assertDoesNotThrow(() -> trust.requireAssumable(role, ORDERS + ":7"));
        assertThrows(AwsException.class, () -> trust.requireAssumable(role, BILLING));
    }

    /**
     * A role IAM does not hold, or one named under another path than its own, cannot be assumed either; with IAM
     * enforcement off nothing is decided, the fallback a function without a known role gets staying as it was.
     */
    @Test
    void aRoleIamDoesNotHoldCannotBeAssumedUnderEnforcementOnly() {
        String untrusted = role("ec2-only", TRUSTS_EC2_ONLY);
        role("lambda", TRUSTS_LAMBDA);
        when(iamService.findRole(ACCOUNT, "unknown")).thenReturn(Optional.empty());
        String unknown = "arn:aws:iam::" + ACCOUNT + ":role/unknown";
        String elsewhere = "arn:aws:iam::" + ACCOUNT + ":role/service-role/lambda";

        AwsException refused = assertThrows(AwsException.class, () -> trust.requireAssumable(unknown, ORDERS));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        assertThrows(AwsException.class, () -> trust.requireAssumable(elsewhere, ORDERS));
        assertThrows(AwsException.class, () -> trust.requireAssumable(null, ORDERS));

        when(iamConfig.enforcementEnabled()).thenReturn(false);
        assertDoesNotThrow(() -> trust.requireAssumable(unknown, ORDERS));
        assertDoesNotThrow(() -> trust.requireAssumable(untrusted, ORDERS));
    }

    /**
     * Another account's role is none a function can have, even one whose trust policy admits Lambda: "You can only use
     * the PassRole permission to pass an IAM role to a service that shares the same AWS account" (IAM user guide). It
     * is refused at the check, at CreateFunction and when an environment starts; the same role in the function's own
     * account is accepted, and with IAM enforcement off nothing is decided.
     */
    @Test
    void anotherAccountsRoleIsRefusedUnderEnforcementOnly() {
        String foreign = role(OTHER_ACCOUNT, "lambda", TRUSTS_LAMBDA);
        String own = role("lambda", TRUSTS_LAMBDA);
        LambdaService service = service();
        LambdaExecutionRoleCredentials credentials = new LambdaExecutionRoleCredentials(iamService, trust,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("orders");
        function.setFunctionArn(ORDERS);
        function.setAccountId(ACCOUNT);
        function.setRole(foreign);

        AwsException refused = assertThrows(AwsException.class, () -> trust.requireAssumable(foreign, ORDERS));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        assertThrows(AwsException.class, () -> service.createFunction(REGION, imageFunction("orders", foreign)));
        assertThrows(AwsException.class, () -> credentials.forFunction(function));
        assertDoesNotThrow(() -> trust.requireAssumable(own, ORDERS));

        when(iamConfig.enforcementEnabled()).thenReturn(false);
        assertDoesNotThrow(() -> trust.requireAssumable(foreign, ORDERS));
    }

    @Test
    void createFunctionRefusesARoleIamDoesNotHoldUnderEnforcementOnly() {
        LambdaService service = service();
        when(iamService.findRole(ACCOUNT, "unknown")).thenReturn(Optional.empty());
        String unknown = "arn:aws:iam::" + ACCOUNT + ":role/unknown";

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, imageFunction("orders", unknown)));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty(), "a refused function is not stored");

        when(iamConfig.enforcementEnabled()).thenReturn(false);
        service.createFunction(REGION, imageFunction("orders", unknown));
        assertEquals(unknown, service.getFunction(REGION, "orders").getRole());
    }

    /**
     * A role deleted after the function was created is refused when an environment would start, under enforcement:
     * no session is minted, and the refusal is thrown rather than leaving the function to the fallback credentials.
     */
    @Test
    void aRoleDeletedAfterCreateIsRefusedWhenAnEnvironmentStarts() {
        LambdaExecutionRoleCredentials credentials = new LambdaExecutionRoleCredentials(iamService, trust,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("orders");
        function.setFunctionArn(ORDERS);
        function.setAccountId(ACCOUNT);
        function.setRole(role("deleted-later", TRUSTS_LAMBDA));
        assertTrue(credentials.forFunction(function).isPresent());

        when(iamService.findRole(ACCOUNT, "deleted-later")).thenReturn(Optional.empty());
        AwsException refused = assertThrows(AwsException.class, () -> credentials.forFunction(function));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());

        when(iamConfig.enforcementEnabled()).thenReturn(false);
        assertTrue(credentials.forFunction(function).isEmpty(), "with enforcement off the fallback stays");
    }

    @Test
    void createFunctionAndUpdateFunctionConfigurationRefuseARoleLambdaCannotAssume() {
        LambdaService service = service();
        String untrusted = role("ec2-only", TRUSTS_EC2_ONLY);
        String trusted = role("lambda", TRUSTS_LAMBDA);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, imageFunction("orders", untrusted)));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty(), "a refused function is not stored");

        service.createFunction(REGION, imageFunction("orders", trusted));
        AwsException updateRefused = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "orders", Map.of("Role", untrusted)));
        assertEquals(CANNOT_BE_ASSUMED, updateRefused.getMessage());
        assertEquals(trusted, service.getFunction(REGION, "orders").getRole(), "a refused update changes nothing");
    }

    @Test
    void noSessionIsMintedForARoleWhoseTrustNoLongerAdmitsLambda() {
        LambdaExecutionRoleCredentials credentials = new LambdaExecutionRoleCredentials(iamService, trust,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("orders");
        function.setFunctionArn(ORDERS);
        function.setAccountId(ACCOUNT);
        function.setRole(role("orders-only", TRUSTS_LAMBDA_FOR_ORDERS));
        assertTrue(credentials.forFunction(function).isPresent());

        function.setRole(role("ec2-only", TRUSTS_EC2_ONLY));
        AwsException refused = assertThrows(AwsException.class, () -> credentials.forFunction(function));
        assertEquals(CANNOT_BE_ASSUMED, refused.getMessage());
        verify(iamService, never()).registerLambdaExecutionRoleSession(anyString(), anyString(), anyString(),
                anyString(), eq(function.getRole()), any(), any(), any(), any());
    }

    private LambdaService service() {
        LambdaFunctionStore functions = new LambdaFunctionStore(new InMemoryStorage<>());
        return new LambdaService(functions, null, new LambdaConcurrencyLimiter(), new WarmPool(), new CodeStore(code),
                new ZipExtractor(), config, new RegionResolver(REGION, ACCOUNT), null, null,
                new LambdaTargetResolver(functions, null), null, null, null, null, null, null, null, null, null, null,
                JacksonConfig.jsonMapper(), null, null, null, trust);
    }

    private static Map<String, Object> imageFunction(String name, String role) {
        return Map.of("FunctionName", name, "PackageType", "Image", "Role", role,
                "Code", Map.of("ImageUri", "public.ecr.aws/lambda/nodejs:20"));
    }
}
