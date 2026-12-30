package io.floci.aws.services.datasync;

import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The use of the KMS key an object is read or written under, which the bucket access role has to be allowed. */
class DataSyncBucketAccessTest {

    private static final String ROLE = "arn:aws:iam::111111111111:role/transfer";
    private static final String BUCKET = "arn:aws:s3:::reports";
    private static final String OBJECT = BUCKET + "/2026/a.txt";
    private static final String REFUSED = "not allowed to use the key";

    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final S3Service s3 = mock(S3Service.class);
    private final DataSyncBucketAccess access = new DataSyncBucketAccess(serviceRoles, roleAccess, s3);

    @BeforeEach
    void theRoleMayMakeTheS3Calls() {
        when(serviceRoles.enforces()).thenReturn(true);
        when(roleAccess.resourceRefusal(eq(ROLE), anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(roleAccess.forwardedRefusal(eq(ROLE), any(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
    }

    private static S3Service.NamedKmsKey key(String name, String account) {
        return new S3Service.NamedKmsKey(name, account, "eu-west-1", "reports", "2026/a.txt", false, Map.of());
    }

    @Test
    void aReadNeedsTheKeyOfTheObjectInTheAccountThatWroteIt() {
        when(s3.objectKmsKey("reports", "2026/a.txt", null)).thenReturn(key("alias/written", "222222222222"));
        assertEquals(Optional.empty(), access.refusal(ROLE, "GetObject", OBJECT, "us-east-1"));

        when(roleAccess.forwardedRefusal(eq(ROLE), argThat(use -> "kms:Decrypt".equals(use.action())),
                eq("alias/written"), eq("222222222222"), eq("eu-west-1"), any())).thenReturn(Optional.of(REFUSED));
        assertEquals(Optional.of(REFUSED), access.refusal(ROLE, "GetObject", OBJECT, "us-east-1"));
        assertEquals(Optional.empty(), access.refusal(ROLE, "DeleteObject", OBJECT, "us-east-1"));
        assertEquals(Optional.empty(), access.refusal(ROLE, "ListObjectsV2", BUCKET, "us-east-1"));
    }

    @Test
    void aWriteNeedsTheKeyOfTheBucketsEncryption() {
        when(s3.creationKmsKey("reports", "2026/a.txt", null, null, false, null, null))
                .thenReturn(key("alias/default", null));
        assertEquals(Optional.empty(), access.refusal(ROLE, "PutObject", OBJECT, "us-east-1"));

        when(roleAccess.forwardedRefusal(eq(ROLE), argThat(use -> "kms:GenerateDataKey".equals(use.action())),
                eq("alias/default"), eq("111111111111"), eq("eu-west-1"), any())).thenReturn(Optional.of(REFUSED));
        assertEquals(Optional.of(REFUSED), access.refusal(ROLE, "PutObject", OBJECT, "us-east-1"));

        when(serviceRoles.enforces()).thenReturn(false);
        assertEquals(Optional.empty(), access.refusal(ROLE, "PutObject", OBJECT, "us-east-1"));
    }
}
