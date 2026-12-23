package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.EventsCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.DockerObject;
import com.github.dockerjava.api.model.Event;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.vertx.core.Context;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the Docker socket of an EC2 instance ({@link EcsInstanceDockerSocket}) shows the tasks on that instance: their own
 * containers, and nothing else of the Docker daemon Floci shares with them. A client can list and inspect these
 * containers and follow their events. It sees no container's environment, which holds the credentials Floci gives it, and
 * can change nothing. It cannot find out either whether another container exists: a name or id is looked up among the
 * instance's own containers, and each other one gets the same answer.
 *
 * <p>Two labels tell its own containers, and Floci sets both on every container of a task, whatever the task definition
 * or the image says.
 */
@ApplicationScoped
public class EcsInstanceDockerView {

    private static final Logger LOG = Logger.getLogger(EcsInstanceDockerView.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final String PATH = "/ecs-instance-docker/";
    /** The API version a client puts in front of its path; Docker answers in Floci's. */
    private static final Pattern VERSION = Pattern.compile("^/v[0-9.]+(?=/)");
    private static final Pattern INSPECT = Pattern.compile("/containers/([A-Za-z0-9][A-Za-z0-9_.-]*)/json");
    private static final String JSON = "application/json";

    private final DockerClient docker;
    private final DockerClient streamingDocker;
    /** By the id its relay puts into the path, which nobody else knows. */
    private final Map<String, View> views = new ConcurrentHashMap<>();

    private record View(String instanceId, Set<Closeable> eventStreams) {

        /** What all containers of the instance's tasks carry, and no other container. */
        private List<String> labels() {
            return List.of(ContainerStorageHelper.ECS_INSTANCE_LABEL + "=" + instanceId,
                    ContainerStorageHelper.SERVICE_LABEL + "=ecs");
        }
    }

    /** A request that is not answered from Docker. */
    private static final class Refused extends RuntimeException {
        private final int status;

        private Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    @Inject
    public EcsInstanceDockerView(DockerClient docker, @StreamingDocker DockerClient streamingDocker) {
        this.docker = docker;
        this.streamingDocker = streamingDocker;
    }

    /** Answers requests below {@link #PATH} and {@code id} with the containers of the tasks on {@code instanceId}. */
    void open(String id, String instanceId) {
        views.put(id, new View(instanceId, ConcurrentHashMap.newKeySet()));
    }

    void close(String id) {
        View view = views.remove(id);
        if (view != null) {
            view.eventStreams().forEach(EcsInstanceDockerView::end);
        }
    }

    /** Answers a request to {@code PATH + id + path of the Docker API}. May block for Docker. */
    void handle(RoutingContext ctx) {
        String id = ctx.pathParam("id");
        View view = views.get(id);
        String path = VERSION.matcher(ctx.normalizedPath().substring((PATH + id).length())).replaceFirst("");
        try {
            if (view == null) {
                throw new Refused(404, "No such container instance");
            }
            answer(ctx, view, path);
        } catch (Refused e) {
            refuse(ctx.response(), e.status, e.getMessage());
        } catch (DockerException e) {
            refuse(ctx.response(), e.getHttpStatus() >= 400 ? e.getHttpStatus() : 500, e.getMessage());
        } catch (RuntimeException e) {
            // Without the view's id: whoever knows it can ask in the place of the instance's tasks.
            LOG.warnv(e, "Could not answer {0} for the Docker socket of container instance {1}", path,
                    view == null ? null : view.instanceId());
            refuse(ctx.response(), 500, "Docker did not answer");
        }
    }

    private void answer(RoutingContext ctx, View view, String path) {
        HttpMethod method = ctx.request().method();
        if (path.equals("/_ping") && (method.equals(HttpMethod.GET) || method.equals(HttpMethod.HEAD))) {
            String version = docker.versionCmd().exec().getApiVersion();
            ctx.response().putHeader("Api-Version", version).putHeader("Ostype", "linux").end("OK");
            return;
        }
        if (!method.equals(HttpMethod.GET)) {
            throw readOnly();
        }
        Matcher inspected = INSPECT.matcher(path);
        if (path.equals("/version")) {
            answer(ctx.response(), docker.versionCmd().exec().getRawValues());
        } else if (path.equals("/containers/json")) {
            answer(ctx.response(), list(ctx.request(), view));
        } else if (path.equals("/events")) {
            follow(ctx, view);
        } else if (inspected.matches()) {
            answer(ctx.response(), inspect(inspected.group(1), view));
        } else {
            throw readOnly();
        }
    }

    private List<Map<String, Object>> list(HttpServerRequest request, View view) {
        ListContainersCmd list = docker.listContainersCmd().withShowAll(flag(request.getParam("all")))
                .withShowSize(flag(request.getParam("size")));
        String limit = request.getParam("limit");
        if (limit != null) {
            list.withLimit(Integer.valueOf(limit));
        }
        Map<String, List<String>> filters = filters(request, view);
        // The two filters whose container Docker looks up among all of the daemon's.
        for (String neighbour : List.of("before", "since")) {
            filters.computeIfPresent(neighbour,
                    (filter, containers) -> containers.stream().map(container -> idOf(container, view)).toList());
        }
        filters.forEach(list::withFilter);
        return list.exec().stream().map(DockerObject::getRawValues).toList();
    }

    /**
     * The id of the instance's container that {@code container} names the way Docker takes it: its name, its id or a
     * start of that which only one of them has.
     */
    private String idOf(String container, View view) {
        List<Container> own = docker.listContainersCmd().withShowAll(true).withFilter("label", view.labels()).exec();
        return own.stream().filter(one -> container.equals(one.getId()) || one.getNames() != null
                        && List.of(one.getNames()).contains("/" + container))
                .map(Container::getId).findFirst()
                .orElseGet(() -> {
                    List<String> started = own.stream().map(Container::getId).filter(id -> id.startsWith(container)).toList();
                    if (started.size() != 1) {
                        throw noSuchContainer(container);
                    }
                    return started.getFirst();
                });
    }

    private static Refused noSuchContainer(String container) {
        return new Refused(404, "No such container: " + container);
    }

    private Map<String, Object> inspect(String container, View view) {
        InspectContainerResponse found;
        try {
            found = docker.inspectContainerCmd(idOf(container, view)).exec();
        } catch (NotFoundException removed) {
            throw noSuchContainer(container);
        }
        Map<String, Object> shown = new LinkedHashMap<>(found.getRawValues());
        if (shown.get("Config") instanceof Map<?, ?> config) {
            Map<Object, Object> withoutEnvironment = new LinkedHashMap<>(config);
            withoutEnvironment.remove("Env");
            shown.put("Config", withoutEnvironment);
        }
        return shown;
    }

    /**
     * Answers with the events of the containers as they come, each a line, until the client leaves or stops reading, or
     * the instance is terminated.
     */
    private void follow(RoutingContext ctx, View view) {
        HttpServerRequest request = ctx.request();
        // No events of images: they carry the image's labels, which are not Floci's to set.
        EventsCmd events = streamingDocker.eventsCmd().withSince(request.getParam("since"))
                .withUntil(request.getParam("until")).withEventTypeFilter("container");
        filters(request, view).forEach((name, values) -> {
            String[] wanted = values.toArray(String[]::new);
            switch (name) {
                case "container" -> events.withContainerFilter(wanted);
                case "event" -> events.withEventFilter(wanted);
                case "image" -> events.withImageFilter(wanted);
                case "label" -> events.withLabelFilter(wanted);
                case "type" -> {
                    if (!values.contains("container")) {
                        throw readOnly();
                    }
                }
                default -> throw new Refused(400, "invalid filter '" + name + "'");
            }
        });
        HttpServerResponse response = ctx.response().setChunked(true).putHeader("Content-Type", JSON);
        Context context = ctx.vertx().getOrCreateContext();
        ResultCallback.Adapter<Event> stream = new ResultCallback.Adapter<>() {
            private volatile Throwable failure;

            @Override
            public void onStart(Closeable started) {
                super.onStart(started);
                // The client may wait for the answer before it does what it wants to see the events of.
                context.runOnContext(ignored -> response.writeHead());
            }

            @Override
            public void onNext(Event event) {
                String line = MAPPER.writeValueAsString(event.getRawValues()) + "\n";
                context.runOnContext(ignored -> {
                    if (response.closed() || response.ended()) {
                        return;
                    }
                    if (response.writeQueueFull()) {
                        // The client does not read, and Floci would hold every further event for it.
                        end(this);
                        return;
                    }
                    response.write(line);
                });
            }

            @Override
            public void onError(Throwable thrown) {
                failure = thrown;
                super.onError(thrown);
            }

            /** Whoever ends it: Docker, with or without an error, the client, or the end of the instance. */
            @Override
            public void close() throws IOException {
                super.close();
                view.eventStreams().remove(this);
                context.runOnContext(ignored -> {
                    if (response.closed() || response.ended()) {
                        return;
                    }
                    if (failure != null && !response.headWritten()) {
                        refuse(response, 502, String.valueOf(failure.getMessage()));
                    } else {
                        response.end();
                    }
                });
            }
        };
        view.eventStreams().add(stream);
        response.closeHandler(ignored -> end(stream));
        events.exec(stream);
        if (views.get(ctx.pathParam("id")) != view) {
            end(stream); // closed meanwhile, which may have missed this stream
        }
    }

    private static void end(Closeable stream) {
        try {
            stream.close();
        } catch (IOException e) {
            LOG.debugv("Could not close an event stream of Docker: {0}", e.getMessage());
        }
    }

    /**
     * The request's {@code filters}, narrowed to the containers of the view. A filter's values come as a list, or in
     * the older form as a map of them to {@code true}.
     */
    private static Map<String, List<String>> filters(HttpServerRequest request, View view) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        String given = request.getParam("filters");
        if (given != null && !given.isBlank()) {
            JsonNode parsed;
            try {
                parsed = MAPPER.readTree(given);
            } catch (JacksonException e) {
                throw new Refused(400, "invalid filters: " + given);
            }
            parsed.properties().forEach(filter -> {
                List<String> values = new ArrayList<>();
                if (filter.getValue().isArray()) {
                    filter.getValue().forEach(value -> values.add(value.asString()));
                } else {
                    filter.getValue().propertyNames().forEach(values::add);
                }
                filters.put(filter.getKey(), values);
            });
        }
        filters.computeIfAbsent("label", missing -> new ArrayList<>()).addAll(view.labels());
        return filters;
    }

    private static boolean flag(String value) {
        return value != null && Set.of("1", "true", "True").contains(value);
    }

    private static Refused readOnly() {
        return new Refused(403, "The Docker socket of a container instance only lists and inspects the containers of the"
                + " instance's tasks and shows their events in Floci");
    }

    private static void answer(HttpServerResponse response, Object body) {
        response.putHeader("Content-Type", JSON).end(MAPPER.writeValueAsString(body));
    }

    /** As Docker words an error. */
    private static void refuse(HttpServerResponse response, int status, String message) {
        answer(response.setStatusCode(status).setChunked(false), Map.of("message", message));
    }
}
