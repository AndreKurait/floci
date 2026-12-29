package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An event put on a bus encrypted with a customer managed key that is missing, disabled or pending deletion. The user
 * guide's "Dead-letter queue" page for such a bus says: "A non-retriable error is one where user action is required to
 * resolve the underlying issue, such as the specified customer managed key being disabled or missing." and "If a
 * non-retriable encryption or decryption error occurs while EventBridge is processing the event on the event bus, the
 * event is sent to the DLQ for the event bus, if one is specified."
 */
class EventBridgeBusKeyStateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/0a1b2c3d-1111-2222-3333-444455556666";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:bus-dlq";
    private static final String DEAD_LETTER_CONFIG = "{\"Arn\":\"" + QUEUE + "\"}";

    private TargetDispatcher dispatcher;
    private KmsService kms;
    private EventBridgeService service;
    private StorageBackend<String, List<ArchivedEvent>> archivedEvents;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        dispatcher = mock(TargetDispatcher.class);
        kms = mock(KmsService.class);
        Instance<KmsService> kmsInstance = mock(Instance.class);
        when(kmsInstance.isResolvable()).thenReturn(true);
        when(kmsInstance.get()).thenReturn(kms);
        archivedEvents = new InMemoryStorage<>();
        service = service(kmsInstance);
    }

    private EventBridgeService service(Instance<KmsService> kmsInstance) {
        StorageBackend<String, EventBus> buses = new InMemoryStorage<>();
        StorageBackend<String, Rule> rules = new InMemoryStorage<>();
        StorageBackend<String, List<Target>> targets = new InMemoryStorage<>();
        StorageBackend<String, Archive> archives = new InMemoryStorage<>();
        StorageBackend<String, Replay> replays = new InMemoryStorage<>();
        StorageBackend<String, Connection> connections = new InMemoryStorage<>();
        StorageBackend<String, ApiDestination> apiDestinations = new InMemoryStorage<>();
        return new EventBridgeService(buses, rules, targets, archives, archivedEvents, replays, connections,
                apiDestinations, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(), null, dispatcher,
                mock(ReplayDispatcher.class), new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class), null, kmsInstance, null, Clock.systemUTC(), allowServiceRoles());
    }

    private EventBus busWithARule(String deadLetterConfig) {
        EventBus bus = service.createEventBus("orders", null, null, KEY, KeyUse.UNASKED,
                deadLetterConfig, null, null, REGION);
        service.putRule("all", "orders", "{\"source\":[\"orders\"]}", null, RuleState.ENABLED, null, null, null,
                REGION);
        service.putTargets("all", "orders", List.of(new Target("t1", "arn:aws:sqs:us-east-1:000000000000:q", null,
                null)), REGION);
        return bus;
    }

    private EventBridgeService.PutEventsResult putEvent() {
        return service.putEvents(List.of(Map.of("EventBusName", "orders", "Source", "orders", "DetailType", "Order",
                "Detail", "{\"orderId\":\"o-1\"}")), REGION);
    }

    private static KmsService.KeyRefusal disabled() {
        return new KmsService.KeyRefusal("Disabled", new AwsException("DisabledException",
                KEY + " is disabled.", 400));
    }

    @Test
    void aDisabledKeySendsTheEventToTheBusDeadLetterQueueAndToNoTarget() {
        EventBus bus = busWithARule(DEAD_LETTER_CONFIG);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(disabled()));

        EventBridgeService.PutEventsResult result = putEvent();

        assertEquals(0, result.failedCount());
        assertEquals(1, result.entries().size());
        String eventId = result.entries().get(0).get("EventId");
        ArgumentCaptor<String> event = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).deadLetterBusEvent(eq(bus.getArn()), eq(ACCOUNT), eq(QUEUE), event.capture(), eq(REGION),
                eq("EVENT_ENCRYPTION_FAILURE"), eq(KEY + " is disabled."));
        assertTrue(event.getValue().contains(eventId), event.getValue());
        assertTrue(event.getValue().contains("o-1"), event.getValue());
        verify(dispatcher, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void aKeyPendingDeletionIsRefusedLikeADisabledOne() {
        busWithARule(DEAD_LETTER_CONFIG);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(
                "PendingDeletion", new AwsException("KMSInvalidStateException", KEY + " is pending deletion.", 400))));

        putEvent();

        verify(dispatcher).deadLetterBusEvent(anyString(), eq(ACCOUNT), eq(QUEUE), anyString(), eq(REGION),
                eq("EVENT_ENCRYPTION_FAILURE"), eq(KEY + " is pending deletion."));
        verify(dispatcher, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void aKeyThatDoesNotExistIsRefusedToo() {
        busWithARule(DEAD_LETTER_CONFIG);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(null,
                new AwsException("NotFoundException", "Key '" + KEY + "' does not exist", 400))));

        putEvent();

        verify(dispatcher).deadLetterBusEvent(anyString(), eq(ACCOUNT), eq(QUEUE), anyString(), eq(REGION),
                eq("EVENT_ENCRYPTION_FAILURE"), anyString());
        verify(dispatcher, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void anEventOfABusWithoutADeadLetterQueueIsDroppedAndTheCallStillSucceeds() {
        EventBus bus = busWithARule(null);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(disabled()));

        EventBridgeService.PutEventsResult result = putEvent();

        assertEquals(0, result.failedCount());
        verify(dispatcher).deadLetterBusEvent(eq(bus.getArn()), eq(ACCOUNT), eq((String) null), anyString(),
                eq(REGION), eq("EVENT_ENCRYPTION_FAILURE"), anyString());
        verify(dispatcher, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void aRefusedEventIsNotKeptInTheBusArchives() {
        EventBus bus = busWithARule(DEAD_LETTER_CONFIG);
        service.createArchive("keep-all", bus.getArn(), null, null, 0, REGION);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.empty());
        putEvent();
        assertEquals(1, archivedEvents.keys().size(), "the archive keeps an event the key allows");
        archivedEvents.clear();
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(disabled()));

        putEvent();

        assertTrue(archivedEvents.keys().isEmpty(), archivedEvents.keys().toString());
    }

    @Test
    void anUsableKeyDeliversTheEventAsBefore() {
        busWithARule(DEAD_LETTER_CONFIG);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.empty());

        putEvent();

        verify(dispatcher).dispatch(anyString(), any(), anyString(), eq(REGION), any());
        verify(dispatcher, never()).deadLetterBusEvent(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void aKeyRefusedForItsKindIsNotDecidedHere() {
        busWithARule(DEAD_LETTER_CONFIG);
        when(kms.dataKeyRefusal(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(null,
                new AwsException("InvalidKeyUsageException", "The key is for signing.", 400))));

        putEvent();

        verify(dispatcher).dispatch(anyString(), any(), anyString(), eq(REGION), any());
        verify(dispatcher, never()).deadLetterBusEvent(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void aBusWithoutAKeyAsksNoOne() {
        service.createEventBus("plain", null, null, null, KeyUse.UNASKED, DEAD_LETTER_CONFIG, null, null, REGION);
        service.putRule("all", "plain", "{\"source\":[\"orders\"]}", null, RuleState.ENABLED, null, null, null,
                REGION);
        service.putTargets("all", "plain", List.of(new Target("t1", "arn:aws:sqs:us-east-1:000000000000:q", null,
                null)), REGION);

        service.putEvents(List.of(Map.of("EventBusName", "plain", "Source", "orders", "DetailType", "Order",
                "Detail", "{}")), REGION);

        verifyNoInteractions(kms);
        verify(dispatcher).dispatch(anyString(), any(), anyString(), eq(REGION), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void withoutAKeyServiceTheEventIsDelivered() {
        service = service(mock(Instance.class));
        busWithARule(DEAD_LETTER_CONFIG);

        putEvent();

        verify(dispatcher).dispatch(anyString(), any(), anyString(), eq(REGION), any());
    }
}
