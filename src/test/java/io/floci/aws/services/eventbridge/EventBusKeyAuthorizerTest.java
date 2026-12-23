package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A caller of a rule operation on an event bus encrypted with a customer managed key is decided by the generated
 * table's request for the operation: {@code kms:Decrypt}, with the bus's ARN as the encryption context, as the Amazon
 * EventBridge User Guide gives it.
 */
class EventBusKeyAuthorizerTest {

    private static final List<String> OPERATIONS = List.of("DescribeRule", "DisableRule", "EnableRule", "ListRules",
            "ListTargetsByRule", "PutRule", "ListRuleNamesByTarget", "PutTargets");
    private static final String REGION = "us-east-1";
    private static final String BUS_ARN = "arn:aws:events:us-east-1:000000000000:event-bus/orders";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKIDONE/20260101/us-east-1/events/aws4_request";
    private static final Caller SIGNER = Caller.signer(AUTHORIZATION);
    private static final String DENIED = "User is not authorized to perform: kms:Decrypt on resource: " + KEY;
    private static final Decision ALLOWED = new Decision.Allowed();
    private static final Decision REFUSED = new Decision.Refused(DENIED);

    private ForwardedRequestAuthorizer forwarded;
    private EventBridgeService eventBridgeService;
    private EventBusKeyAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        eventBridgeService = mock(EventBridgeService.class);
        EventBus bus = new EventBus("orders", BUS_ARN, null, Instant.EPOCH);
        bus.setKmsKeyIdentifier(KEY);
        when(eventBridgeService.findEncryptedBus("orders", REGION)).thenReturn(Optional.of(bus));
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(ALLOWED);
        authorizer = new EventBusKeyAuthorizer(forwarded, eventBridgeService);
    }

    @Test
    void aCallerTheKeyRefusesIsRefusedAsAccessDenied() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(BUS_ARN))).thenReturn(REFUSED);

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.require(SIGNER, "PutRule", "orders", REGION));

        assertThat(refused.getErrorCode(), is("AccessDeniedException"));
        assertThat(refused.getHttpStatus(), is(400));
        assertThat(refused.getMessage(), is(DENIED));
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedAsAccessDeniedNamingTheKey() {
        when(forwarded.decide(eq(SIGNER), anyList(), eq(KEY), eq(BUS_ARN))).thenReturn(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.require(SIGNER, "ListRules", "orders", REGION));

        assertThat(refused.getErrorCode(), is("AccessDeniedException"));
        assertThat(refused.getMessage(), is("Key '" + KEY + "' does not exist"));
    }

    @Test
    void aCallerTheKeyAllowsIsNotRefused() {
        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutTargets", "orders", REGION));
    }

    @Test
    void eachRuleOperationAsksKmsForItsOwnGeneratedKeyActionsAsTheCaller() {
        for (String operation : OPERATIONS) {
            clearInvocations(forwarded);

            authorizer.require(SIGNER, operation, "orders", REGION);

            verify(forwarded).decide(eq(SIGNER), eq(IamAuthorizedActions.forwarded("events:" + operation)),
                    eq(KEY), eq(BUS_ARN));
        }
    }

    @Test
    void theTableAsksEachRuleOperationForADecryptWithTheBusArnAsTheEncryptionContext() {
        for (String operation : OPERATIONS) {
            List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("events:" + operation);

            assertThat(operation, uses.stream().map(IamAuthorizedActions.Forwarded::action).toList(),
                    is(List.of("kms:Decrypt")));
            for (IamAuthorizedActions.Forwarded use : uses) {
                assertThat(use.endpoint(), is("events"));
                assertThat(use.calledVia(), nullValue());
                assertThat(use.context().key(), is("aws:events:event-bus:arn"));
                assertThat(use.context().request(BUS_ARN).path("EncryptionContext").path("aws:events:event-bus:arn")
                        .asString(), is(BUS_ARN));
            }
        }
    }

    @Test
    void aBusWithoutACustomerManagedKeyAsksNoOne() {
        when(eventBridgeService.findEncryptedBus("plain", REGION)).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRule", "plain", REGION));
        assertDoesNotThrow(() -> authorizer.require(SIGNER, "PutRule", null, REGION));

        verifyNoInteractions(forwarded);
    }

    @Test
    void aBusNamedByAnArnOrLeftOutIsLookedUpAsTheServiceReadsItsName() {
        authorizer.require(SIGNER, "ListRules", BUS_ARN, REGION);
        authorizer.require(SIGNER, "ListRules", null, REGION);

        verify(eventBridgeService).findEncryptedBus(BUS_ARN, REGION);
        verify(eventBridgeService).findEncryptedBus(null, REGION);
    }

    /** A table giving an operation no key action would leave it unchecked, so it fails instead. */
    @Test
    void anOperationTheTableGivesNoKeyActionFailsClosed() {
        assertThrows(IllegalStateException.class, () -> authorizer.require(SIGNER, "PutEvents", "orders", REGION));

        verifyNoInteractions(forwarded);
    }
}
