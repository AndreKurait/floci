package io.floci.aws.services.firehose;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A delivery stream reads its Kinesis source as the source's role, decided by the real authorizer: the role has to
 * trust {@code firehose.amazonaws.com}, be allowed {@code kinesis:DescribeStream}, {@code kinesis:GetShardIterator} and
 * {@code kinesis:GetRecords} on the stream, and, for another account's stream, be named by the stream's resource policy
 * as well. A delivery stream with no role, or a role that does not exist, reads nothing.
 */
class FirehoseSourceRoleAuthorizationTest {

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
    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");

    private final Map<String, IamService.CallerArns> sessions = new HashMap<>();
    private IamService iam;
    private IamRole role;
    private ResourcePolicyProvider provider;
    private FirehoseDeliveryAccess access;
    private DeliveryStreamDescription stream;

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
        provider = mock(ResourcePolicyProvider.class);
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
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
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

    private void allow(List<String> actions) {
        allowOn(actions, "*");
    }

    private void allowOn(List<String> actions, String resource) {
        String actionList = String.join("\",\"", actions);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":["%s"],"Resource":"%s"}}"""
                .formatted(actionList, resource))));
    }
}
