package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.model.DelegationPermission;
import io.floci.aws.services.iam.model.DelegationRequest;
import io.floci.aws.services.iam.model.DelegationRequestState;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * What closing an account leaves behind in the delegation requests: the view of who owns what,
 * which decides what an owner's policies grant, and the requests another account filed against it.
 */
class DelegationRequestServiceAccountPurgeTest {

    private static final String PARTNER = "000000000001";
    private static final String CUSTOMER = "000000000002";
    private static final String OTHER_CUSTOMER = "000000000003";
    private static final String CUSTOMER_ARN = "arn:aws:iam::000000000002:user/admin";
    private static final String OTHER_CUSTOMER_ARN = "arn:aws:iam::000000000003:user/admin";
    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000001:partner-notifications";

    private MutableClock clock;
    private DelegationRequestService service;
    private final List<DelegationNotifier.Notice> published = new ArrayList<>();

    @BeforeEach
    void setUp() {
        published.clear();
        DelegationNotifier notifier = mock(DelegationNotifier.class);
        doAnswer(invocation -> {
            published.addAll(invocation.getArgument(0));
            return null;
        }).when(notifier).publish(anyList());
        clock = new MutableClock();
        service = new DelegationRequestService(
                AccountAwareStorageBackend.inMemory(PARTNER), clock, notifier);
    }

    private DelegationRequest filedBy(String partnerAccountId, String workflowId, String target) {
        return service.create(partnerAccountId, REGION, new DelegationRequestService.NewRequest(
                "Set up the integration", TOPIC, workflowId, 3600,
                new DelegationPermission("arn:aws:iam::partner:policy/template/example", List.of()),
                target, null, null, null)).request();
    }

    private DelegationRequest claimed(String workflowId, String account, String arn) {
        DelegationRequest request = filedBy(PARTNER, workflowId, null);
        return service.associate(account, arn, request.getDelegationRequestId());
    }

    private DelegationRequest finalized(String workflowId, String account, String arn) {
        String id = claimed(workflowId, account, arn).getDelegationRequestId();
        service.accept(account, arn, id);
        return service.release(account, arn, id);
    }

