package io.floci.aws.services.firehose;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.SchemaConfiguration;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A delivery stream reads its Kinesis source as the source's role, decided by the real authorizer: the role has to
 * trust {@code firehose.amazonaws.com}, be allowed {@code kinesis:DescribeStream}, {@code kinesis:GetShardIterator} and
 * {@code kinesis:GetRecords} on the stream, and, for another account's stream, be named by the stream's resource policy
 * as well. A delivery stream with no role, or a role that does not exist, reads nothing. Its transform function is
 * invoked as the processor's role and its Glue table read as the schema's role, decided the same way.
 */
class FirehoseRoleAuthorizationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER = "444455556666";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/firehose-source";
    private static final String DELIVERY_STREAM = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/orders";
    private static final String OWN_STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders-in";
    private static final String OTHER_STREAM = "arn:aws:kinesis:us-east-1:" + OTHER + ":stream/orders-in";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
            "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}}""".formatted(ACCOUNT);
    private static final List<String> READS = List.of("kinesis:DescribeStream", "kinesis:GetShardIterator",
            "kinesis:GetRecords");
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:transform:live";
    private static final String OTHER_FUNCTION = "arn:aws:lambda:us-east-1:" + OTHER + ":function:transform";
    private static final List<String> INVOKE = List.of("lambda:InvokeFunction");
    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");

    private final Map<String, IamService.CallerArns> sessions = new HashMap<>();
    private IamService iam;
    private IamRole role;
    private ResourcePolicyProvider provider;
    private FirehoseDeliveryAccess access;
    private DeliveryStreamDescription stream;
    private IamEnforcementFilter enforcement;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig emulator = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(emulator.services().iam().enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        role = new IamRole();
        role.setArn(ROLE);
        role.setRoleName("firehose-source");
        role.setRoleId("AROAEXAMPLE");
        role.setAssumeRolePolicyDocument(TRUST);
        doAnswer(invocation -> {
            String arn = invocation.getArgument(4);
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            sessions.put(invocation.getArgument(1), new IamService.CallerArns(
                    AwsArnUtils.Arn.global(parsed.partition(), "sts", parsed.accountId(),
                            "assumed-role/firehose-source/" + invocation.getArgument(7)).toString(), arn,
                    IamService.CallerArns.TYPE_ASSUMED_ROLE, invocation.getArgument(8), null, false)
                    .withTokenIssueTime(NOW).withPrincipalTags(role.getTags()));
            return null;
        }).when(iam).registerSessionForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(Instant.class), isNull(), anyString(), nullable(String.class));
        when(iam.resolveCallerArns(anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(sessions.get(invocation.getArgument(0))));
        when(iam.resolveCallerContext(anyString(), any(Instant.class)))
                .thenAnswer(invocation -> iam.resolvePrincipalContext(ROLE));
        doAnswer(invocation -> {
            sessions.remove(invocation.getArgument(1));
            return null;
        }).when(iam).unregisterSession(anyString(), anyString());
        when(iam.findRole(ACCOUNT, "firehose-source")).thenReturn(Optional.of(role));
        allow(READS);
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(NOW);
        ServiceRoleCallAuthorizer authorizer = new ServiceRoleCallAuthorizer(emulator, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), evaluator, providers, scps,
                conditions, clock);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        access = new FirehoseDeliveryAccess(authorizer, enforcement, mock(KinesisKeyAuthorizer.class));
        stream = new DeliveryStreamDescription();
        stream.setDeliveryStreamARN(DELIVERY_STREAM);
        stream.setAccountId(ACCOUNT);
    }

    @Test
    void aRoleAllowedTheThreeReadActionsMayReadItsOwnAccountsStream() {
        assertDoesNotThrow(() -> access.requireSourceRead(stream, ROLE, OWN_STREAM));
    }

    @Test
    void aRoleWithoutOneOfTheReadActionsIsRefusedNamingTheActionWhicheverItIs() {
        for (String missing : READS) {
            allow(READS.stream().filter(action -> !action.equals(missing)).toList());

            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> access.requireSourceRead(stream, ROLE, OWN_STREAM));

            assertTrue(refused.getMessage().contains(missing), refused.getMessage());
            assertTrue(refused.getMessage().contains(OWN_STREAM), refused.getMessage());
        }
    }

    @Test
    void aRoleAllowedAnotherStreamButNotThisOneIsRefused() {
        allowOn(READS, OWN_STREAM.replace("orders-in", "other"));

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, ROLE, OWN_STREAM));
    }

    @Test
    void aRoleThatDoesNotTrustFirehoseIsRefusedWhateverItsPoliciesAllow() {
        role.setAssumeRolePolicyDocument(TRUST.replace("firehose.amazonaws.com", "lambda.amazonaws.com"));

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, ROLE, OWN_STREAM));
    }

    @Test
    void aTrustPolicyConditionedOnAnotherDeliveryStreamIsRefused() {
        role.setAssumeRolePolicyDocument(TRUST.replace("\"StringEquals\":{", "\"ArnEquals\":{\"aws:SourceArn\":\""
                + DELIVERY_STREAM.replace("orders", "elsewhere") + "\"},\"StringEquals\":{"));

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, ROLE, OWN_STREAM));
    }

    @Test
    void aSourceWithNoRoleIsRefused() {
        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, null, OWN_STREAM));
        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, "", OWN_STREAM));
    }

    @Test
    void aRoleThatDoesNotExistIsRefused() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/deleted";

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, missing, OWN_STREAM));
    }

    @Test
    void aRoleOfAnotherAccountIsRefused() {
        String foreign = "arn:aws:iam::" + OTHER + ":role/firehose-source";

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, foreign, OWN_STREAM));
    }

    @Test
    void anotherAccountsStreamWithNoPolicyIsRefusedHoweverMuchTheRolesOwnPoliciesAllow() {
        allowOn(READS, OTHER_STREAM);

        assertThrows(IllegalStateException.class, () -> access.requireSourceRead(stream, ROLE, OTHER_STREAM));
    }

    @Test
    void aRoleAllowedToInvokeTheFunctionVersionTheProcessorNamesMayInvokeIt() {
        allowOn(INVOKE, FUNCTION);

        assertEquals(Optional.empty(), access.transformRefusal(stream, ROLE, FUNCTION));
        assertEquals("Lambda.InvokeAccessDenied", transformRefusal(ROLE, FUNCTION.replace(":live", "")));
    }

    @Test
    void aRoleNotAllowedToInvokeTheFunctionIsRefusedWithTheGuidesInvokeError() {
        FirehoseDeliveryAccess.Refusal refusal = access.transformRefusal(stream, ROLE, FUNCTION).orElseThrow();

        assertEquals("Lambda.InvokeAccessDenied", refusal.code());
        assertEquals("Access was denied. Ensure that the access policy allows access to the Lambda function.",
                refusal.message());
    }

    @Test
    void aRoleFirehoseCannotAssumeIsRefusedTheTransformWithTheGuidesAssumeRoleError() {
        allow(INVOKE);
        role.setAssumeRolePolicyDocument(TRUST.replace(ACCOUNT, OTHER));

        assertEquals("Lambda.AssumeRoleAccessDenied", transformRefusal(ROLE, FUNCTION));
        assertEquals("Lambda.AssumeRoleAccessDenied", transformRefusal(ROLE + "-deleted", FUNCTION));
        assertEquals("Lambda.AssumeRoleAccessDenied", transformRefusal(null, FUNCTION));
        assertEquals("Lambda.AssumeRoleAccessDenied", transformRefusal(ROLE.replace(ACCOUNT, OTHER), FUNCTION));
    }

    @Test
    void anotherAccountsFunctionNeedsItsOwnPolicyAsWellAsTheRoles() {
        allow(INVOKE);
        assertEquals("Lambda.InvokeAccessDenied", transformRefusal(ROLE, OTHER_FUNCTION));

        when(provider.getResourcePolicies(anyString(), eq(OTHER_FUNCTION))).thenReturn(List.of(new ResourcePolicy("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(ROLE, OTHER_FUNCTION), OTHER)));
        assertEquals(Optional.empty(), access.transformRefusal(stream, ROLE, OTHER_FUNCTION));

        allow(READS);
        assertEquals("Lambda.InvokeAccessDenied", transformRefusal(ROLE, OTHER_FUNCTION));
    }

    @Test
    void theGlueTableIsReadOnlyByARoleAllowedTheCatalogTheDatabaseAndTheTable() {
        String glue = "arn:aws:glue:eu-west-1:" + ACCOUNT + ":";
        List<String> needed = List.of(glue + "catalog", glue + "database/db", glue + "table/db/events");
        allowOn(List.of("glue:GetTable"), String.join("\",\"", needed));
        assertEquals(Optional.empty(), access.tableReadRefusal(stream, schema(ROLE), "eu-west-1"));
        assertEquals("DataFormatConversion.AccessDenied", tableRefusal(ROLE, "us-east-1").code());

        for (String missing : needed) {
            allowOn(List.of("glue:GetTable"), String.join("\",\"", needed.stream()
                    .filter(resource -> !resource.equals(missing)).toList()));

            assertEquals("Access was denied when calling Glue. Please ensure that the role specified in the data "
                    + "format conversion configuration has the necessary permissions.",
                    tableRefusal(ROLE, "eu-west-1").message(), missing);
        }
    }

    @Test
    void theGlueTableIsCheckedInTheLowerCaseGlueStoresItsNamesIn() {
        SchemaConfiguration spelled = schema(ROLE);
        spelled.setDatabaseName("DB");
        spelled.setTableName("Events");
        String glue = "arn:aws:glue:eu-west-1:" + ACCOUNT + ":";
        allowOn(List.of("glue:GetTable"), glue + "catalog\",\"" + glue + "database/db\",\"" + glue + "table/db/events");
        assertEquals(Optional.empty(), access.tableReadRefusal(stream, spelled, "eu-west-1"));
        allowOn(List.of("glue:GetTable"), glue + "catalog\",\"" + glue + "database/DB\",\"" + glue + "table/DB/Events");
        assertTrue(access.tableReadRefusal(stream, spelled, "eu-west-1").isPresent());
    }

    @Test
    void aSchemaRoleThatDoesNotTrustFirehoseOrDoesNotExistReadsNoTable() {
        allow(List.of("glue:GetTable"));
        assertEquals("DataFormatConversion.InvalidGlueRole", tableRefusal(ROLE + "-deleted", "us-east-1").code());
        FirehoseDeliveryAccess.Refusal foreign = tableRefusal(ROLE.replace(ACCOUNT, OTHER), "us-east-1");
        assertEquals("DataFormatConversion.AccessDenied", foreign.code());

        role.setAssumeRolePolicyDocument(TRUST.replace("firehose.amazonaws.com", "glue.amazonaws.com"));

        assertEquals("Access was denied when assuming role. Please ensure that the role specified in the data format "
                + "conversion configuration has granted the Firehose service permission to assume it.",
                tableRefusal(ROLE, "us-east-1").message());
    }

    @Test
    void theSchemaOfARegistryIsReadOnlyByARoleAllowedItsRegistryAndItself() {
        String registry = "arn:aws:glue:us-east-1:" + ACCOUNT + ":registry/events";
        String registered = "arn:aws:glue:us-east-1:" + ACCOUNT + ":schema/events/order";
        allowOn(List.of("glue:GetSchemaVersion"), registered);
        assertEquals("DataFormatConversion.AccessDenied", access.registryReadRefusal(stream, schema(ROLE),
                List.of(registry, registered)).orElseThrow().code());

        allow(List.of("glue:GetSchemaVersion"));
        assertEquals(Optional.empty(), access.registryReadRefusal(stream, schema(ROLE), List.of(registry, registered)));
        assertEquals("DataFormatConversion.AccessDenied", access.registryReadRefusal(stream, schema(ROLE),
                List.of()).orElseThrow().code());
    }

    @Test
    void withEnforcementOffNoRoleIsAsked() {
        when(enforcement.enforces()).thenReturn(false);

        assertEquals(Optional.empty(), access.transformRefusal(stream, null, FUNCTION));
        assertEquals(Optional.empty(), access.tableReadRefusal(stream, schema(null), "us-east-1"));
        assertEquals(Optional.empty(), access.registryReadRefusal(stream, schema(null), List.of()));
    }

    private String transformRefusal(String roleArn, String functionArn) {
        return access.transformRefusal(stream, roleArn, functionArn).orElseThrow().code();
    }

    private FirehoseDeliveryAccess.Refusal tableRefusal(String roleArn, String region) {
        return access.tableReadRefusal(stream, schema(roleArn), region).orElseThrow();
    }

    private static SchemaConfiguration schema(String roleArn) {
        SchemaConfiguration schema = new SchemaConfiguration();
        schema.setRoleArn(roleArn);
        schema.setDatabaseName("db");
        schema.setTableName("events");
        return schema;
    }

    private void allow(List<String> actions) {
        allowOn(actions, "*");
    }

    private void allowOn(List<String> actions, String resource) {
        String actionList = String.join("\",\"", actions);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":["%s"],"Resource":["%s"]}}"""
                .formatted(actionList, resource))));
    }
}
