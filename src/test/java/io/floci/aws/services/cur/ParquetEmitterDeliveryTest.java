package io.floci.aws.services.cur;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement a report reaches its bucket only as AWS delivers one, as the billing service's principal
 * that the bucket's policy grants the write to, and floci-duck writes it with a session reaching that one object and
 * the run's staging object, never with the account's id.
 */
class ParquetEmitterDeliveryTest {

    private static final String ACCOUNT = "000000000002";
    private static final ParquetEmitter.Delivery DELIVERY =
            ParquetEmitter.Delivery.report("us-west-2", ACCOUNT);
    private static final IamService.ForwardAccessCredentials SESSION =
            new IamService.ForwardAccessCredentials("ASIADELIVERY00000001", "delivery-secret", "delivery-token");

    private FlociDuckClient duck;
    private IamEnforcementFilter enforcement;
    private ServiceCallAuthorizer serviceCalls;
    private ParquetEmitter emitter;

    @BeforeEach
    void setUp() {
        duck = mock(FlociDuckClient.class);
        FocusRowProjector projector = mock(FocusRowProjector.class);
        when(projector.project(List.of())).thenReturn(List.of());
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(SESSION);
        serviceCalls = mock(ServiceCallAuthorizer.class);
        S3Service s3 = mock(S3Service.class);
        when(s3.findBucketRegion("results")).thenReturn(Optional.of("eu-west-1"));
        when(s3.bucketPartition("results")).thenReturn("aws");
        emitter = new ParquetEmitter(projector, duck, s3, JacksonConfig.jsonMapper(),
                "floci-cur-staging", "us-east-1", enforcement, serviceCalls,
                new RegionResolver("us-east-1", "000000000000"));
    }

    @Test
    void aReportNamesItsAccountsDefinitionsAsTheSourceOfItsDelivery() {
        assertEquals("billingreports", DELIVERY.service());
        assertEquals("arn:aws:cur:us-east-1:000000000002:definition/*", DELIVERY.sourceArn());
    }

    @Test
    void aBucketWhosePolicyGrantsTheBillingServiceNothingGetsNoReport() {
        when(serviceCalls.authorize(anyString(), anyString(), anyString(), anyString(), anyString(),
                any()))
                .thenReturn(Decision.DENY);

        AwsException refused = assertThrows(AwsException.class,
                () -> emitter.emit("report", "results", "billing", List.of(), ACCOUNT, DELIVERY));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("billingreports.amazonaws.com"), refused.getMessage());
        assertTrue(refused.getMessage().contains("s3:PutObject"), refused.getMessage());
        verify(duck, never()).execute(anyString(), any(), any(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any(), any());
        verify(enforcement, never()).forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test
    void aGrantedBucketGetsTheReportWrittenWithASessionReachingOnlyItsObject() {
        ArgumentCaptor<String> destArn = ArgumentCaptor.captor();
        when(serviceCalls.authorize(eq("billingreports"), eq("s3:PutObject"), destArn.capture(),
                eq(DELIVERY.sourceArn()), eq(ACCOUNT),
                eq(IamConditionContextResolver.regionCalledContext("eu-west-1")))).thenReturn(Decision.ALLOW);

        ParquetEmitter.Result result = emitter.emit("report", "results", "billing", List.of(), ACCOUNT, DELIVERY);

        assertEquals("arn:aws:s3:::results/" + result.key(), destArn.getValue());
        verify(duck).execute(eq("SELECT 1 AS ok"), anyString(), anyString(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()));
        verify(duck, never()).execute(anyString(), any(), any(), eq(ACCOUNT));
        ArgumentCaptor<List<String>> reads = ArgumentCaptor.captor();
        ArgumentCaptor<List<String>> writes = ArgumentCaptor.captor();
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(ACCOUNT), eq("billingreports.amazonaws.com"),
                reads.capture(), writes.capture(), any());
        assertEquals(1, reads.getValue().size());
        assertTrue(reads.getValue().getFirst().startsWith("floci-cur-staging/cur-staging/report/"));
        assertTrue(reads.getValue().getFirst().endsWith(".ndjson"));
        assertEquals("results/" + result.key(), writes.getValue().getFirst());
        assertTrue(writes.getValue().get(1).endsWith(".result.csv"));
        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    @Test
    void theSessionEndsWhenTheWriteFails() {
        when(serviceCalls.authorize(anyString(), anyString(), anyString(), anyString(), anyString(),
                any()))
                .thenReturn(Decision.ALLOW);
        doThrow(new IllegalStateException("HTTP 403")).when(duck).execute(anyString(), any(), any(),
                eq(SESSION.accessKeyId()), any(), any());

        assertThrows(AwsException.class,
                () -> emitter.emit("report", "results", "billing", List.of(), ACCOUNT, DELIVERY));

        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    @Test
    void aReportWithNoDeliveringServiceIsNotWrittenUnderEnforcement() {
        assertThrows(AwsException.class,
                () -> emitter.emit("report", "results", "billing", List.of(), ACCOUNT));

        verify(duck, never()).execute(anyString(), any(), any(), any());
        verify(serviceCalls, never()).authorize(anyString(), anyString(), anyString(), anyString(), anyString(),
                any());
    }

    @Test
    void withEnforcementOffTheReportIsWrittenAsBefore() {
        when(enforcement.enforces()).thenReturn(false);

        emitter.emit("report", "results", "billing", List.of(), ACCOUNT, DELIVERY);

        verify(duck).execute(eq("SELECT 1 AS ok"), anyString(), anyString(), eq(ACCOUNT));
        verify(serviceCalls, never()).authorize(anyString(), anyString(), anyString(), anyString(), anyString(),
                any());
    }
}
