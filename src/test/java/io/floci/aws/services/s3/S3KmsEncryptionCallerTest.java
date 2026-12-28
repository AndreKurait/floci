package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.s3.model.S3KmsEnvelope;
import io.floci.aws.services.s3.model.ServiceWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class S3KmsEncryptionCallerTest {
    private static final String ROLE = "arn:aws:iam::111111111111:role/task";
    private static final String ROLE_KEY = "arn:aws:kms:us-east-1:111111111111:key/test";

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
            new RegionResolver("us-east-1", "111111111111"), iam, null,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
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
            new RegionResolver("us-east-1", "111111111111"), iam, null,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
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
     * A read made as a session is decided by its policies, not by those of whoever signed the request being served, and
     * called via the service that has S3 read for the session.
     */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aReadAsASessionAsksKmsAsThatSession(boolean denied) {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("111111111111");
        request.setForwardedVia("dynamodb.amazonaws.com");
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        Caller.Session reader = new Caller.Session(CallerContext.accountRoot(),
                IamService.CallerArns.accountRoot("arn:aws:iam::222222222222:root", "222222222222"));
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, ROLE_KEY, new byte[] {1},
                Map.of("aws:s3:arn", "arn:aws:s3:::bucket/key"), new byte[S3KmsCipher.PREFIX_SIZE]);
        ArgumentCaptor<IamAuthorizedActions.Forwarded> use = ArgumentCaptor.captor();
        ArgumentCaptor<JsonNode> asked = ArgumentCaptor.captor();
        when(roleAccess.forwardedSessionRefusal(eq(reader.policies()), eq(reader.session()), use.capture(),
                eq(ROLE_KEY), eq("us-east-1"), asked.capture(), eq("dynamodb.amazonaws.com")))
                .thenReturn(denied ? Optional.of("denied") : Optional.empty());
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(ROLE_KEY)))
                .thenReturn(new KmsService.DecryptResult(new byte[32], ROLE_KEY, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
                new RegionResolver("us-east-1", "111111111111"), mock(IamService.class), null, roleAccess,
                mock(ServiceWriterKeyAccess.class));

        if (denied) {
            assertEquals("AccessDenied", assertThrows(AwsException.class, () -> encryption.decrypt(
                    InputStream.nullInputStream(), envelope, 0, reader)).getErrorCode());
            verify(kms, never()).decryptAndResolveKey(any(), any(), any(), any());
        } else {
            encryption.decrypt(InputStream.nullInputStream(), envelope, 0, reader);
        }

        assertEquals("kms:Decrypt", use.getValue().action());
        assertEquals("arn:aws:s3:::bucket/key",
                asked.getValue().path("EncryptionContext").path("aws:s3:arn").asString());
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
        assertThrows(AwsException.class, () -> encryption.decrypt(InputStream.nullInputStream(), envelope, 0,
                new Caller.Session(null, null)));
    }

    /** A read an AWS service was admitted to asks KMS for nobody: neither the caller being served nor a session. */
    @Test
    void aReadAServiceWasAdmittedToAsksNoIdentitysPolicies() {
        RequestContext request = new RequestContext();
        request.setAccountId("222222222222");
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, ROLE_KEY, new byte[] {1}, Map.of(),
                new byte[S3KmsCipher.PREFIX_SIZE]);
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(ROLE_KEY)))
                .thenReturn(new KmsService.DecryptResult(new byte[32], ROLE_KEY, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
                new RegionResolver("us-east-1", "111111111111"), mock(IamService.class), null, roleAccess,
                mock(ServiceWriterKeyAccess.class));

        encryption.decryptAdmitted(InputStream.nullInputStream(), envelope, 0);

        verify(kms).decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(ROLE_KEY));
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
        verifyNoInteractions(roleAccess);
        assertEquals("222222222222", request.getAccountId());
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
            new RegionResolver("us-east-1", "111111111111"), iam, grants,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));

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
            new RegionResolver("us-east-1", "111111111111"), mock(IamService.class), null,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
        try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
            assertEquals(32, material.plaintextKey().length);
        }
        verify(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), any());
    }

    /**
     * S3 asks AWS KMS for a key on its caller's behalf, so the request names S3 in the three {@code aws:CalledVia} keys;
     * a read a service forwards for its caller (Athena reading an object with the caller's forward access session)
     * names that service before S3, in the order the request passed on, with the service in the chain's first and S3 in
     * its last.
     */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aReadAsksKmsWithS3AfterTheServiceThatForwardedItInTheCalledViaKeys(boolean forwarded) {
        String athena = "athena.amazonaws.com";
        String s3 = "s3.amazonaws.com";
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("111111111111");
        request.setForwardedVia(forwarded ? athena : null);
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        String arn = "arn:aws:kms:us-east-1:111111111111:key/test";
        S3KmsEnvelope envelope = new S3KmsEnvelope(1, arn, new byte[] {1}, Map.of(), new byte[8]);
        when(kms.decryptAndResolveKey(any(), any(), eq("us-east-1"), eq(arn)))
            .thenReturn(new KmsService.DecryptResult(new byte[32], arn, "SYMMETRIC_DEFAULT"));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), mock(IamService.class), null,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
        try (S3KmsEncryption.Material material = encryption.decrypt(envelope)) {
            assertEquals(32, material.plaintextKey().length);
        }
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.forClass(Map.class);
        verify(authorization).authorizeDelegatedResource(eq("kms:Decrypt"), eq(arn), context.capture());
        assertEquals(forwarded ? List.of(athena, s3) : List.of(s3), context.getValue().get("aws:CalledVia"));
        assertEquals(List.of(forwarded ? athena : s3), context.getValue().get("aws:CalledViaFirst"));
        assertEquals(List.of(s3), context.getValue().get("aws:CalledViaLast"));
    }

    /** A write asks AWS KMS for a data key with S3 in the {@code aws:CalledVia} keys, as a read does. */
    @Test
    void aWriteAsksKmsForTheDataKeyWithS3InTheCalledViaKeys() {
        String s3 = "s3.amazonaws.com";
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        request.setAccessKeyId("111111111111");
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        KmsKey key = new KmsKey();
        key.setArn(ROLE_KEY);
        when(kms.describeKey(ROLE_KEY, "us-east-1")).thenReturn(key);
        when(kms.generateDataKey(eq(ROLE_KEY), eq("AES_256"), any(), any(), eq("us-east-1")))
            .thenReturn(Map.of("CiphertextBlob", new byte[] {1}, "Plaintext", new byte[32]));
        S3KmsEncryption encryption = new S3KmsEncryption(kms, authorization, request,
            new RegionResolver("us-east-1", "111111111111"), mock(IamService.class), null,
            mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", ROLE_KEY, "us-east-1")) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.forClass(Map.class);
        verify(authorization).authorizeDelegatedResource(eq("kms:GenerateDataKey"), eq(ROLE_KEY), context.capture());
        for (String name : List.of("aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast")) {
            assertEquals(List.of(s3), context.getValue().get(name));
        }
    }

    private static S3KmsEncryption encryptionOf(KmsService kms, IamEnforcementFilter authorization,
                                                RequestContext request, RoleResourceAccessAuthorizer roleAccess) {
        return encryptionOf(kms, authorization, request, roleAccess, mock(ServiceWriterKeyAccess.class));
    }

    private static S3KmsEncryption encryptionOf(KmsService kms, IamEnforcementFilter authorization,
                                                RequestContext request, RoleResourceAccessAuthorizer roleAccess,
                                                ServiceWriterKeyAccess serviceWriters) {
        KmsKey key = new KmsKey();
        key.setArn(ROLE_KEY);
        when(kms.describeKey(any(), eq("us-east-1"))).thenAnswer(call -> key);
        when(kms.generateDataKey(eq(ROLE_KEY), eq("AES_256"), any(), any(), eq("us-east-1")))
            .thenReturn(Map.of("CiphertextBlob", new byte[] {1}, "Plaintext", new byte[32]));
        return new S3KmsEncryption(kms, authorization, request, new RegionResolver("us-east-1", "111111111111"),
            mock(IamService.class), null, roleAccess, serviceWriters);
    }

    private static RequestContext taskRequest() {
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        return request;
    }

    /**
     * A put a role makes asks the role's policies and the key's for {@code kms:GenerateDataKey} with the pairs S3 sends
     * KMS, the object's ARN as {@code aws:s3:arn} or the bucket's with a bucket key, and not the caller's: no request is
     * signed for it.
     */
    @ParameterizedTest
    @CsvSource({"false, arn:aws:s3:::bucket/object", "true, arn:aws:s3:::bucket"})
    void aPutAsARoleAsksTheRoleForTheKeyWithTheContextS3SendsKms(boolean bucketKey, String s3Arn) {
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.forwardedRefusal(eq(ROLE), any(), eq(ROLE_KEY), eq("us-east-1"), any(JsonNode.class)))
            .thenReturn(Optional.empty());
        S3KmsEncryption encryption = encryptionOf(kms, authorization, taskRequest(), roleAccess);

        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", ROLE_KEY, "us-east-1",
                bucketKey, Map.of("purpose", "orders"), ROLE, null)) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }

        ArgumentCaptor<IamAuthorizedActions.Forwarded> use = ArgumentCaptor.forClass(IamAuthorizedActions.Forwarded.class);
        ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
        verify(roleAccess).forwardedRefusal(eq(ROLE), use.capture(), eq(ROLE_KEY), eq("us-east-1"), body.capture());
        assertEquals("kms:GenerateDataKey", use.getValue().action());
        assertEquals(s3Arn, body.getValue().path("EncryptionContext").path("aws:s3:arn").asString());
        assertEquals("orders", body.getValue().path("EncryptionContext").path("purpose").asString());
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
    }

    @Test
    void aPutAsARoleTheRoleAuthorizerRefusesNeverReachesKms() {
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.forwardedRefusal(eq(ROLE), any(), eq(ROLE_KEY), eq("us-east-1"), any(JsonNode.class)))
            .thenReturn(Optional.of("User: " + ROLE + " is not authorized to perform: kms:GenerateDataKey"));
        S3KmsEncryption encryption = encryptionOf(kms, authorization, taskRequest(), roleAccess);

        AwsException refused = assertThrows(AwsException.class,
            () -> encryption.generate("bucket", "object", ROLE_KEY, "us-east-1", false, null, ROLE, null));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());
        verify(kms, never()).generateDataKey(any(), any(), any(), any(), any());
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
    }

    @Test
    void aPutAsARoleIsNotCheckedWhereIamIsNotEnforced() {
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        S3KmsEncryption encryption = encryptionOf(kms, authorization, taskRequest(), roleAccess);

        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", ROLE_KEY, "us-east-1",
                false, null, ROLE, null)) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }

        verify(roleAccess, never()).forwardedRefusal(any(), any(), any(), any(), any(JsonNode.class));
    }

    /** A put a stack makes asks the policies of the identity it acts as, whoever sent the request being served. */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aPutAsASessionAsksItsPoliciesForTheKey(boolean denied) {
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        Caller.Session writer = new Caller.Session(CallerContext.accountRoot(),
            IamService.CallerArns.accountRoot("arn:aws:iam::222222222222:root", "222222222222"));
        ArgumentCaptor<IamAuthorizedActions.Forwarded> use = ArgumentCaptor.captor();
        when(roleAccess.forwardedSessionRefusal(eq(writer.policies()), eq(writer.session()), use.capture(),
            eq(ROLE_KEY), eq("us-east-1"), any(JsonNode.class), isNull()))
            .thenReturn(denied ? Optional.of("denied") : Optional.empty());
        S3KmsEncryption encryption = encryptionOf(kms, authorization, taskRequest(), roleAccess);

        if (denied) {
            assertEquals("AccessDenied", assertThrows(AwsException.class, () -> encryption.generate("bucket", "object",
                ROLE_KEY, "us-east-1", false, null, null, writer, null)).getErrorCode());
            verify(kms, never()).generateDataKey(any(), any(), any(), any(), any());
        } else {
            encryption.generate("bucket", "object", ROLE_KEY, "us-east-1", false, null, null, writer, null).close();
        }

        assertEquals(List.of("kms:GenerateDataKey"),
            use.getAllValues().stream().map(IamAuthorizedActions.Forwarded::action).toList());
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
        assertThrows(AwsException.class, () -> encryption.generate("bucket", "object", ROLE_KEY, "us-east-1", false,
            null, null, new Caller.Session(null, null), null));
    }

    /** Without an authorizer for a role's requests nothing decides them, so there is no service without one. */
    @Test
    void anEncryptionWithNoRoleAuthorizerIsNotBuilt() {
        assertThrows(NullPointerException.class, () -> new S3KmsEncryption(mock(KmsService.class),
            mock(IamEnforcementFilter.class), taskRequest(), new RegionResolver("us-east-1", "111111111111"),
            mock(IamService.class), null, null, mock(ServiceWriterKeyAccess.class)));
    }

    /**
     * A put an AWS service makes as itself asks the policy of the key for the service, with the pairs S3 sends KMS, and
     * no role's or caller's: a request being served meanwhile is not who writes.
     */
    @Test
    void aPutAsAServiceAsksForTheServiceAndNobodyElse() {
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        when(authorization.enforces()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        ServiceWriterKeyAccess serviceWriters = mock(ServiceWriterKeyAccess.class);
        RequestContext request = taskRequest();
        request.setAccessKeyId("222222222222");
        S3KmsEncryption encryption = encryptionOf(kms, authorization, request, roleAccess, serviceWriters);
        ServiceWriter writer = new ServiceWriter("ssm", "arn:aws:ssm:us-east-1:111111111111:resource-data-sync/s",
            "111111111111");

        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", ROLE_KEY, "us-east-1",
                false, null, null, writer)) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }

        ArgumentCaptor<IamAuthorizedActions.Forwarded> use = ArgumentCaptor.forClass(IamAuthorizedActions.Forwarded.class);
        ArgumentCaptor<ObjectNode> body = ArgumentCaptor.forClass(ObjectNode.class);
        verify(serviceWriters).require(eq(writer), use.capture(), eq(ROLE_KEY), eq("us-east-1"), body.capture());
        assertEquals("kms:GenerateDataKey", use.getValue().action());
        assertEquals("arn:aws:s3:::bucket/object",
            body.getValue().path("EncryptionContext").path("aws:s3:arn").asString());
        verify(authorization, never()).authorizeDelegatedResource(any(), any(), any());
        verifyNoInteractions(roleAccess);

        doThrow(new AwsException("AccessDenied", "refused", 403)).when(serviceWriters)
            .require(any(), any(), any(), any(), any());
        clearInvocations(kms);
        assertThrows(AwsException.class, () -> encryption.generate("bucket", "object", ROLE_KEY, "us-east-1", false,
            null, null, writer));
        verify(kms, never()).generateDataKey(any(), any(), any(), any(), any());
    }

    @Test
    void aKeyNamedByAliasForAServiceIsResolvedInTheAccountItWritesFor() {
        RequestContext request = new RequestContext();
        request.setAccountId("999999999999");
        KmsService kms = mock(KmsService.class);
        S3KmsEncryption encryption = encryptionOf(kms, mock(IamEnforcementFilter.class), request,
            mock(RoleResourceAccessAuthorizer.class));
        KmsKey key = new KmsKey();
        key.setArn(ROLE_KEY);
        when(kms.describeKey(eq("alias/upload"), eq("us-east-1"))).thenAnswer(call -> {
            assertEquals("333333333333", request.getAccountId());
            return key;
        });

        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", "alias/upload", "us-east-1",
                false, null, null, new ServiceWriter("ssm", null, "333333333333"))) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }

        assertEquals("999999999999", request.getAccountId());
    }

    @Test
    void aKeyNamedByAliasForARoleIsResolvedInTheRolesAccount() {
        RequestContext request = new RequestContext();
        request.setAccountId("999999999999");
        KmsService kms = mock(KmsService.class);
        IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        S3KmsEncryption encryption = encryptionOf(kms, authorization, request, roleAccess);
        KmsKey key = new KmsKey();
        key.setArn(ROLE_KEY);
        when(kms.describeKey(eq("alias/upload"), eq("us-east-1"))).thenAnswer(call -> {
            assertEquals("111111111111", request.getAccountId());
            return key;
        });

        try (S3KmsEncryption.Material material = encryption.generate("bucket", "object", "alias/upload", "us-east-1",
                false, null, ROLE, null)) {
            assertEquals(ROLE_KEY, material.envelope().keyArn());
        }

        assertEquals("999999999999", request.getAccountId());
    }
}
