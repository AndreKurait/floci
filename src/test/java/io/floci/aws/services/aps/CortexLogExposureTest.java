package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * What the managed Cortex's log may carry out of Floci. A line is sent only as the one tenant it names, read strictly
 * and within a bound; an event carries the fields AMP shows and no other; nothing but the shipper reads the container's
 * log; and the request headers forwarded to Cortex, which it logs, are a closed list.
 */
class CortexLogExposureTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "/aws/vendedlogs/amp";
    private static final String OTHER_GROUP = "/aws/vendedlogs/amp-other";
    private static final String TS = "2026-12-19T21:23:17.580433312Z";
    private static final String TENANT = ACCOUNT + "_ws-1";
    private static final String OTHER_TENANT = ACCOUNT + "_ws-2";

    private final ContainerLogStreamer streamer = mock(ContainerLogStreamer.class);
    private final ContainerLogSink sink = mock(ContainerLogSink.class);
    private CortexLogShipper shipper;

    @BeforeEach
    void twoWorkspacesLogEachToItsOwnGroup() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        ApsLoggingStore store = new ApsLoggingStore(storageFactory);
        for (String[] workspace : new String[][] {{"ws-1", GROUP}, {"ws-2", OTHER_GROUP}}) {
            String arn = "arn:aws:logs:eu-west-1:" + ACCOUNT + ":log-group:" + workspace[1] + ":*";
            LoggingConfiguration events = new LoggingConfiguration();
            events.setWorkspaceId(workspace[0]);
            events.setLogGroupArn(arn);
            events.setStatus("ACTIVE");
            store.logging().put("eu-west-1::" + workspace[0], events);
            QueryLoggingConfiguration queries = new QueryLoggingConfiguration();
            queries.setWorkspaceId(workspace[0]);
            queries.setLogGroupArn(arn);
            queries.setQspThreshold(0);
            queries.setStatus("ACTIVE");
            store.queryLogging().put("eu-west-1::" + workspace[0], queries);
        }
        shipper = new CortexLogShipper(streamer, sink, store);
    }

    @Test
    void aLineOfAWorkspaceIsSentToThatWorkspacesGroup() {
        shipper.ship(JSON.writeValueAsString(ruleFailed(TENANT)));
        shipper.ship(JSON.writeValueAsString(query(OTHER_TENANT, "sum(up)")));

        verify(sink).putEvents(eq(ACCOUNT), eq(GROUP), eq("ws-1"), anyList(), eq("eu-west-1"));
        verify(sink).putEvents(eq(ACCOUNT), eq(OTHER_GROUP), eq("ws-2/queries"), anyList(), eq("eu-west-1"));
        verifyNoMoreInteractions(sink);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ws-1", "_ws-1", "000000000000_", "", "_"})
    void aLineWhoseTenantIsNotAnAccountAndAWorkspaceSendsNothing(String tenant) {
        shipper.ship(JSON.writeValueAsString(ruleFailed(tenant)));
        shipper.ship(JSON.writeValueAsString(query(tenant, "sum(up)")));

        verifyNoInteractions(sink);
    }

    @Test
    void aLineNamingNoTenantOrAnUnknownWorkspaceSendsNothing() {
        ObjectNode cortexsOwn = ruleFailed(TENANT);
        cortexsOwn.remove("user");
        shipper.ship(JSON.writeValueAsString(cortexsOwn));
        ObjectNode frontendsOwn = query(TENANT, "sum(up)");
        frontendsOwn.remove("org_id");
        shipper.ship(JSON.writeValueAsString(frontendsOwn));
        shipper.ship(JSON.writeValueAsString(ruleFailed(ACCOUNT + "_ws-3")));
        shipper.ship(JSON.writeValueAsString(query("111111111111_ws-1", "sum(up)")));

        verifyNoInteractions(sink);
    }

    @Test
    void aLineThatRepeatsAKeyIsDropped() {
        String ruleLine = JSON.writeValueAsString(ruleFailed(TENANT));
        String queryLine = JSON.writeValueAsString(query(TENANT, "sum(up)"));

        // The same tenant twice, and another tenant first or last: whichever a reader would keep, none is taken.
        shipper.ship(withRepeated(ruleLine, "user", TENANT));
        shipper.ship(withRepeated(ruleLine, "user", OTHER_TENANT));
        shipper.ship(withRepeated(queryLine, "org_id", OTHER_TENANT));
        shipper.ship("{\"org_id\":\"" + OTHER_TENANT + "\"," + queryLine.substring(1));

        verifyNoInteractions(sink);
    }

    @Test
    void aLineNamingTwoTenantsIsDropped() {
        ObjectNode rule = ruleFailed(TENANT);
        rule.put("org_id", OTHER_TENANT);
        shipper.ship(JSON.writeValueAsString(rule));
        ObjectNode asked = query(TENANT, "sum(up)");
        asked.put("user", OTHER_TENANT);
        shipper.ship(JSON.writeValueAsString(asked));

        verifyNoInteractions(sink);
    }

    @Test
    void aLineNamingItsTenantInBothFieldsAlikeIsSent() {
        ObjectNode rule = ruleFailed(TENANT);
        rule.put("org_id", TENANT);
        shipper.ship(JSON.writeValueAsString(rule));

        verify(sink).putEvents(eq(ACCOUNT), eq(GROUP), eq("ws-1"), anyList(), eq("eu-west-1"));
    }

    @Test
    void aQueryCannotNameAnotherTenantFromInsideItsText() {
        String text = "up{x=\"\",\"org_id\":\"" + OTHER_TENANT + "\",\"user\":\"" + OTHER_TENANT + "\"}";

        shipper.ship(JSON.writeValueAsString(query(TENANT, text)));

        ContainerLogSink.Event event = onlyEvent(GROUP, "ws-1/queries");
        assertEquals(text, JSON.readTree(event.message()).path("message").path("query").asString());
        verify(sink, never()).putEvents(anyString(), eq(OTHER_GROUP), anyString(), anyList(), anyString());
    }

    @Test
    void aLineOverTheBoundIsDroppedUnreadAndOneWithinItMakesAnEventCloudWatchLogsTakes() {
        ObjectNode shortest = query(TENANT, "");
        int room = CortexLogShipper.MAX_LINE_LENGTH - JSON.writeValueAsString(shortest).length();
        // Three bytes a character, the most a line's character takes.
        String widest = "\u20ac".repeat(room);

        shipper.ship(JSON.writeValueAsString(query(TENANT, widest + "\u20ac")));
        verifyNoInteractions(sink);

        String line = JSON.writeValueAsString(query(TENANT, widest));
        assertEquals(CortexLogShipper.MAX_LINE_LENGTH, line.length());
        shipper.ship(line);
        ContainerLogSink.Event event = onlyEvent(GROUP, "ws-1/queries");
        assertEquals(widest, JSON.readTree(event.message()).path("message").path("query").asString());
        assertTrue(event.message().getBytes(StandardCharsets.UTF_8).length + 26 <= 256 * 1024,
                "an event of " + event.message().getBytes(StandardCharsets.UTF_8).length + " bytes");
    }

    @Test
    void anEventCarriesTheFieldsAmpShowsAndNoOtherOfTheLine() {
        ObjectNode failed = dispatcherError(TENANT);
        failed.put("secret_key", "never-in-an-event");
        failed.put("Authorization", "AWS4-HMAC-SHA256 Credential=never-in-an-event");
        failed.put("config", "sigv4: {secret_key: never-in-an-event}");
        shipper.ship(JSON.writeValueAsString(failed));
        ObjectNode asked = query(OTHER_TENANT, "sum(up)");
        asked.put("X-Amz-Security-Token", "never-in-an-event");
        asked.put("param_secret", "never-in-an-event");
        shipper.ship(JSON.writeValueAsString(asked));

        ContainerLogSink.Event error = onlyEvent(GROUP, "ws-1");
        assertEquals(Set.of("workspaceId", "message", "component"), fields(JSON.readTree(error.message())));
        assertEquals(Set.of("log", "level"), fields(JSON.readTree(error.message()).path("message")));
        ContainerLogSink.Event queried = onlyEvent(OTHER_GROUP, "ws-2/queries");
        assertEquals(Set.of("query", "queryType", "samples", "userAgent"),
                fields(JSON.readTree(queried.message()).path("message")));
        assertFalse(error.message().contains("never-in-an-event"), error.message());
        assertFalse(queried.message().contains("never-in-an-event"), queried.message());
    }

    @Test
    void nothingButTheShippersTimedReadTakesTheContainersLog() {
        shipper.follow("cortex-1");

        // Read, never forwarded to Floci's console: at Cortex's info level the lines carry tenants' queries.
        verify(streamer).observePolled(eq("cortex-1"), any());
        verifyNoMoreInteractions(streamer);
        assertTrue(Arrays.stream(CortexSidecarManager.class.getDeclaredFields())
                .noneMatch(field -> field.getType() == ContainerLogStreamer.class),
                "the manager of the Cortex container attaches no log of its own");
    }

    @Test
    void theRequestHeadersForwardedToCortexAreAClosedList() {
        assertEquals(List.of("Content-Type", "Content-Encoding", "Accept", "X-Prometheus-Remote-Write-Version",
                "User-Agent", "X-Dashboard-Uid", "X-Panel-Id"), CortexSidecarClient.FORWARDED_REQUEST_HEADERS);
        for (String header : CortexSidecarClient.FORWARDED_REQUEST_HEADERS) {
            String name = header.toLowerCase(Locale.ROOT);
            assertFalse(name.equals("authorization") || name.equals("cookie") || name.startsWith("x-amz-")
                    || name.equals(CortexSidecarClient.TENANT_HEADER.toLowerCase(Locale.ROOT)), header);
        }
    }

    /** A failed rule evaluation as Cortex's ruler logs it, of {@code tenant}. */
    private static ObjectNode ruleFailed(String tenant) {
        ObjectNode line = JSON.createObjectNode();
        line.put("err", "vector contains metrics with the same labelset after applying rule labels");
        line.put("file", "/data/ruler/" + tenant + "/ns");
        line.put("group", "g1");
        line.put("level", "warn");
        line.put("msg", "Evaluating rule failed");
        line.put("name", "p:dup");
        line.put("ts", TS);
        line.put("user", tenant);
        return line;
    }

    /** A failed notification as Cortex's Alertmanager dispatcher logs it, of {@code tenant}. */
    private static ObjectNode dispatcherError(String tenant) {
        ObjectNode line = JSON.createObjectNode();
        line.put("component", "dispatcher");
        line.put("err", "sns/sns[0]: notify retry canceled after 6 attempts: connection refused");
        line.put("level", "error");
        line.put("msg", "Notify for alerts failed");
        line.put("ts", TS);
        line.put("user", tenant);
        return line;
    }

    /** An instant query of {@code text} as Cortex's query frontend logs its statistics, of {@code tenant}. */
    private static ObjectNode query(String tenant, String text) {
        ObjectNode line = JSON.createObjectNode();
        line.put("component", "query-frontend");
        line.put("level", "info");
        line.put("msg", "query stats");
        line.put("org_id", tenant);
        line.put("param_query", text);
        line.put("path", "/prometheus/api/v1/query");
        line.put("samples_scanned", 5);
        line.put("ts", TS);
        line.put("user_agent", "client/1");
        return line;
    }

    /** {@code line} with {@code field} given a second time, last, as {@code value}. */
    private static String withRepeated(String line, String field, String value) {
        return line.substring(0, line.length() - 1) + ",\"" + field + "\":\"" + value + "\"}";
    }

    /** The one event sent to {@code logStream} of {@code logGroup}. */
    private ContainerLogSink.Event onlyEvent(String logGroup, String logStream) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ContainerLogSink.Event>> events = ArgumentCaptor.forClass(List.class);
        verify(sink).putEvents(eq(ACCOUNT), eq(logGroup), eq(logStream), events.capture(), eq("eu-west-1"));
        assertEquals(1, events.getValue().size());
        return events.getValue().getFirst();
    }

    private static Set<String> fields(JsonNode object) {
        return object.properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet());
    }
}
