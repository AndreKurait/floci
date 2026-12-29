package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** What a closed account leaves in CloudTrail's memory goes with the account; other accounts keep theirs. */
class CloudTrailServiceAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String TRAIL = "audit";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AtomicReference<String> account = new AtomicReference<>(CLOSED);
    private CloudTrailService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Instance<RequestContext> contexts = mock(Instance.class);
        RequestContext context = mock(RequestContext.class);
        when(contexts.get()).thenReturn(context);
        when(context.getAccountId()).thenAnswer(call -> account.get());
        RegionResolver resolver = spy(new RegionResolver(REGION, CLOSED));
        doAnswer(call -> account.get()).when(resolver).getAccountId();
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(call ->
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), contexts, CLOSED));
        service = new CloudTrailService(factory, resolver, mock(IamService.class), MAPPER,
                mock(TrailBucketAccess.class), mock(TrailLogGroupAccess.class));
    }

    /** The account's logging trail, which holds every event emitted afterwards until a flush delivers it. */
    private void startTrail(String accountId) {
        account.set(accountId);
        service.createTrail(REGION, TRAIL, "audit-logs", null, null, false, false, false, false);
        service.startLogging(REGION, TRAIL);
    }

    private void emit(String accountId, String eventName) {
        account.set(accountId);
        service.emitManagementEvent(new CloudTrailService.ManagementEventInput("kms.amazonaws.com", eventName, REGION,
                "test", MAPPER.createObjectNode().put("keyId", "example"), MAPPER.createObjectNode()));
    }

    private int historyOf(String accountId) {
        account.set(accountId);
        return service.lookupEvents(REGION, null, null, null).size();
    }

    private static CloudTrailService.TrailKey keyOf(String accountId) {
        return new CloudTrailService.TrailKey(REGION, TRAIL, REGION, accountId);
    }

    @Test
    void purgeAccount_eventHistory_isDroppedWhileOtherAccountsKeepTheirs() {
        emit(CLOSED, "Decrypt");
        emit(CLOSED, "Encrypt");
        emit(OTHER, "Decrypt");
        assertEquals(2, historyOf(CLOSED));

        service.purgeAccount(CLOSED);

        assertEquals(0, historyOf(CLOSED));
        assertEquals(1, historyOf(OTHER));
    }

    @Test
    void purgeAccount_recordsWaitingForDelivery_areDroppedWhileOtherAccountsKeepTheirs() {
        startTrail(CLOSED);
        startTrail(OTHER);
        emit(CLOSED, "Decrypt");
        emit(CLOSED, "Encrypt");
        emit(OTHER, "Decrypt");
        assertEquals(2, service.pendingRecordCount(keyOf(CLOSED)));

        service.purgeAccount(CLOSED);

        assertEquals(0, service.pendingRecordCount(keyOf(CLOSED)));
        assertTrue(service.drainPendingRecords(keyOf(CLOSED)).isEmpty());
        assertEquals(1, service.pendingRecordCount(keyOf(OTHER)));
        assertEquals(List.of(keyOf(OTHER)), service.trailsWithPendingRecords());
    }

    @Test
    void purgeAccount_recordsBeingDelivered_areDropped() {
        startTrail(CLOSED);
        emit(CLOSED, "Decrypt");
        assertEquals(1, service.drainPendingRecords(keyOf(CLOSED)).size());

        service.purgeAccount(CLOSED);

        assertTrue(service.trailsWithPendingRecords().isEmpty());
    }

    @Test
    void purgeAccount_calledAgainOrForUnknownAccount_keepsOtherAccountsState() {
        startTrail(OTHER);
        emit(OTHER, "Decrypt");

        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);
        service.purgeAccount("999999999999");

        assertEquals(1, historyOf(OTHER));
        assertEquals(1, service.pendingRecordCount(keyOf(OTHER)));
    }
}
