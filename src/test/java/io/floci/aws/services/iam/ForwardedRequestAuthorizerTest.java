package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.IamAuthorizedActions.ForwardedContext;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The requests a service makes are decided on what the holding resource's name of the key resolves to in that
 * resource's own account and Region, for a signer, for the role an integration calls as and for the service itself.
 */
class ForwardedRequestAuthorizerTest {

    private static final String OWNER = "222222222222";
    private static final String REGION = "eu-west-1";
    private static final String HOLDER = "arn:aws:secretsmanager:" + REGION + ":" + OWNER + ":secret:held-AbCdEf";
    private static final String KEY = "arn:aws:kms:" + REGION + ":" + OWNER + ":key/1";
    private static final String ALIAS = "alias/held";
    private static final String SIGNED = "AWS4-HMAC-SHA256 Credential=AKIA/20260101/" + REGION
            + "/secretsmanager/aws4_request";
    private static final String ROLE = "arn:aws:iam::111111111111:role/caller";
    private static final CallerContext POLICIES = CallerContext.of(List.of("{\"Statement\":[]}"));
    private static final CallerArns SESSION_ARNS = CallerArns.accountRoot(
            "arn:aws:sts::111111111111:assumed-role/stack/AWSCloudFormation", "111111111111");
    private static final Forwarded GENERATE =new Forwarded("kms:GenerateDataKey", "key", "kms:ViaService",
            "secretsmanager", false, null, null, null);
    private static final Forwarded DECRYPT = new Forwarded("kms:Decrypt", "key", "kms:ViaService", "secretsmanager",
            false, null, null, new ForwardedContext("EncryptionContext", null, null, null, false,
                    Map.of("SecretARN", "arn", "SecretVersionId", "given")));
    private static final Map<String, String> VERSION = Map.of("SecretVersionId", "v1");
    private static final String REGISTER = "application-autoscaling:RegisterScalableTarget";
    private static final Decision ALLOWED = new Decision.Allowed();
    private static final Decision REFUSED = new Decision.Refused("refused");

    private final IamEnforcementFilter filter = mock(IamEnforcementFilter.class);
    private final RoleResourceAccessAuthorizer roles = mock(RoleResourceAccessAuthorizer.class);
    private final ServiceCallAuthorizer services = mock(ServiceCallAuthorizer.class);
    private final IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
    private final ResourceArnBuilder arns = mock(ResourceArnBuilder.class);
    private final StoredResourceArns kms = mock(StoredResourceArns.class);
    private final ForwardedRequestAuthorizer authorizer = new ForwardedRequestAuthorizer(filter, roles, services,
            conditions, arns);

