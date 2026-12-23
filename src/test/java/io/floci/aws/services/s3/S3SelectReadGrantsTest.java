package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** A grant is one read, in the bucket owner's account, registered pre-authorized and ended when closed. */
class S3SelectReadGrantsTest {

    private static final String OBJECT = "arn:aws:s3:::bucket/folder/\"quoted\" key.csv";
    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    private static final S3SelectReadGrants.Snapshot SNAPSHOT = new S3SelectReadGrants.Snapshot("v1", "\"etag-1\"",
            "arn:aws:kms:us-east-1:111122223333:key/1234");

    @Test
    void aGrantIsOneReadOfTheObjectInTheOwnersAccountUntilItIsClosed() {
        IamService iam = mock(IamService.class);
        S3SelectReadGrants grants = new S3SelectReadGrants(iam, Clock.fixed(NOW, ZoneOffset.UTC));

        S3SelectReadGrants.Grant grant = grants.grant("111122223333", OBJECT, SNAPSHOT);
        S3SelectService.DuckCredential credential = grant.credential();

        ArgumentCaptor<String> policy = ArgumentCaptor.forClass(String.class);
        verify(iam).registerPreAuthorizedSession(eq("111122223333"), eq(credential.accessKeyId()),
                eq(credential.secretAccessKey()), eq(credential.sessionToken()),
                eq(NOW.plus(S3SelectReadGrants.LIFETIME)), policy.capture(), eq("s3:GetObject"), eq(OBJECT));
        assertTrue(policy.getValue().contains("\"Action\":\"s3:GetObject\""), policy.getValue());
        assertTrue(policy.getValue().contains("\"Resource\":\"arn:aws:s3:::bucket/folder/\\\"quoted\\\" key.csv\""),
                policy.getValue());
        assertTrue(credential.accessKeyId().matches("ASIA[0-9A-F]{16}"), credential.accessKeyId());
        assertEquals(Optional.of(SNAPSHOT), grants.snapshot(credential.accessKeyId()));
        verify(iam, never()).unregisterSession("111122223333", credential.accessKeyId());

        grant.close();

        verify(iam).unregisterSession("111122223333", credential.accessKeyId());
        assertEquals(Optional.empty(), grants.snapshot(credential.accessKeyId()));
    }

    /**
     * A grant reads the version the select was authorized for, encrypted with the key whose use was checked: another
     * version, one with another ETag, or one under another KMS key is refused.
     */
    @Test
    void aGrantReadsOnlyTheVersionItWasMintedFor() {
        String key = "arn:aws:kms:us-east-1:111122223333:key/1234";
        S3SelectReadGrants.Snapshot snapshot = S3SelectReadGrants.Snapshot.of(object("v1", "\"etag-1\""),
                kmsKey(key));

        snapshot.require(object("v1", "\"etag-1\""), kmsKey(key));
        for (Runnable other : List.<Runnable>of(
                () -> snapshot.require(object("v2", "\"etag-1\""), kmsKey(key)),
                () -> snapshot.require(object("v1", "\"etag-2\""), kmsKey(key)),
                () -> snapshot.require(object("v1", "\"etag-1\""), kmsKey("arn:aws:kms:us-east-1:111122223333:key/9")),
                () -> snapshot.require(object("v1", "\"etag-1\""), null))) {
            AwsException refused = assertThrows(AwsException.class, other::run);
            assertEquals(403, refused.getHttpStatus());
        }
    }

    private static S3Object object(String versionId, String eTag) {
        S3Object object = new S3Object();
        object.setVersionId(versionId);
        object.setETag(eTag);
        return object;
    }

    private static S3Service.NamedKmsKey kmsKey(String name) {
        return new S3Service.NamedKmsKey(name, "111122223333", "us-east-1", "bucket", "rows.csv", false, null);
    }

    @Test
    void eachGrantHasACredentialOfItsOwn() {
        S3SelectReadGrants grants = new S3SelectReadGrants(mock(IamService.class), Clock.systemUTC());

        S3SelectService.DuckCredential first = grants.grant("111122223333", OBJECT, SNAPSHOT).credential();
        S3SelectService.DuckCredential second = grants.grant("111122223333", OBJECT, SNAPSHOT).credential();

        assertNotEquals(first.accessKeyId(), second.accessKeyId());
        assertNotEquals(first.secretAccessKey(), second.secretAccessKey());
        assertNotEquals(first.sessionToken(), second.sessionToken());
        assertEquals(40, first.secretAccessKey().length());
    }
}
