package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.function.Function;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #2675: resolving an AWS::Lambda::Function whose Code points at S3 checked the object by
 * calling getObject and discarding the result, so the package was read in full twice per stack
 * operation, once here and once by LambdaService during CreateFunction. The check only needs to
 * know whether the object is readable, which headObject answers without reading the body.
 *
 * <p>Uses the mocked-service provisioner approach of CloudFormationLambdaLegacyNameModeTest,
 * because how many times a service is called is not observable through the HTTP integration tests.
 */
class CloudFormationLambdaS3CodeProbeTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK_NAME = "test-stack";
    private static final String BUCKET = "pkg";
    private static final String KEY = "fn.zip";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private S3Service s3Service;
    private LambdaService lambdaService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        s3Service = mock(S3Service.class);
        lambdaService = mock(LambdaService.class);
        when(lambdaService.createFunction(anyString(), anyMap(), nullable(Caller.class)))
                .thenAnswer(inv -> lambdaFunction((String) ((Map<?, ?>) inv.getArgument(1)).get("FunctionName")));
        // Built through the fixture rather than by positional nulls: AWS::Lambda::Function is
        // still served by the provisioner's own switch, so an empty registry is correct here.
        provisioner = CfnProvisionerFixture.builder()
                .s3(s3Service)
                .lambda(lambdaService)
                .objectMapper(mapper)
                .build();
    }

    @Test
    void theCodeProbeReadsMetadataOnlyAndNeverTheBody() {
        when(s3Service.headObject(BUCKET, KEY, null)).thenReturn(new S3Object());

        StackResource result = provision();

        assertEquals("CREATE_COMPLETE", result.getStatus());
        verify(s3Service).headObject(BUCKET, KEY, null);
        // The body is LambdaService's to read during CreateFunction. Reading it here too is a
        // second full copy of the package per Lambda per stack operation.
        verify(s3Service, never()).getObject(anyString(), anyString());
        verify(s3Service, never()).getObject(anyString(), anyString(), any());
    }

    @Test
    void anUnreadableObjectStillFailsTheResource() {
        // The probe changed from getObject to headObject, but both resolve the object through the
        // same metadata lookup, so the failure behaviour established in #2648 must be unchanged.
        when(s3Service.headObject(BUCKET, KEY, null))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));

        StackResource result = provision();

        assertEquals("CREATE_FAILED", result.getStatus());
        verify(lambdaService, never()).createFunction(anyString(), anyMap(), nullable(Caller.class));
    }

    @Test
    void theVersionTheTemplateNamesReachesLambdaAndIsPartOfTheCodesIdentity() {
        when(s3Service.headObject(BUCKET, KEY, "v1")).thenReturn(new S3Object());

        StackResource result = provision(", \"S3ObjectVersion\": \"v1\"");

        assertEquals("CREATE_COMPLETE", result.getStatus());
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.captor();
        verify(lambdaService).createFunction(eq(REGION), request.capture(), nullable(Caller.class));
        assertEquals(Map.of("S3Bucket", BUCKET, "S3Key", KEY, "S3ObjectVersion", "v1"),
                request.getValue().get("Code"));
        assertEquals("s3:" + BUCKET + "\n" + KEY + "\nv1", result.getAttributes().get("FlociLambdaCodeIdentity"));
    }

    @Test
    void codeTheCallerMayNotReadIsNotReplacedByTheStub() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().allowStubLambdaCode()).thenReturn(true);
        provisioner = CfnProvisionerFixture.builder()
                .s3(s3Service)
                .lambda(lambdaService)
                .objectMapper(mapper)
                .config(config)
                .build();
        when(s3Service.headObject(BUCKET, KEY, null)).thenReturn(new S3Object());
        when(lambdaService.createFunction(anyString(), anyMap(), nullable(Caller.class)))
                .thenThrow(new AwsException("AccessDeniedException", "not authorized", 403));

        StackResource result = provision();

        assertEquals("CREATE_FAILED", result.getStatus());
        verify(lambdaService, times(1)).createFunction(anyString(), anyMap(), nullable(Caller.class));
    }

    private StackResource provision() {
        return provision("");
    }

    private StackResource provision(String version) {
        String props = """
                {
                  "FunctionName": "probe-fn",
                  "Runtime": "nodejs20.x",
                  "Handler": "index.handler",
                  "Role": "arn:aws:iam::000000000000:role/r",
                  "Code": {"S3Bucket": "%s", "S3Key": "%s"%s}
                }
                """.formatted(BUCKET, KEY, version);
        return provisioner.provision("Function", "AWS::Lambda::Function", props(props), engine(),
                REGION, ACCOUNT_ID, STACK_NAME, null, Map.of());
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine(
                ACCOUNT_ID, REGION, STACK_NAME, "stack/id",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    private static LambdaFunction lambdaFunction(String name) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setFunctionArn("arn:aws:lambda:" + REGION + ":" + ACCOUNT_ID + ":function:" + name);
        return fn;
    }
}
