package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.RequestEndpoints;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3's own decision on a signed request made through a VPC endpoint, under {@code enforce-auth}: the endpoint's
 * policy decides beside the bucket's, and both are offered the keys of the request itself, how it was signed and
 * whether it was sent over TLS as S3 was told, beside the endpoint's keys.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class S3GatewayEndpointPolicyDecisionTest {

    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "endpoint-bucket";
    private static final String KEY = "report.csv";
    private static final String ACCESS_KEY = "AKIAUSER";
    private static final String DENIES_READS = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
              {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*"}]}""";
    private static final String DENIES_SIGV4_READS = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
              {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*",
               "Condition":{"StringEquals":{"s3:signatureversion":"AWS4-HMAC-SHA256"}}}]}""";
    private static final String DENIES_PLAIN_HTTP_READS = """
            {"Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
               "Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}""".formatted(BUCKET);
    private static final String DENIES_READS_FROM_ELSEWHERE = """
            {"Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
               "Condition":{"StringNotEquals":{"aws:SourceVpce":"vpce-0123456789abcdef0"}}}]}""".formatted(BUCKET);
    /** The connection as Quarkus saw it, over TLS: what S3 was told of the request's own transport says otherwise. */
    private static final RequestConnection GUEST = new RequestConnection("10.0.1.25", true, Map.of());

    @TempDir
    Path directory;

    private StorageFactory factory;
    private RequestEndpoints requestEndpoints;
    private S3Service service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().mode()).thenReturn("memory");
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        when(config.storage().wal().compactionIntervalMs()).thenReturn(3_600_000L);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.services().s3().enforceAuth()).thenReturn(true);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("memory");
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        factory = new StorageFactory(config, access);
        IamService iam = mock(IamService.class);
        when(iam.findSecretKeyForVerification(ACCESS_KEY, null, "s3")).thenReturn(Optional.of("secret"));
        requestEndpoints = mock(RequestEndpoints.class);
        service = new S3Service(factory, config, null, null, null, null, null,
                new RegionResolver("us-east-1", ACCOUNT), JacksonConfig.jsonMapper(), iam, Clock.systemUTC(), null,
                requestEndpoints);
        service.createBucket(BUCKET, "us-east-1");
    }

    @AfterEach
    void tearDown() {
        factory.shutdownAll();
    }

    /** The request is routed through an endpoint with {@code policy}; null routes it through none. */
    private void routedThrough(boolean endpoint, String policy) {
        when(requestEndpoints.route(any(), anyString(), anyString())).thenAnswer(call -> {
            RequestConnection connection = call.getArgument(0);
            return !endpoint || connection == null ? connection
                    : connection.through(new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                            "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d", "10.0.1.25", ACCOUNT, null,
                            null, policy));
        });
    }

    /** A SigV4 request by the bucket's account, which S3 was told arrived over plain HTTP or over TLS. */
    private static S3Service.RequestAuthorization signed(boolean overTls) {
        return new S3Service.RequestAuthorization(true, ACCESS_KEY, null, false, GUEST, null, overTls,
                "AWS4-HMAC-SHA256");
    }

    private void assertRefused(S3Service.RequestAuthorization authorization) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.authorizeGetObject(BUCKET, KEY, null, authorization));
        assertEquals("AccessDenied", refused.getErrorCode());
    }

    @Test
    void theEndpointsPolicyRefusesAReadTheBucketAllows() {
        routedThrough(true, DENIES_READS);
        assertRefused(signed(true));

        routedThrough(true, null);
        assertDoesNotThrow(() -> service.authorizeGetObject(BUCKET, KEY, null, signed(true)),
                "an endpoint given no policy allows");
        routedThrough(false, null);
        assertDoesNotThrow(() -> service.authorizeGetObject(BUCKET, KEY, null, signed(true)), "through no endpoint");
    }

    @Test
    void theEndpointsPolicyIsOfferedHowTheRequestWasSigned() {
        routedThrough(true, DENIES_SIGV4_READS);

        assertRefused(signed(true));
    }

    @Test
    void theBucketsPolicyIsOfferedTheRequestsOwnKeysBesideTheEndpoints() {
        routedThrough(true, null);

        service.putBucketPolicy(BUCKET, DENIES_PLAIN_HTTP_READS);
        assertRefused(signed(false));
        assertDoesNotThrow(() -> service.authorizeGetObject(BUCKET, KEY, null, signed(true)));

        service.putBucketPolicy(BUCKET, DENIES_READS_FROM_ELSEWHERE);
        assertDoesNotThrow(() -> service.authorizeGetObject(BUCKET, KEY, null, signed(true)),
                "through the endpoint the policy names");
        routedThrough(false, null);
        assertRefused(signed(true));
    }
}
