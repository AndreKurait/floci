package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnS3Documents.Location;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which permission a document in S3 takes, and what a template may write for its location. */
class CfnS3DocumentsTest {

    private static final String REGION = "us-east-1";
    private static final String DOCUMENT = "openapi: 3.0.1";

    private final S3Service s3 = mock(S3Service.class);
    private final IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);

    @BeforeEach
    void storeTheDocument() {
        when(s3.bucketPartition("docs")).thenReturn("aws");
        when(s3.openObjectAs(any(), eq("docs"), eq("api.yaml"), any())).thenAnswer(call -> new S3Service.ObjectRead(
                new S3Object(), new ByteArrayInputStream(DOCUMENT.getBytes(StandardCharsets.UTF_8))));
        // As for an object with no tags.
        when(conditions.objectVersionConditions(anyString(), anyString(), any())).thenReturn(null);
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void theObjectIsReadOnlyForWhoMayGetIt() {
        assertRefused(documents("s3:GetObject", "other.yaml"), null, "s3:GetObject");
        assertRefused(documents("s3:ListBucket", "*"), null, "s3:GetObject");
        assertEquals(DOCUMENT, documents("s3:GetObject", "api.yaml")
                .read(new Location("docs", "api.yaml", null), REGION));
    }

    @Test
    void aVersionTakesThePermissionForVersions() {
        assertRefused(documents("s3:GetObject", "api.yaml"), "v1", "s3:GetObjectVersion");
        assertEquals(DOCUMENT, documents("s3:GetObjectVersion", "api.yaml")
                .read(new Location("docs", "api.yaml", "v1"), REGION));
    }

    private void assertRefused(CfnS3Documents documents, String version, String action) {
        AwsException refused = assertThrows(AwsException.class,
                () -> documents.read(new Location("docs", "api.yaml", version), REGION));
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(action + " on resource: arn:aws:s3:::docs/api.yaml"),
                refused.getMessage());
        verify(s3, never()).openObjectAs(any(), any(), any(), eq(version));
        verify(s3, never()).getObject(any(), any(), any());
    }

    @Test
    void aLocationIsAUriOrABucketAndKey() {
        assertEquals(Optional.of(new Location("docs", "a/b.yaml", null)), location("\"s3://docs/a/b.yaml\""));
        assertEquals(Optional.of(new Location("docs", "b.yaml", "v1")),
                location("{\"Bucket\": \"docs\", \"Key\": \"b.yaml\", \"Version\": \"v1\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"s3://\"", "\"s3://docs\"", "\"s3://docs/\"", "\"s3:///key\"",
            "\"https://docs.s3.amazonaws.com/key\"", "{\"Bucket\": \"docs\"}", "{\"Key\": \"k\"}", "[]", "null", "1"})
    void anythingElseIsNoLocation(String written) {
        assertEquals(Optional.empty(), location(written));
    }

    private static Optional<Location> location(String written) {
        return Location.of(JacksonConfig.jsonMapper().readTree(written));
    }

    private CfnS3Documents documents(String action, String key) {
        return new CfnS3Documents(CfnResourceAccesses.enforcing("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":"arn:aws:s3:::docs/%s"}]}
                """.formatted(action, key)), conditions, s3);
    }
}
