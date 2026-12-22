package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.s3.model.S3KmsEnvelope;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3KmsEncryptionCallerTest {

    @ParameterizedTest
    @CsvSource({"form-key, alias/upload, 222222222222", "222222222222, alias/upload, 222222222222",
        "form-key, key-id, 222222222222", "form-key, arn:aws:kms:us-east-1:111111111111:key/upload, 111111111111"})
    void generationResolvesUnqualifiedKeysInTheSigningAccount(String accessKey, String selected, String owner) {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId(accessKey);
        IamService iam = mock(IamService.class);
        when(iam.resolveAccountId("form-key")).thenReturn(Optional.of("222222222222"));
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:" + owner + ":key/upload";
        KmsKey key = new KmsKey();
        key.setArn(arn);
        when(kms.describeKey(selected, "us-east-1")).thenAnswer(call -> {
            assertEquals(owner, request.getAccountId());
            return key;
        });
        when(kms.generateDataKey(eq(arn), eq("AES_256"), any(), any(), eq("us-east-1")))
            .thenAnswer(call -> {
                assertEquals(owner, request.getAccountId());
                return Map.of("CiphertextBlob", new byte[] {1}, "Plaintext", new byte[32]);
            });
        doAnswer(call -> {
            assertEquals("222222222222", request.getAccountId());
            return null;
        }).when(authorization).authorizeDelegatedResource(eq("kms:GenerateDataKey"), eq(arn), any());
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), iam);
        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", selected, "us-east-1")) {
            assertEquals(arn, material.envelope().keyArn());
        }
        assertEquals("111111111111", request.getAccountId());
        assertEquals(accessKey, request.getAccessKeyId());
    }

    @ParameterizedTest
    @CsvSource({"form-key, false", "form-key, true", "222222222222, false", "222222222222, true"})
    void delegatedCheckUsesCallerAndRestoresBucketAccount(String accessKey, boolean denied) {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId(accessKey);
        request.setSessionToken("form-token");
        IamService iam = mock(IamService.class);
        when(iam.resolveAccountId("form-key")).thenReturn(Optional.of("222222222222"));
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:111111111111:key/test";
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, arn, new byte[] {1}, Map.of(), new byte[8]);
        doAnswer(call -> {
            assertEquals("222222222222", request.getAccountId());
            assertEquals(accessKey, request.getAccessKeyId());
            assertEquals("form-token", request.getSessionToken());
            Map<String, List<String>> context = call.getArgument(2);
            assertEquals(List.of("222222222222"), context.get("kms:CallerAccount"));
            if (denied) {
                throw new AwsException("AccessDenied", "denied", 403);
            }
            return null;
        }).when(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(arn)))
            .thenAnswer(call -> {
                assertEquals("111111111111", request.getAccountId());
                return new KmsService.DecryptResult(new byte[32], arn, "SYMMETRIC_DEFAULT");
            });
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), iam);
        if (denied) {
            assertThrows(AwsException.class, () -> encryption.decrypt(envelope));
        } else {
            try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
                assertEquals(32, material.plaintextKey().length);
            }
        }
        assertEquals("111111111111", request.getAccountId());
        assertEquals(accessKey, request.getAccessKeyId());
        assertEquals("form-token", request.getSessionToken());
    }

    /**
     * S3 Select's read of an object with the grant the select minted is not judged again under the key the select was
     * authorized to decrypt, which the grant's policy, allowing the read alone, would refuse. A read with the grant under
     * another key is judged, and refused, as is one with a session that is no grant.
     */
    @ParameterizedTest
    @CsvSource({"arn:aws:kms:us-east-1:111111111111:key/test, true, false",
        "arn:aws:kms:us-east-1:111111111111:key/other, true, true",
        "arn:aws:kms:us-east-1:111111111111:key/test, false, true"})
    void aSelectGrantsReadIsJudgedAgainOnlyUnderAnotherKeyThanTheSelects(String selectKey, boolean granted,
                                                                         boolean judged) {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("ASIAGRANT");
        IamService iam = mock(IamService.class);
        when(iam.isPreAuthorizedSession("ASIAGRANT")).thenReturn(granted);
        when(iam.resolveAccountId("ASIAGRANT")).thenReturn(Optional.of("111111111111"));
        S3SelectReadGrants grants = mock(S3SelectReadGrants.class);
        when(grants.snapshot("ASIAGRANT")).thenReturn(Optional.of(new S3SelectReadGrants.Snapshot("v1", "e1",
                selectKey)));
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:111111111111:key/test";
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, arn, new byte[] {1}, Map.of(), new byte[8]);
        doThrow(new AwsException("AccessDenied", "denied", 403))
            .when(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(arn)))
            .thenReturn(new KmsService.DecryptResult(new byte[32], arn, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), iam, grants);

        if (judged) {
            assertThrows(AwsException.class, () -> encryption.decrypt(envelope));
        } else {
            try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
                assertEquals(32, material.plaintextKey().length);
            }
            verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
        }
    }

    /**
     * The encryption context S3 asks KMS with, read back from an object's envelope, keeps every value of a key it spells
     * two ways under the case-folded key grant constraints are matched with, in either order, and says the key repeats.
     */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void delegatedCheckKeepsEveryValueOfACaseVariantKey(boolean constrainedSpellingLast) {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("111111111111");
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:111111111111:key/test";
        Map<String, String> pairs = new LinkedHashMap<>();
        if (constrainedSpellingLast) {
            pairs.put("purpose", "x");
            pairs.put("Purpose", "a");
        } else {
            pairs.put("Purpose", "a");
            pairs.put("purpose", "x");
        }
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, arn, new byte[] {1}, pairs, new byte[8]);
        doAnswer(call -> {
            Map<String, List<String>> context = call.getArgument(2);
            assertEquals(Set.of("x", "a"),
                    Set.copyOf(context.get("floci:kms:EncryptionContext:707572706f7365")));
            assertEquals(List.of("true"), context.get("floci:kms:EncryptionContextKeyRepeated"));
            return null;
        }).when(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(arn)))
            .thenReturn(new KmsService.DecryptResult(new byte[32], arn, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), mock(IamService.class));
        try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
            assertEquals(32, material.plaintextKey().length);
        }
        verify(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
    }

    /**
     * A read a service forwards for its caller (Athena reading an object with the caller's forward access session) asks
     * AWS KMS with the service that sent it in the three {@code aws:CalledVia} keys, and one sent by no service with none.
     */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aReadAServiceForwardsNamesThatServiceInTheCalledViaKeysAndOtherReadsDoNot(boolean forwarded) {
        String service = "athena.amazonaws.com";
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("111111111111");
        request.setForwardedVia(forwarded ? service : null);
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:111111111111:key/test";
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, arn, new byte[] {1}, Map.of(), new byte[8]);
        doAnswer(call -> {
            Map<String, List<String>> context = call.getArgument(2);
            for (String key : List.of("aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast")) {
                assertEquals(forwarded ? List.of(service) : null, context.get(key));
            }
            return null;
        }).when(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(arn)))
            .thenReturn(new KmsService.DecryptResult(new byte[32], arn, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), mock(IamService.class));
        try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
            assertEquals(32, material.plaintextKey().length);
        }
        verify(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
    }
}
