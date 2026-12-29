package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.KmsService.KeyRefusal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A key an index was stored under may be gone since, which no request can bring about while Floci holds the key. */
class S3VectorsKeyAuthorizerTest {

    private static final String INDEX = "arn:aws:s3vectors:us-east-1:000000000000:bucket/vectors/index/index";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final Map<String, String> ENCRYPTION = Map.of("sseType", "aws:kms", "kmsKeyArn", KEY);
    private static final Caller CALLER = Caller.signer(null);

    private ForwardedRequestAuthorizer forwarded;
    private KmsService kms;
    private S3VectorsKeyAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        forwarded = mock(ForwardedRequestAuthorizer.class);
        kms = mock(KmsService.class);
        when(forwarded.decide(any(), anyList(), anyString(), anyString())).thenReturn(new Decision.Allowed());
        when(kms.dataKeyRefusal(KEY, "000000000000", "us-east-1")).thenReturn(Optional.empty());
        authorizer = new S3VectorsKeyAuthorizer(mock(CallerKeyRequests.class), forwarded, kms);
    }

    // Catches: vectors under a key AWS KMS no longer holds that whoever asks may read once access is checked, or an
    // error ListVectors does not have.
    @ParameterizedTest
    @CsvSource({"PutVectors, KmsNotFoundException, 400", "GetVectors, KmsNotFoundException, 400",
            "QueryVectors, KmsNotFoundException, 400", "DeleteVectors, KmsNotFoundException, 400",
            "ListVectors, AccessDeniedException, 403"})
    void aKeyThatIsGoneIsRefusedWhereAccessIsChecked(String operation, String error, int status) {
        when(forwarded.decide(CALLER, IamAuthorizedActions.forwarded("s3vectors:" + operation), KEY, INDEX))
                .thenReturn(new Decision.NoSuchKey(KEY));
        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.requireUsable(operation, CALLER, ENCRYPTION, INDEX));
        assertEquals(List.of(error, status), List.of(refused.getErrorCode(), refused.getHttpStatus()));
        assertThat(refused.getMessage(), startsWith("Key '" + KEY + "' does not exist (kms_request_id="));
    }

    // Catches: an index an older Floci stored under a made-up key that can't be read any more without enforcement.
    @Test
    void aKeyThatWasNeverHeldKeepsItsVectorsWhereNothingIsChecked() {
        when(kms.dataKeyRefusal(KEY, "000000000000", "us-east-1")).thenReturn(Optional.of(
                new KeyRefusal(null, new AwsException("NotFoundException", "no such key", 400))));
        assertDoesNotThrow(() -> authorizer.requireUsable("GetVectors", CALLER, ENCRYPTION, INDEX));
        verify(kms).dataKeyRefusal(KEY, "000000000000", "us-east-1");
    }

    @Test
    void anIndexWithoutAKeyAsksNothing() {
        authorizer.requireUsable("GetVectors", null, Map.of("sseType", "AES256"), INDEX);
        authorizer.requireUsable("GetVectors", null, null, INDEX);
        verifyNoInteractions(forwarded, kms);
    }

    // Catches: an operation the generated table gives nothing that goes on unchecked.
    @Test
    void anOperationTheTableDoesNotGiveIsAFault() {
        assertThrows(IllegalStateException.class,
                () -> authorizer.requireUsable("GetIndex", CALLER, ENCRYPTION, INDEX));
    }
}
