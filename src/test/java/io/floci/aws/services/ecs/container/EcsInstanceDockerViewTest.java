package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.EventsCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Event;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.LogRecord;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What a client of an EC2 instance's Docker socket gets to see. */
@Timeout(60)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsInstanceDockerViewTest {

    private static final List<String> OF_THE_INSTANCE = List.of(ContainerStorageHelper.ECS_INSTANCE_LABEL + "=i-1",
            ContainerStorageHelper.SERVICE_LABEL + "=ecs");

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final DockerClient streamingDocker = mock(DockerClient.class);
    private final ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
    private final EcsInstanceDockerView view = new EcsInstanceDockerView(docker, streamingDocker);
    private final Vertx vertx = Vertx.vertx();
    private final HttpClient client = HttpClient.newHttpClient();
    private HttpServer server;

    @BeforeEach
    void serve() throws Exception {
        Router router = Router.router(vertx);
        router.route(EcsInstanceDockerView.PATH + ":id/*").blockingHandler(view::handle, false);
        server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        view.open("socket", "i-1");
    }

    @AfterEach
    void close() throws Exception {
        client.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort()
                + EcsInstanceDockerView.PATH + "socket" + path));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(request(path).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String filters(String json) {
        return "filters=" + URLEncoder.encode(json, StandardCharsets.UTF_8);
    }

    @Test
    void listsTheContainersOfTheInstancesTasks() throws Exception {
        instanceHas(container("c1", "app"));

        HttpResponse<String> listed = get("/v1.41/containers/json?all=1&"
                + filters("{\"label\":[\"com.amazonaws.ecs.task-arn\"],\"status\":{\"exited\":true}}"));

        assertEquals("200 [{\"Id\":\"c1\"}]", listed.statusCode() + " " + listed.body());
        verify(list).withShowAll(true);
        verify(list).withFilter("label", Stream.concat(Stream.of("com.amazonaws.ecs.task-arn"), OF_THE_INSTANCE.stream()).toList());
        verify(list).withFilter("status", List.of("exited"));

        assertEquals(200, get("/containers/json").statusCode());
        verify(list).withFilter("label", OF_THE_INSTANCE);
    }

    /** The containers Docker has for the labels of the instance's tasks. */
    private void instanceHas(Container... own) {
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(List.of(own));
    }

    private static Container container(String id, String name) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getNames()).thenReturn(new String[]{"/" + name});
        when(container.getRawValues()).thenReturn(Map.of("Id", id));
        return container;
    }

    @ParameterizedTest
    @ValueSource(strings = {"aaa111", "aaa1", "app"})
    void showsAContainerWithoutItsEnvironment(String named) throws Exception {
        instanceHas(container("aaa222", "log"), container("aaa111", "app"));
        InspectContainerResponse found = mock(InspectContainerResponse.class);
        when(found.getRawValues()).thenReturn(Map.of("Id", "aaa111", "Config",
                Map.of("Env", List.of("AWS_SECRET_ACCESS_KEY=secret"), "Image", "app:1")));
        when(docker.inspectContainerCmd("aaa111").exec()).thenReturn(found);

        String shown = get("/v1.44/containers/" + named + "/json").body();

        assertTrue(shown.contains("\"Id\":\"aaa111\"") && shown.contains("\"Image\":\"app:1\""), shown);
        assertTrue(!shown.contains("Env") && !shown.contains("secret"), shown);
        verify(list).withShowAll(true);
        verify(list).withFilter("label", OF_THE_INSTANCE);
    }

    /** A container of someone else, none at all and a start that two of its own have: Docker is never asked. */
    @ParameterizedTest
    @ValueSource(strings = {"other", "aaa"})
    void doesNotTellWhetherAnotherContainerExists(String named) throws Exception {
        instanceHas(container("aaa111", "app"), container("aaa222", "log"));

        for (String asked : List.of("/containers/" + named + "/json",
                "/containers/json?" + filters("{\"before\":[\"" + named + "\"]}"),
                "/containers/json?" + filters("{\"since\":{\"" + named + "\":true}}"))) {
            HttpResponse<String> answer = get(asked);
            assertEquals("404 {\"message\":\"No such container: " + named + "\"}", answer.statusCode() + " " + answer.body());
        }
        verify(docker, never()).inspectContainerCmd(anyString());

        assertEquals(200, get("/containers/json?" + filters("{\"since\":[\"app\"]}")).statusCode());
        verify(list).withFilter("since", List.of("aaa111"));
    }

    @Test
    void followsTheEventsUntilTheInstanceIsGone() throws Exception {
        EventsCmd events = mock(EventsCmd.class, RETURNS_SELF);
        when(streamingDocker.eventsCmd()).thenReturn(events);
        when(events.exec(any())).thenAnswer(call -> {
            call.<ResultCallback<Event>>getArgument(0).onStart(mock(Closeable.class));
            return call.getArgument(0);
        });

        // Answered before there is an event, so that a client knows from when on it sees them.
        HttpResponse<InputStream> followed = client.send(request("/events?since=7&"
                        + filters("{\"type\":[\"container\"],\"event\":[\"start\",\"die\"]}")).build(),
                HttpResponse.BodyHandlers.ofInputStream());

        assertEquals(200, followed.statusCode());
        verify(events).withSince("7");
        verify(events).withEventTypeFilter("container");
        verify(events).withEventFilter("start", "die");
        verify(events).withLabelFilter(OF_THE_INSTANCE.toArray(String[]::new));
        ArgumentCaptor<ResultCallback<Event>> stream = ArgumentCaptor.captor();
        verify(events, timeout(10_000)).exec(stream.capture());
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(followed.body(), StandardCharsets.UTF_8))) {
            Event event = mock(Event.class);
            when(event.getRawValues()).thenReturn(Map.of("Action", "start"));
            stream.getValue().onNext(event);
            assertEquals("{\"Action\":\"start\"}", lines.readLine());

            view.close("socket");
            assertNull(lines.readLine());
        }
        assertEquals(404, get("/_ping").statusCode());
    }

    @ParameterizedTest
    @CsvSource({"POST, /containers/create, 403", "DELETE, /containers/mine, 403", "POST, /v1.41/containers/mine/stop, 403",
            "GET, /containers/mine/logs, 403", "GET, /images/json, 403", "GET, /containers/mine/../../info, 403",
            // An image's own labels would decide about its events.
            "GET, /events?filters=%7B%22type%22%3A%5B%22image%22%5D%7D, 403",
            "GET, /containers/json?filters=no-json, 400", "GET, /events?filters=%7B%22node%22%3A%5B%22a%22%5D%7D, 400"})
    void refusesWhatChangesOrShowsMore(String method, String path, int status) throws Exception {
        when(streamingDocker.eventsCmd()).thenReturn(mock(EventsCmd.class, RETURNS_SELF));

        HttpResponse<String> refused = client.send(request(path)
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(status, refused.statusCode(), refused.body());
        assertTrue(refused.body().startsWith("{\"message\":\""), refused.body());
        verify(docker, never()).stopContainerCmd(anyString());
    }

    @Test
    void answersTheQuestionsAClientBeginsWith() throws Exception {
        when(docker.versionCmd().exec().getApiVersion()).thenReturn("1.47");
        when(docker.versionCmd().exec().getRawValues()).thenReturn(Map.of("ApiVersion", "1.47"));

        HttpResponse<String> ping = client.send(request("/_ping").HEAD().build(), HttpResponse.BodyHandlers.ofString());

        assertEquals("1.47", ping.headers().firstValue("Api-Version").orElseThrow());
        assertEquals("OK", get("/_ping").body());
        assertEquals("{\"ApiVersion\":\"1.47\"}", get("/version").body());
    }

    @Test
    void saysThatDockerFailed() throws Exception {
        EventsCmd events = mock(EventsCmd.class, RETURNS_SELF);
        when(streamingDocker.eventsCmd()).thenReturn(events);
        when(events.exec(any())).thenAnswer(call -> {
            call.<ResultCallback<Event>>getArgument(0).onError(new IOException("connection reset"));
            return call.getArgument(0);
        });
        when(docker.listContainersCmd()).thenThrow(new InternalServerErrorException("no space left"));

        HttpResponse<String> followed = get("/events");
        HttpResponse<String> listed = get("/containers/json");

        assertEquals("502 {\"message\":\"connection reset\"}", followed.statusCode() + " " + followed.body());
        assertEquals("500 {\"message\":\"Status 500: no space left\"}", listed.statusCode() + " " + listed.body());
    }

    /** Whoever knows the id of a view can ask in the place of the instance's tasks. */
    @Test
    void keepsTheIdOfTheViewOutOfTheLog() {
        when(docker.listContainersCmd()).thenReturn(list);
        List<LogRecord> logged = LogCapture.capture(EcsInstanceDockerView.class,
                () -> assertDoesNotThrow(() -> assertEquals(500, get("/containers/json?limit=many").statusCode())));

        List<String> lines = logged.stream().map(LogCapture::formatted).toList();
        assertEquals(List.of("Could not answer /containers/json for the Docker socket of container instance i-1"), lines);
    }

    /** What it does not read would otherwise wait in Floci's memory. */
    @Test
    void aClientThatDoesNotReadLosesItsEvents() throws Exception {
        EventsCmd events = mock(EventsCmd.class, RETURNS_SELF);
        when(streamingDocker.eventsCmd()).thenReturn(events);
        AtomicBoolean ended = new AtomicBoolean();
        when(events.exec(any())).thenAnswer(call -> {
            call.<ResultCallback<Event>>getArgument(0).onStart(() -> ended.set(true));
            return call.getArgument(0);
        });
        Event event = mock(Event.class);
        when(event.getRawValues()).thenReturn(Map.of("Action", "x".repeat(1_000_000)));
        try (Socket socket = new Socket("127.0.0.1", server.actualPort())) {
            socket.getOutputStream().write(("GET " + EcsInstanceDockerView.PATH + "socket/events HTTP/1.1\r\nHost: docker\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            ArgumentCaptor<ResultCallback<Event>> stream = ArgumentCaptor.captor();
            verify(events, timeout(10_000)).exec(stream.capture());

            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(5)).until(() -> {
                stream.getValue().onNext(event);
                return ended.get();
            });
        }
    }

    @Test
    void aClientThatLeavesEndsItsEvents() throws Exception {
        EventsCmd events = mock(EventsCmd.class, RETURNS_SELF);
        when(streamingDocker.eventsCmd()).thenReturn(events);
        Closeable daemon = mock(Closeable.class);
        when(events.exec(any())).thenAnswer(call -> {
            call.<ResultCallback<Event>>getArgument(0).onStart(daemon);
            return call.getArgument(0);
        });
        HttpClient leaving = HttpClient.newHttpClient();
        leaving.send(request("/events").build(), HttpResponse.BodyHandlers.ofInputStream());

        leaving.shutdownNow();

        verify(daemon, timeout(10_000)).close();
    }
}
