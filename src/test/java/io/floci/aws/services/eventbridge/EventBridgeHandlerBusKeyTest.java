package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.testing.AllowingAuthorizers;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The operations the Amazon EventBridge User Guide says need {@code kms:Decrypt} on an event bus's customer managed key
 * are checked for the caller before they run; the others, which the guide does not list, are not.
 */
class EventBridgeHandlerBusKeyTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Caller CALLER = Caller.signer(
            "AWS4-HMAC-SHA256 Credential=AKIDONE/20260101/us-east-1/events/aws4_request");

    private final EventBridgeService service = mock(EventBridgeService.class);
    private final EventBusKeyAuthorizer busKeys = mock(EventBusKeyAuthorizer.class);
    private final EventBridgeHandler handler = new EventBridgeHandler(service, busKeys,
            AllowingAuthorizers.anyEventBridgeKey(), MAPPER);

    @ParameterizedTest
    @ValueSource(strings = {"DescribeRule", "DisableRule", "EnableRule", "ListRules", "ListTargetsByRule", "PutRule",
            "ListRuleNamesByTarget", "PutTargets"})
    void aRuleOperationTheKeyRefusesIsRefusedBeforeItRuns(String operation) throws Exception {
        doThrow(new AwsException("AccessDeniedException", "not allowed to decrypt", 400))
                .when(busKeys).require(CALLER, operation, "orders", REGION);

        try (Response response = handler.handle(operation, MAPPER.readTree("{\"EventBusName\":\"orders\"}"), REGION,
                CALLER)) {
            assertThat(response.getStatus(), is(400));
            AwsErrorResponse error = (AwsErrorResponse) response.getEntity();
            assertThat(error.type(), is("AccessDeniedException"));
            assertThat(error.message(), is("not allowed to decrypt"));
        }

        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeRule", "DisableRule", "EnableRule", "ListRules", "ListTargetsByRule", "PutRule",
            "ListRuleNamesByTarget", "PutTargets"})
    void aRuleOperationIsCheckedForTheCallerOnTheBusItNames(String operation) throws Exception {
        handler.handle(operation, MAPPER.readTree("{\"EventBusName\":\"orders\"}"), REGION, CALLER).close();

        verify(busKeys).require(CALLER, operation, "orders", REGION);
    }

    @Test
    void aRequestNamingNoBusIsCheckedOnTheDefaultBus() throws Exception {
        handler.handle("ListRules", MAPPER.readTree("{}"), REGION, CALLER).close();

        verify(busKeys).require(CALLER, "ListRules", null, REGION);
    }

    @Test
    void aBusNamedByAnArnIsCheckedByThatArn() throws Exception {
        String arn = "arn:aws:events:us-east-1:000000000000:event-bus/orders";
        when(service.busNamedBy(arn, REGION)).thenReturn(
                new EventBusReference(ACCOUNT, REGION, "orders", ACCOUNT, REGION));

        handler.handle("PutRule", MAPPER.readTree("{\"EventBusName\":\"" + arn + "\"}"), REGION, CALLER).close();

        verify(busKeys).require(CALLER, "PutRule", arn, REGION);
    }

    /** The key of another account's bus says nothing to a caller that bus does not take the operation from. */
    @ParameterizedTest
    @ValueSource(strings = {"ListRules", "ListRuleNamesByTarget"})
    void anOperationOfOneAccountIsRefusedOnAnothersBusBeforeItsKeyIsRead(String operation) throws Exception {
        String arn = "arn:aws:events:us-east-1:111122223333:event-bus/orders";
        when(service.busNamedBy(arn, REGION)).thenReturn(
                new EventBusReference("111122223333", REGION, "orders", ACCOUNT, REGION));
        when(busKeys.notAcrossAccounts(CALLER, operation, arn)).thenReturn(
                new AwsException("AccessDeniedException", "not across accounts", 400));

        try (Response response = handler.handle(operation, MAPPER.readTree("{\"EventBusName\":\"" + arn + "\"}"),
                REGION, CALLER)) {
            assertThat(((AwsErrorResponse) response.getEntity()).message(), is("not across accounts"));
        }

        verify(busKeys, only()).notAcrossAccounts(CALLER, operation, arn);
        verify(service, only()).busNamedBy(arn, REGION);
    }

    /** What the guide leaves open stays as it was: PutEvents and the operations beside the eight it lists. */
    @ParameterizedTest
    @ValueSource(strings = {"PutEvents", "DeleteRule", "RemoveTargets", "DescribeEventBus", "ListEventBuses",
            "CreateEventBus", "UpdateEventBus", "DeleteEventBus", "PutPermission", "ListTagsForResource"})
    void anOperationTheGuideDoesNotListChecksNoKey(String operation) throws Exception {
        handler.handle(operation, MAPPER.readTree("{\"EventBusName\":\"orders\"}"), REGION, CALLER).close();

        verifyNoInteractions(busKeys);
    }

    /** A caller inside Floci that names no one is a request with no signer: IAM enforcement refuses it as such. */
    @Test
    void theOverloadWithoutACallerChecksTheKeyAsARequestNobodySigned() throws Exception {
        handler.handle("ListRules", MAPPER.readTree("{\"EventBusName\":\"orders\"}"), REGION).close();

        verify(busKeys).require(eq(Caller.signer(null)), eq("ListRules"), eq("orders"), anyString());
    }

    @Test
    void theHandlerRefusesToBeBuiltWithoutEitherAuthorizer() {
        assertThrows(NullPointerException.class, () -> new EventBridgeHandler(service, null,
                AllowingAuthorizers.anyEventBridgeKey(), MAPPER));
        assertThrows(NullPointerException.class, () -> new EventBridgeHandler(service, busKeys, null, MAPPER));
    }
}