    private static void assertNoSuchRequest(Runnable call) {
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, call::run).getErrorCode());
    }

    @Test
    void purgeAccount_ownedRequests_nolongerGrantedToTheAccount() {
        String id = claimed("workflow-1", CUSTOMER, CUSTOMER_ARN).getDelegationRequestId();
        assertEquals(List.of(id), service.requestIdsOwnedBy(CUSTOMER, CUSTOMER_ARN));
        assertEquals(CUSTOMER_ARN, service.ownerArnOf(CUSTOMER, id).orElse(null));

        service.purgeAccount(CUSTOMER);

        assertTrue(service.requestIdsOwnedBy(CUSTOMER, CUSTOMER_ARN).isEmpty());
        assertTrue(service.ownerArnOf(CUSTOMER, id).isEmpty());
    }

    @Test
    void purgeAccount_ownedRequests_notReadableByANewAccountWithTheSameId() {
        String id = claimed("workflow-1", CUSTOMER, CUSTOMER_ARN).getDelegationRequestId();

        service.purgeAccount(CUSTOMER);

        assertTrue(service.list(CUSTOMER, null).isEmpty());
        assertNoSuchRequest(() -> service.get(CUSTOMER, id));
        assertNoSuchRequest(() -> service.get(PARTNER, id));
    }

    @Test
    void purgeAccount_targetedRequest_goneBeforeTheAccountIsClaimedAgain() {
        String id = filedBy(PARTNER, "workflow-1", CUSTOMER).getDelegationRequestId();
        assertEquals(id, service.get(CUSTOMER, id).getDelegationRequestId());

        service.purgeAccount(CUSTOMER);

        assertNoSuchRequest(() -> service.get(CUSTOMER, id));
        assertNoSuchRequest(() -> service.associate(CUSTOMER, CUSTOMER_ARN, id));
    }

    @Test
    void purgeAccount_finalizedRequest_exchangeTokenNoLongerRedeems() {
        DelegationRequest request = finalized("workflow-1", CUSTOMER, CUSTOMER_ARN);
        String token = request.getExchangeToken();
        assertNotNull(service.redeem(PARTNER, token));

        service.purgeAccount(CUSTOMER);

        assertEquals("ExpiredTradeInTokenException", assertThrows(AwsException.class,
                () -> service.redeem(PARTNER, token)).getErrorCode());
    }

    @Test
    void purgeAccount_requestOwnedByTheAccount_partnerHearsItExpired() {
        String id = claimed("workflow-1", CUSTOMER, CUSTOMER_ARN).getDelegationRequestId();
        published.clear();

        service.purgeAccount(CUSTOMER);

        assertEquals(1, published.size());
        DelegationNotifier.Notice notice = published.get(0);
        assertEquals("StateChange", notice.type());
        assertEquals(id, notice.requestId());
        assertEquals(DelegationRequestState.EXPIRED.name(), notice.state());
        assertEquals(PARTNER, notice.requestorAccountId());
        assertEquals(TOPIC, notice.topicArn());
    }

    @Test
    void purgeAccount_alreadyExpiredRequest_droppedWithoutAnotherNotice() {
        String id = filedBy(PARTNER, "workflow-1", CUSTOMER).getDelegationRequestId();
        clock.advance(Duration.ofDays(2));
        assertEquals(DelegationRequestState.EXPIRED, service.get(CUSTOMER, id).getState());
        published.clear();

        service.purgeAccount(CUSTOMER);

        assertTrue(published.isEmpty());
        assertNoSuchRequest(() -> service.get(CUSTOMER, id));
    }

    @Test
    void purgeAccount_requestsTheAccountFiled_goneAndNoLongerGrantedToTheirOwners() {
        DelegationRequest filed = filedBy(CUSTOMER, "workflow-1", null);
        String id = filed.getDelegationRequestId();
        service.associate(OTHER_CUSTOMER, OTHER_CUSTOMER_ARN, id);
        assertEquals(List.of(id), service.requestIdsOwnedBy(OTHER_CUSTOMER, OTHER_CUSTOMER_ARN));
        assertEquals(OTHER_CUSTOMER_ARN, service.ownerArnOf(OTHER_CUSTOMER, id).orElse(null));

        service.purgeAccount(CUSTOMER);

        assertTrue(service.requestIdsOwnedBy(OTHER_CUSTOMER, OTHER_CUSTOMER_ARN).isEmpty());
        assertTrue(service.ownerArnOf(OTHER_CUSTOMER, id).isEmpty());
        assertNoSuchRequest(() -> service.get(OTHER_CUSTOMER, id));
    }

    @Test
    void purgeAccount_otherAccountsRequests_keptWithTheirOwnership() {
        String closing = claimed("workflow-1", CUSTOMER, CUSTOMER_ARN).getDelegationRequestId();
        String kept = claimed("workflow-2", OTHER_CUSTOMER, OTHER_CUSTOMER_ARN)
                .getDelegationRequestId();
        String unclaimed = filedBy(PARTNER, "workflow-3", null).getDelegationRequestId();
        DelegationRequest finalized = finalized("workflow-4", OTHER_CUSTOMER, OTHER_CUSTOMER_ARN);
        published.clear();

        service.purgeAccount(CUSTOMER);

        assertNoSuchRequest(() -> service.get(CUSTOMER, closing));
        assertEquals(DelegationRequestState.ASSIGNED, service.get(OTHER_CUSTOMER, kept).getState());
        assertEquals(DelegationRequestState.UNASSIGNED, service.get(PARTNER, unclaimed).getState());
        assertTrue(service.requestIdsOwnedBy(OTHER_CUSTOMER, OTHER_CUSTOMER_ARN).contains(kept));
        assertEquals(OTHER_CUSTOMER_ARN, service.ownerArnOf(OTHER_CUSTOMER, kept).orElse(null));
        assertNotNull(service.redeem(PARTNER, finalized.getExchangeToken()));
        assertEquals(1, published.size());
        assertEquals(closing, published.get(0).requestId());
    }

    @Test
    void purgeAccount_runTwiceOrForAnUnknownAccount_isHarmless() {
        String kept = claimed("workflow-1", OTHER_CUSTOMER, OTHER_CUSTOMER_ARN)
                .getDelegationRequestId();
        claimed("workflow-2", CUSTOMER, CUSTOMER_ARN);

        service.purgeAccount(CUSTOMER);
        published.clear();
        service.purgeAccount(CUSTOMER);
        service.purgeAccount("999999999999");

        assertTrue(published.isEmpty());
        assertFalse(service.list(OTHER_CUSTOMER, null).isEmpty());
        assertEquals(List.of(kept), service.requestIdsOwnedBy(OTHER_CUSTOMER, OTHER_CUSTOMER_ARN));
    }
}
