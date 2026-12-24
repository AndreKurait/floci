package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.kms.KmsService;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The requests AMP makes to AWS KMS for a workspace's customer managed key: decided as the caller in the order the
 * generated table gives them, for the workspace, then the key itself; and the grant made as AMP once they pass.
 */
class ApsWorkspaceKeysTest {

    private static final String REGION = "eu-west-1";
    private static final String KEY = "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:111122223333:workspace/ws-1";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261223/eu-west-1/aps/"
            + "aws4_request, SignedHeaders=host, Signature=0";
    private static final String VIA = "aps.eu-west-1.amazonaws.com";

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final KmsService kms = mock(KmsService.class);
    private final KmsJsonHandler handler = mock(KmsJsonHandler.class);
    private final ApsWorkspaceKeys keys = new ApsWorkspaceKeys(new CallerKeyRequests(forwarded, kms, handler), kms);

    @Test
    void aRequestNamingNoKeyAsksNothingOfKms() {
        keys.authorize("CreateWorkspace", null, WORKSPACE, AUTHORIZATION);
        keys.make("CreateWorkspace", null, WORKSPACE);
        verifyNoInteractions(forwarded, kms, handler);
    }

    @Test
    void eachRequestIsDecidedAsTheCallerForTheWorkspaceThenTheKey() {
        decided(new Decision.Allowed());
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        keys.authorize("CreateWorkspace", KEY, WORKSPACE, AUTHORIZATION);

        ArgumentCaptor<List<Forwarded>> uses = ArgumentCaptor.captor();
        InOrder order = inOrder(forwarded, kms);
        order.verify(forwarded).decide(eq(Caller.signer(AUTHORIZATION)), uses.capture(), eq(KEY), eq(WORKSPACE), eq(Map.of()));
        order.verify(kms).dataKeyRefusal(KEY, "111122223333", REGION);
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant"),
                uses.getValue().stream().map(Forwarded::action).toList());
        JsonNode grant = uses.getValue().getLast().request(WORKSPACE, Map.of());
        assertEquals(VIA, grant.path("GranteePrincipal").asString());
        assertEquals(VIA, grant.path("RetiringPrincipal").asString());
    }

    @Test
    void aRequestTheCallerIsRefusedIsAnsweredWithKmsWords() {
        decided(new Decision.Refused("User: u is not authorized to perform: kms:DescribeKey"));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, WORKSPACE, AUTHORIZATION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: u is not authorized to perform: kms:DescribeKey", refused.getMessage());
        verifyNoInteractions(kms);
    }

    @Test
    void aRequestNamingNoCredentialIsAskedOfTheCheckAsOneNamingNobody() {
        when(forwarded.decide(eq(Caller.signer(null)), any(), eq(KEY), eq(WORKSPACE), eq(Map.of())))
                .thenReturn(new Decision.Refused("The request names no caller."));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, WORKSPACE, null));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verifyNoInteractions(kms);
    }

    @Test
    void aKeyKmsHoldsNothingUnderIsRefusedThoughNothingWasDecided() {
        decided(new Decision.NoSuchKey(KEY));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, WORKSPACE, AUTHORIZATION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith("Key '" + KEY + "' does not exist"), refused.getMessage());
    }

    @Test
    void aKeyKmsDoesNotUseIsAValidationError() {
        decided(new Decision.Allowed());
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(
                "Disabled", new AwsException("DisabledException", KEY + " is disabled.", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, WORKSPACE, AUTHORIZATION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith(KEY + " is disabled. (Service: Kms, Status Code: 400"),
                refused.getMessage());
    }

    @Test
    void eachRequestIsMadeAsAmpInTheWorkspacesRegionAndWhatItAnswersRetiresTheGrant() {
        Response described = answer(JacksonConfig.jsonMapper().createObjectNode());
        Response granted = answer(JacksonConfig.jsonMapper().createObjectNode().put("GrantId", "grant-1"));
        when(handler.handle(eq("DescribeKey"), any(), any())).thenReturn(described);
        when(handler.handle(eq("CreateGrant"), any(), any())).thenReturn(granted);

        Runnable retire = keys.make("CreateWorkspace", KEY, WORKSPACE);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(handler);
        order.verify(handler).handle(eq("DescribeKey"), request.capture(), eq(REGION));
        order.verify(handler).handle(eq("CreateGrant"), request.capture(), eq(REGION));
        assertEquals(KEY, request.getAllValues().get(0).path("KeyId").asString());
        assertEquals(VIA, request.getAllValues().get(1).path("GranteePrincipal").asString());
        verify(kms, never()).retireGrant(any(), any(), any(), any());

        retire.run();
        verify(kms).retireGrant(null, KEY, "grant-1", REGION);
    }

    @Test
    void aKeyKmsRefusesInTheWorkspacesRegionIsAValidationErrorAndNoGrantIsMade() {
        String elsewhere = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(handler.handle(eq("DescribeKey"), any(), eq(REGION)))
                .thenThrow(new AwsException("NotFoundException", "Invalid arn us-west-2", 400));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.make("CreateWorkspace", elsewhere, WORKSPACE));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().startsWith("Invalid arn us-west-2"), refused.getMessage());
        verify(handler, never()).handle(eq("CreateGrant"), any(), any());
        verify(kms, never()).retireGrant(any(), any(), any(), any());
    }

    private void decided(Decision decision) {
        when(forwarded.decide(any(), any(), eq(KEY), eq(WORKSPACE), eq(Map.of()))).thenReturn(decision);
    }

    /** A response of AWS KMS's, with {@code body}. */
    private static Response answer(JsonNode body) {
        Response response = mock(Response.class);
        when(response.getEntity()).thenReturn(body);
        return response;
    }
}
