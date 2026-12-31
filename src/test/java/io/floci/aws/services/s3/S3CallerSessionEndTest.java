package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.RequestEndpoints;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3's own check of a request, under {@code enforce-auth}, for a session that is held when its key is checked and has
 * ended when its caller is read: it is refused as expired, where the account's root would pass what is denied to the
 * session's role.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class S3CallerSessionEndTest {

    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "session-bucket";
    private static final String KEY = "report.csv";
    private static final String ACCESS_KEY = "ASIASESSION";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/reader";
    private static final String DENIES_THE_ROLE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
              {"Effect":"Deny","Principal":{"AWS":"%s"},"Action":"*","Resource":"*"}]}""".formatted(ROLE);
    private static final RequestConnection CLIENT = new RequestConnection("10.0.1.25", true, Map.of());

    @TempDir
    Path directory;

    private final IamService iam = mock(IamService.class);
    private final RequestEndpoints endpoints = mock(RequestEndpoints.class);
    private S3Service service;

    @BeforeEach
    void aBucketAndASession() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.services().s3().enforceAuth()).thenReturn(true);
        when(iam.findSecretKeyForVerification(ACCESS_KEY, "token", "s3")).thenReturn(Optional.of("secret"));
        when(iam.resolveCallerArns(ACCESS_KEY)).thenReturn(Optional.of(new IamService.CallerArns(
                "arn:aws:sts::" + ACCOUNT + ":assumed-role/reader/work", ROLE,
                IamService.CallerArns.TYPE_ASSUMED_ROLE, "AROAREADER:work", null)));
        when(endpoints.route(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        service = new S3Service(new InMemoryStorageFactory(ACCOUNT), config, null, null, null, null, null,
                new RegionResolver("us-east-1", ACCOUNT), JacksonConfig.jsonMapper(), iam, Clock.systemUTC(), null,
                endpoints);
        service.createBucket(BUCKET, "us-east-1");
    }

    @Test
    void theBucketsPolicyIsNotDecidedForTheAccountsRoot() {
        service.putBucketPolicy(BUCKET, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}"""
                .formatted(BUCKET, ROLE));
        assertDenied(() -> service.authorizeGetObject(BUCKET, KEY, null, signed()));

        endSession();

        assertExpired(() -> service.authorizeGetObject(BUCKET, KEY, null, signed()));
    }

    @Test
    void theEndpointsPolicyIsNotDecidedForTheAccountsRoot() {
        when(endpoints.route(any(), anyString(), anyString())).thenAnswer(call ->
                call.<RequestConnection>getArgument(0).through(new RequestEndpoint("vpce-0123456789abcdef0",
                        "vpc-0a1b2c3d", "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d", "10.0.1.25",
                        ACCOUNT, null, null, DENIES_THE_ROLE)));
        assertDenied(() -> service.authorizeWithoutBucketPolicy(signed(), "s3:ListAllMyBuckets", null, "us-east-1"));

        endSession();

        assertExpired(() -> service.authorizeWithoutBucketPolicy(signed(), "s3:ListAllMyBuckets", null, "us-east-1"));
    }

    private void endSession() {
        when(iam.resolveCallerArns(ACCESS_KEY)).thenReturn(Optional.empty());
        when(iam.sessionEnded(ACCESS_KEY)).thenReturn(true);
    }

    private static void assertDenied(Runnable request) {
        assertEquals("AccessDenied", assertThrows(AwsException.class, request::run).getErrorCode());
    }

    private static void assertExpired(Runnable request) {
        AwsRefusals.assertRefused("ExpiredToken", 400, "The provided token has expired.", request::run);
    }

    private static S3Service.RequestAuthorization signed() {
        return new S3Service.RequestAuthorization(true, ACCESS_KEY, "token", false, CLIENT, null, true,
                "AWS4-HMAC-SHA256");
    }
}
