package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LambdaPackageAccessTest {

    private static final String REGION = "cn-north-1";
    private static final String OBJECT = "arn:aws-cn:s3:::code/a/b.zip";
    private static final Caller SIGNER = Caller.signer("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE");
    private static final IamService.CallerArns SESSION = IamService.CallerArns.accountRoot(
            "arn:aws-cn:iam::111111111111:root", "111111111111");

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
    private final S3Service s3 = mock(S3Service.class);
    private final LambdaPackageAccess access = new LambdaPackageAccess(enforcement, roleAccess, conditions, s3,
            new RegionResolver(REGION, "111111111111"));

    @BeforeEach
    void setUp() {
        when(enforcement.enforces()).thenReturn(true);
        when(s3.bucketPartition("code")).thenReturn("aws-cn");
        when(conditions.withResourceContext(any(), any(), any())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void nothingIsCheckedWithEnforcementOff() {
        when(enforcement.enforces()).thenReturn(false);

        read(null, "v1");

        verifyNoInteractions(roleAccess, conditions);
        verify(s3).openObject("code", "a/b.zip", "v1");
        verify(enforcement, never()).authorizeDelegatedResource(any(), any(), any());
    }

    @Test
    void aCallerThatIsNobodyKnownIsRefused() {
        CallerContext policies = CallerContext.accountRoot();
        for (Caller caller : new Caller[] {null, Caller.session(null, null), Caller.session(policies, null),
                Caller.service("lambda.amazonaws.com", null, null)}) {
            AwsException refused = assertThrows(AwsException.class, () -> read(caller, null));
            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertEquals(403, refused.getHttpStatus());
        }
        verify(s3, never()).openObject(any(), any(), any());
    }

    @Test
    void theCurrentVersionTakesGetObjectAlone() {
        read(SIGNER, null);

        verify(enforcement).authorizeDelegatedResource(eq("s3:GetObject"), eq(OBJECT), any());
        verify(enforcement, never()).authorizeDelegatedResource(eq("s3:GetObjectVersion"), any(), any());
    }

    @Test
    void aNamedVersionTakesBothActionsWithThatVersionsKeys() {
        Map<String, List<String>> tags = Map.of("s3:ExistingObjectTag/k", List.of("v"));
        when(conditions.existingObjectTags(any(), eq(OBJECT), eq("v1"))).thenReturn(tags);

        read(SIGNER, "v1");

        verify(enforcement).authorizeDelegatedResource(eq("s3:GetObject"), eq(OBJECT), argThat(call ->
                call.entrySet().containsAll(tags.entrySet())
                        && !call.containsKey(IamConditionContextResolver.VERSION_ID)));
        verify(enforcement).authorizeDelegatedResource(eq("s3:GetObjectVersion"), eq(OBJECT), argThat(call ->
                call.entrySet().containsAll(tags.entrySet())
                        && List.of("v1").equals(call.get(IamConditionContextResolver.VERSION_ID))));
    }

    @Test
    void s3sRefusalOfTheSignerIsLambdasOwnAndAnyOtherErrorStays() {
        AwsException expired = new AwsException("ExpiredTokenException", "expired", 403);
        doThrow(new AwsException("AccessDenied", "not authorized", 403)).doThrow(expired)
                .when(enforcement).authorizeDelegatedResource(any(), any(), any());

        AwsException refused = assertThrows(AwsException.class, () -> read(SIGNER, null));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals("not authorized", refused.getMessage());
        assertSame(expired, assertThrows(AwsException.class, () -> read(SIGNER, null)));
    }

    @Test
    void aSessionIsDecidedByItsOwnPolicies() {
        CallerContext policies = CallerContext.accountRoot();
        when(roleAccess.sessionRefusal(eq(policies), eq(SESSION), any(), eq(OBJECT), eq(REGION), any(), any()))
                .thenReturn(Optional.empty(), Optional.of("not authorized"));

        AwsException refused = assertThrows(AwsException.class,
                () -> read(Caller.session(policies, SESSION), "v1"));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(roleAccess).sessionRefusal(eq(policies), eq(SESSION), eq("s3:GetObject"), eq(OBJECT), eq(REGION), any(),
                any());
        verify(roleAccess).sessionRefusal(eq(policies), eq(SESSION), eq("s3:GetObjectVersion"), eq(OBJECT), eq(REGION),
                any(), any());
        verify(enforcement, never()).authorizeDelegatedResource(any(), any(), any());
    }

    @Test
    void anObjectASessionMayReadIsOpenedAsThatSession() {
        Caller.Session caller = new Caller.Session(CallerContext.accountRoot(), SESSION);
        when(roleAccess.sessionRefusal(any(), any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        read(caller, null);

        verify(s3).openObjectAs(caller, "code", "a/b.zip", null);
        verify(s3, never()).openObject(any(), any(), any());
    }

    /** S3 asks AWS KMS for the object's key as the caller, and what it cannot open is no refusal of the caller. */
    @Test
    void theKeysRefusalIsLambdasOwnAndAMissingObjectIsAnInvalidParameter() {
        when(s3.openObject(any(), any(), any()))
                .thenThrow(new AwsException("AccessDenied", "not authorized to perform: kms:Decrypt", 403))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));

        AwsException refused = assertThrows(AwsException.class, () -> read(SIGNER, null));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals("not authorized to perform: kms:Decrypt", refused.getMessage());

        AwsException missing = assertThrows(AwsException.class, () -> read(SIGNER, null));
        assertEquals("InvalidParameterValueException", missing.getErrorCode());
        assertEquals("Unable to fetch code from s3://code/a/b.zip: The specified key does not exist.",
                missing.getMessage());
    }

    private void read(Caller caller, String version) {
        access.read(caller, "code", "code", "a/b.zip", version, REGION, object -> null);
    }
}
