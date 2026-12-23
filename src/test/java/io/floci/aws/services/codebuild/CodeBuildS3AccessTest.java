package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CodeBuildS3AccessTest {
    private static final String ACCOUNT = "418273645092";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/cb-role";
    private static final String KEY =
            "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/0a1b2c3d-1111-2222-3333-444455556666";

    private EmulatorConfig config;
    private ServiceRoleRequestAuthorizer authorizer;
    private RoleResourceAccessAuthorizer roleAccess;
    private IamService iam;
    private S3Service s3;
    private CodeBuildS3Access access;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        authorizer = mock(ServiceRoleRequestAuthorizer.class);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        iam = mock(IamService.class);
        s3 = mock(S3Service.class);
        access = new CodeBuildS3Access(config, authorizer, roleAccess, iam, s3);
    }

    @Test
    void withoutEnforcementTheSourceIsReadWithoutAskingAnything() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        S3Object source = mock(S3Object.class);
        when(source.getData()).thenReturn(new byte[] {1, 2});
        when(s3.getObject("b", "k")).thenReturn(source);

        assertArrayEquals(new byte[] {1, 2}, access.readSource(project(), ROLE, REGION, "b", "k"));
        assertNull(access.readSource(project(), ROLE, REGION, "b", "missing"));

        verifyNoInteractions(authorizer, roleAccess, iam);
    }

    @Test
    void withoutEnforcementAnArtifactIsWrittenWithoutAskingAnything() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        access.requireMayWrite(project(), ROLE, REGION, "b", "k", KEY);

        verifyNoInteractions(authorizer, roleAccess, iam);
    }

    @Test
    void aSourceTheRoleMayNotReadIsNotOpened() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(authorizer.refusal(any(), eq("s3:GetObject"), any(), eq(ACCOUNT), eq(REGION)))
                .thenReturn(Optional.of("denied"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.readSource(project(), ROLE, REGION, "b", "k"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals("denied", refused.getMessage());
        assertEquals(403, refused.getHttpStatus());
        verify(s3, never()).openObjectAs(any(), anyString(), anyString(), any());
        verify(s3, never()).getObject(anyString(), anyString());
    }

    @Test
    void anArtifactIsAskedAsPutObjectOnTheObjectWithItsEncryption() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(authorizer.refusal(any(), eq("s3:PutObject"), any(), eq(ACCOUNT), eq(REGION)))
                .thenReturn(Optional.of("denied"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.requireMayWrite(project(), ROLE, REGION, "b", "k", KEY));

        assertEquals("AccessDenied", refused.getErrorCode());
        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(authorizer).refusal(any(), eq("s3:PutObject"), request.capture(), eq(ACCOUNT), eq(REGION));
        assertEquals("b", request.getValue().path("Bucket").asString());
        assertEquals("k", request.getValue().path("Key").asString());
        assertEquals("aws:kms", request.getValue().path("ServerSideEncryption").asString());
        assertEquals(KEY, request.getValue().path("SSEKMSKeyId").asString());
    }

    @Test
    void anArtifactWithoutAKeyNamesNoEncryption() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(authorizer.refusal(any(), anyString(), any(), anyString(), anyString())).thenReturn(Optional.empty());

        access.requireMayWrite(project(), ROLE, REGION, "b", "k", null);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(authorizer).refusal(any(), eq("s3:PutObject"), request.capture(), eq(ACCOUNT), eq(REGION));
        assertTrue(request.getValue().path("ServerSideEncryption").isMissingNode());
        assertTrue(request.getValue().path("SSEKMSKeyId").isMissingNode());
    }

    @Test
    void aRefusalIsTheAccessDeniedOfS3OrOfKms() {
        assertTrue(CodeBuildS3Access.isRefusal(new AwsException("AccessDenied", "x", 403)));
        assertTrue(CodeBuildS3Access.isRefusal(new AwsException("AccessDeniedException", "x", 400)));
        assertFalse(CodeBuildS3Access.isRefusal(new AwsException("NoSuchBucket", "x", 404)));
    }

    private static Project project() {
        Project project = new Project();
        project.setName("p");
        project.setArn("arn:aws:codebuild:" + REGION + ":" + ACCOUNT + ":project/p");
        project.setServiceRole(ROLE);
        return project;
    }
}