    @BeforeEach
    void setUp() {
        when(filter.enforces()).thenReturn(true);
        when(arns.storedResourceArns("kms")).thenReturn(kms);
        when(kms.findInAccount("key", List.of(ALIAS), OWNER, REGION)).thenReturn(Optional.of(KEY));
        when(filter.forwardedRefusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(roles.forwardedRefusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void aSignerIsCheckedForEachRequestOnTheHoldersKey() {
        when(filter.forwardedRefusal(eq(SIGNED), eq(DECRYPT), eq(KEY), eq(REGION), any()))
                .thenReturn(Optional.of("refused"));

        assertEquals(REFUSED, authorizer.decide(Caller.signer(SIGNED), List.of(GENERATE, DECRYPT), ALIAS, HOLDER,
                VERSION));

        verify(filter).forwardedRefusal(eq(SIGNED), eq(GENERATE), eq(KEY), eq(REGION), isNull());
        verifyNoInteractions(roles, services);
    }

    @Test
    void aRoleIsCheckedAsASignerIs() {
        when(roles.forwardedRefusal(eq(ROLE), eq(DECRYPT), eq(KEY), eq(REGION), any()))
                .thenReturn(Optional.of("refused"));

        assertEquals(REFUSED, authorizer.decide(Caller.role(ROLE), List.of(DECRYPT), ALIAS, HOLDER, VERSION));
        assertEquals(ALLOWED, authorizer.decide(Caller.role(ROLE), List.of(GENERATE), ALIAS, HOLDER));
    }

    /** A session IAM resolved, as a stack acts, is decided by its own policies and not by a signature or a role name. */
    @Test
    void aSessionIsCheckedForEachRequestOnTheHoldersKeyWithItsOwnPolicies() {
        when(roles.forwardedSessionRefusal(eq(POLICIES), eq(SESSION_ARNS), eq(DECRYPT), eq(KEY), eq(REGION), any()))
                .thenReturn(Optional.of("refused"));
        Caller session = Caller.session(POLICIES, SESSION_ARNS);

        assertEquals(REFUSED, authorizer.decide(session, List.of(GENERATE, DECRYPT), ALIAS, HOLDER, VERSION));
        assertEquals(ALLOWED, authorizer.decide(session, List.of(GENERATE), ALIAS, HOLDER));

        verify(roles, times(2)).forwardedSessionRefusal(eq(POLICIES), eq(SESSION_ARNS), eq(GENERATE), eq(KEY),
                eq(REGION), isNull());
        verify(roles).forwardedSessionRefusal(eq(POLICIES), eq(SESSION_ARNS), eq(DECRYPT), eq(KEY), eq(REGION),
                eq(DECRYPT.context().request(HOLDER, VERSION)));
        verify(roles, never()).forwardedRefusal(any(), any(), any(), any(), any());
        verifyNoInteractions(services);
        verify(filter, never()).forwardedRefusal(any(), any(), any(), any(), any());
    }

    /** The key's policy alone decides a service's own request, with the encryption context and the source it names. */
    @Test
    void aServiceIsDecidedByTheKeysPolicyWithTheRequestsKeys() {
        Map<String, List<String>> carried = Map.of("kms:EncryptionContext:SecretVersionId", List.of("v1"));
        Map<String, List<String>> keys = Map.of("kms:EncryptionContext:SecretVersionId", List.of("v1"),
                "aws:ResourceTag/team", List.of("a"));
        when(conditions.carriedConditions(DECRYPT, DECRYPT.context().request(HOLDER, VERSION), REGION, OWNER))
                .thenReturn(carried);
        when(conditions.withResourceContext(carried, "kms:Decrypt", KEY)).thenReturn(keys);
        when(services.authorize("events", "kms:Decrypt", KEY, "arn:source", OWNER, keys))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        assertEquals(ALLOWED, authorizer.decide(Caller.service("events", "arn:source", OWNER), List.of(DECRYPT), ALIAS,
                HOLDER, VERSION));
        assertEquals("User: sns.amazonaws.com is not authorized to perform: kms:Decrypt on resource: " + KEY
                        + " because no resource-based policy allows the kms:Decrypt action",
                assertInstanceOf(Decision.Refused.class, authorizer.decide(Caller.service("sns", "arn:source", OWNER),
                        List.of(DECRYPT), ALIAS, HOLDER, VERSION)).message());
        verifyNoInteractions(roles);
    }

    @Test
    void theRequestCarriesTheHoldersArnAndTheValueItsServiceGives() {
        authorizer.decide(Caller.signer(SIGNED), List.of(DECRYPT), ALIAS, HOLDER, VERSION);

        JsonNode request = DECRYPT.context().request(HOLDER, VERSION);
        assertEquals(HOLDER, request.path("EncryptionContext").path("SecretARN").asString());
        assertEquals("v1", request.path("EncryptionContext").path("SecretVersionId").asString());
        verify(filter).forwardedRefusal(SIGNED, DECRYPT, KEY, REGION, request);
    }

    /** What the table gives beside the context, by which a policy or a grant may limit the grant a service creates. */
    @Test
    void theRequestCarriesTheMembersTheTableGives() {
        Forwarded grant = new Forwarded("kms:CreateGrant", "key", "kms:ViaService", "secretsmanager", false, null, null,
                null, "secretsmanager.amazonaws.com", Map.of("GranteePrincipal",
                        List.of("secretsmanager.<Region>.amazonaws.com"), "Operations", List.of("Decrypt", "Encrypt")),
                Set.of("Operations"), Set.of());
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("GranteePrincipal", "secretsmanager." + REGION + ".amazonaws.com");
        body.putArray("Operations").add("Decrypt").add("Encrypt");
        when(filter.forwardedRefusal(SIGNED, grant, KEY, REGION, body)).thenReturn(Optional.of("refused"));
        when(roles.forwardedRefusal(ROLE, grant, KEY, REGION, body)).thenReturn(Optional.of("refused"));

        for (Caller caller : List.of(Caller.signer(SIGNED), Caller.role(ROLE))) {
            assertEquals(REFUSED, authorizer.decide(caller, List.of(grant), ALIAS, HOLDER), caller.toString());
        }
    }

    /** With enforcement off too, so that no test passes over one. */
    @Test
    void valuesOtherThanThePairsTheTableLeavesToTheServiceAreAnError() {
        when(filter.enforces()).thenReturn(false);
        Caller caller = Caller.signer(SIGNED);
        assertThrows(IllegalStateException.class, () -> authorizer.decide(caller, List.of(DECRYPT), ALIAS, HOLDER));
        assertThrows(IllegalStateException.class,
                () -> authorizer.decide(caller, List.of(GENERATE), ALIAS, HOLDER, VERSION));
        assertThrows(IllegalStateException.class, () -> authorizer.decide(caller, List.of(DECRYPT), ALIAS, HOLDER,
                Map.of("SecretVersionId", "v1", "SecretArn", HOLDER)));
        when(filter.enforces()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> authorizer.decide(caller, List.of(DECRYPT), ALIAS, HOLDER,
                Map.of("SecretVersionId", " ")));
    }

    /** A request nobody signed among them. */
    @Test
    void aCallerNamingNobodyIsRefused() {
        for (Caller caller : Arrays.asList(null, Caller.signer(null), Caller.signer(" "), Caller.role(null),
                Caller.role(""), Caller.session(null, SESSION_ARNS), Caller.session(POLICIES, null),
                Caller.service(null, HOLDER, OWNER))) {
            assertInstanceOf(Decision.Refused.class,
                    authorizer.decide(caller, List.of(DECRYPT), ALIAS, HOLDER, VERSION), String.valueOf(caller));
        }

        verifyNoInteractions(roles, services, kms);
    }

    /**
     * A request a service makes for a role is decided as called in the request's own Region, through the service; one
     * for nobody known is refused, and nothing is checked with enforcement off.
     */
    @Test
    void aRequestMadeForACallerIsCheckedAsCalledThroughItsService() {
        SentRequest request = SentRequest.json(JsonNodeFactory.instance.objectNode().put("ServiceNamespace", "dynamodb"));
        String target = "arn:aws:application-autoscaling:eu-west-1:111111111111:scalable-target/*";
        when(roles.requestRefusalAs(eq(REGISTER), eq(request), eq("aws"), eq(REGION), eq("111111111111"), any(),
                any())).thenAnswer(call -> call.getArgument(5, RoleResourceAccessAuthorizer.CheckDecision.class)
                        .refusal(new RequestChecks.Check(REGISTER, target, Map.of()), Map.of("own:key", List.of("v"))));
        when(roles.refusal(eq(ROLE), eq(REGISTER), eq(target), eq(REGION), any(), eq(request.body())))
                .thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), madeFor(Caller.role(ROLE), request));

        ArgumentCaptor<Map<String, List<String>>> keys = ArgumentCaptor.captor();
        verify(roles).refusal(any(), any(), any(), any(), keys.capture(), any());
        Map<String, List<String>> called = IamConditionContextResolver.withGlobalContext(keys.getValue(), target,
                "us-east-1", "111111111111", "111111111111");
        assertEquals(List.of("v"), called.get("own:key"));
        assertEquals(List.of(REGION), called.get("aws:RequestedRegion"));
        assertEquals(List.of("true"), called.get("aws:ViaAWSService"));
        assertEquals(List.of("dynamodb.amazonaws.com"), called.get("aws:CalledVia"));

        assertEquals(Optional.of("The request names no caller."), madeFor(Caller.signer(null), request));
        assertEquals(Optional.of("The request names no caller."), madeFor(null, request));
        when(filter.enforces()).thenReturn(false);
        assertEquals(Optional.empty(), madeFor(null, request));
    }

    /**
     * What an operation then has its service ask for the same caller, DynamoDB's {@code kms:Decrypt} on a table's key,
     * is decided for that caller as called through both services, in order; a key that no longer works is refused
     * whatever the policies say.
     */
    @Test
    void whatTheOperationHasItsServiceAskIsCheckedAsCalledThroughBoth() {
        IamAuthorizedActions.Forwarded decrypt = IamAuthorizedActions.heldUses("dynamodb:GetItem").getFirst().use();
        String key = "arn:aws:kms:eu-west-1:111111111111:key/k";
        AtomicBoolean usable = new AtomicBoolean(true);
        when(roles.requestRefusalAs(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> call
                .getArgument(6, RoleResourceAccessAuthorizer.HeldDecision.class)
                .refusal(new RoleResourceAccessAuthorizer.HeldRequest(decrypt, key, "111111111111", REGION,
                        Map.of("own:key", List.of("v")), null, usable.get())));
        SentRequest request = SentRequest.json(JsonNodeFactory.instance.objectNode());

        assertEquals(Optional.empty(), authorizer.madeForRefusal(Caller.role(ROLE), "cloudformation.amazonaws.com",
                "dynamodb:GetItem", request, "aws", REGION, "111111111111"));

        ArgumentCaptor<Map<String, List<String>>> keys = ArgumentCaptor.captor();
        verify(roles).refusal(eq(ROLE), eq("kms:Decrypt"), eq(key), eq(REGION), keys.capture(), any());
        assertEquals(List.of("v"), keys.getValue().get("own:key"));
        assertEquals(List.of("cloudformation.amazonaws.com", "dynamodb.amazonaws.com"),
                keys.getValue().get("aws:CalledVia"));

        usable.set(false);
        assertTrue(madeFor(Caller.role(ROLE), request).isPresent());
        verify(roles, times(1)).refusal(any(), any(), any(), any(), any(), any());
    }

    /** No AWS page says how {@code aws:CalledVia} names some services: for those, what names one is unknown. */
    @Test
    void aRequestOfAServiceNoPageNamesHasAnUnknownCaller() {
        when(roles.requestRefusalAs(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> call
                .getArgument(5, RoleResourceAccessAuthorizer.CheckDecision.class)
                .refusal(new RequestChecks.Check(REGISTER, "*", Map.of()), Map.of()));
        when(roles.refusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), authorizer.madeForRefusal(Caller.role(ROLE), null, REGISTER,
                SentRequest.json(JsonNodeFactory.instance.objectNode()), "aws", REGION, "111111111111"));

        ArgumentCaptor<Map<String, List<String>>> keys = ArgumentCaptor.captor();
        verify(roles).refusal(any(), any(), any(), any(), keys.capture(), any());
        assertTrue(keys.getValue().get(IamPolicyEvaluator.UNKNOWN_KEYS).contains("aws:CalledVia"));
        assertFalse(keys.getValue().containsKey("aws:CalledVia"));
    }

    private Optional<String> madeFor(Caller caller, SentRequest request) {
        return authorizer.madeForRefusal(caller, "dynamodb.amazonaws.com", REGISTER, request, "aws", REGION,
                "111111111111");
    }

    @Test
    void nothingIsCheckedWithEnforcementOff() {
        when(filter.enforces()).thenReturn(false);
        assertEquals(ALLOWED, authorizer.decide(null, List.of(DECRYPT), ALIAS, HOLDER, VERSION));

        verifyNoInteractions(roles, services, kms);
    }

    /** What a missing key means is the calling service's to answer, so it is told apart from an allowed one. */
    @Test
    void aNameTheServiceHoldsNothingUnderIsNoSuchKey() {
        when(kms.findInAccount("key", List.of("alias/gone"), OWNER, REGION)).thenReturn(Optional.empty());

        assertEquals(new Decision.NoSuchKey("alias/gone"), authorizer.decide(Caller.role(ROLE), List.of(DECRYPT),
                "alias/gone", HOLDER, VERSION));
        assertEquals(new Decision.NoSuchKey(null), authorizer.decide(Caller.role(ROLE), List.of(DECRYPT), null, HOLDER,
                VERSION));

        verifyNoInteractions(roles);
    }
}
