package io.floci.aws.services.lambda;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Event;
import com.github.dockerjava.api.model.EventType;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What only a Docker daemon shows of the volumes that functions with the same large code share. */
@QuarkusTest
class LambdaSharedCodeVolumeDockerIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final int FUNCTIONS = 4;
    /** The first try follows the deletion; one that Docker refuses is repeated by a sweep a minute or two later. */
    private static final Duration REMOVAL_LIMIT = Duration.ofMinutes(4);

    @Inject
    DockerClient docker;

    @BeforeEach
    void requireDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    @Test
    void functionsWithTheSameCodeShareOneReadOnlyCopyUntilTheLastIsDeleted() throws Exception {
        String prefix = "shared-code-" + UUID.randomUUID().toString().substring(0, 8);
        SdkBytes code = SdkBytes.fromByteArray(largeCodeZip(prefix));
        List<String> names = new ArrayList<>();
        Map<String, Set<String>> copyContainers = new ConcurrentHashMap<>();
        try (LambdaClient client = client(ACCOUNT); LambdaClient otherClient = client(OTHER_ACCOUNT);
             Closeable events = recordCopyContainers(prefix, copyContainers);
             ExecutorService starts = Executors.newFixedThreadPool(FUNCTIONS)) {
            try {
                for (int i = 0; i < FUNCTIONS; i++) {
                    names.add(prefix + "-" + i);
                    create(client, ACCOUNT, names.get(i), code);
                }
                create(otherClient, OTHER_ACCOUNT, prefix, code);

                List<Future<JsonNode>> firstStarts = new ArrayList<>();
                for (String name : names) {
                    firstStarts.add(starts.submit(() -> invoke(client, name)));
                }
                JsonNode first = firstStarts.getFirst().get();
                String volume = first.path("volume").asText();
                assertTrue(volume.contains("-code-"), first::toString);
                assertFalse(volume.contains(prefix), "a container can read the volume's name: " + volume);
                for (Future<JsonNode> start : firstStarts) {
                    JsonNode seen = start.get();
                    assertEquals(volume, seen.path("volume").asText());
                    assertEquals(first.path("changed"), seen.path("changed"), "the file was copied more than once");
                    assertEquals("EROFS", seen.path("write").asText());
                    assertEquals("755", seen.path("mode").asText());
                    assertEquals("0:0", seen.path("owner").asText());
                }

                String otherVolume = invoke(otherClient, prefix).path("volume").asText();
                assertNotEquals(volume, otherVolume, "accounts must not share a copy");
                awaitTwoCopyContainersRemoved(copyContainers);

                while (names.size() > 1) {
                    delete(client, names.removeLast());
                }
                assertEquals(volume, invoke(client, names.getFirst()).path("volume").asText());
                assertTrue(exists(volume), "a function still runs this code");
                delete(client, names.removeLast());
                awaitRemoved(volume);
                assertTrue(exists(otherVolume), "the other account's function still runs its code");
                delete(otherClient, prefix);
                awaitRemoved(otherVolume);
            } finally {
                names.forEach(name -> deleteQuietly(client, name));
                deleteQuietly(otherClient, prefix);
            }
        }
    }

    /** Waits longer than the default 30 s, after which the SDK would invoke a second time. */
    private static LambdaClient client(String account) {
        return AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1,
                UrlConnectionHttpClient.builder().socketTimeout(Duration.ofMinutes(3)));
    }

    private static void create(LambdaClient client, String account, String name, SdkBytes code) {
        client.createFunction(request -> request.functionName(name).runtime(Runtime.NODEJS20_X)
                .handler("index.handler").role("arn:aws:iam::" + account + ":role/lambda-role").timeout(60)
                .code(source -> source.zipFile(code)));
    }

    private static JsonNode invoke(LambdaClient client, String name) throws IOException {
        InvokeResponse response = client.invoke(request -> request.functionName(name));
        String payload = response.payload().asUtf8String();
        assertNull(response.functionError(), payload);
        return new ObjectMapper().readTree(payload);
    }

    private static void delete(LambdaClient client, String name) {
        client.deleteFunction(request -> request.functionName(name));
    }

    private static void deleteQuietly(LambdaClient client, String name) {
        try {
            delete(client, name);
        } catch (RuntimeException ignored) {
            // Already deleted, or never created. Cleanup must not hide the test's own result.
        }
    }

    private boolean exists(String volume) {
        try {
            docker.inspectVolumeCmd(volume).exec();
            return true;
        } catch (NotFoundException gone) {
            return false;
        }
    }

    /** Records what Docker does with the containers that code is copied through, by the container's name. */
    private Closeable recordCopyContainers(String prefix, Map<String, Set<String>> actions) throws InterruptedException {
        ResultCallback.Adapter<Event> recorder = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Event event) {
                String name = event.getActor() == null || event.getActor().getAttributes() == null ? null
                        : event.getActor().getAttributes().get("name");
                if (name != null && name.contains("codevol-" + prefix)) {
                    actions.computeIfAbsent(name, ignored -> ConcurrentHashMap.newKeySet()).add(event.getAction());
                }
            }
        };
        docker.eventsCmd().withEventTypeFilter(EventType.CONTAINER).exec(recorder);
        assertTrue(recorder.awaitStarted(30, TimeUnit.SECONDS), "Docker's events did not start");
        return recorder;
    }

    /** One container copied for each account, neither ran, and both go without a start having waited for it. */
    private static void awaitTwoCopyContainersRemoved(Map<String, Set<String>> actions) throws InterruptedException {
        long deadline = System.nanoTime() + REMOVAL_LIMIT.toNanos();
        while (actions.values().stream().filter(seen -> seen.contains("destroy")).count() < 2) {
            assertTrue(System.nanoTime() < deadline, () -> "copy containers were not removed: " + actions);
            Thread.sleep(200);
        }
        assertEquals(2, actions.size(), actions::toString);
        assertTrue(actions.values().stream().noneMatch(seen -> seen.contains("start")), actions::toString);
    }

    private void awaitRemoved(String volume) throws InterruptedException {
        long deadline = System.nanoTime() + REMOVAL_LIMIT.toNanos();
        while (exists(volume)) {
            assertTrue(System.nanoTime() < deadline, "volume " + volume + " outlived the last function with its code");
            Thread.sleep(500);
        }
    }

    /** Zeros compress to almost nothing, so the zip stays small while the unzipped code passes 32 MB. */
    private static byte[] largeCodeZip(String marker) throws IOException {
        String handler = """
                // %s
                const fs = require('fs');
                exports.handler = async () => {
                  const mount = fs.readFileSync('/proc/self/mountinfo', 'utf8').split('\\n')
                    .map((line) => line.split(' ')).find((fields) => fields[4] === '/var/task');
                  let write = 'allowed';
                  try {
                    fs.writeFileSync('/var/task/written', '');
                  } catch (error) {
                    write = error.code;
                  }
                  const file = fs.statSync('/var/task/padding.bin');
                  return {
                    volume: mount ? (mount[3].match(/volumes\\/([^/]+)\\/_data$/) || [])[1] : null,
                    changed: file.ctimeMs,
                    mode: (file.mode & 0o777).toString(8),
                    owner: file.uid + ':' + file.gid,
                    write
                  };
                };
                """.formatted(marker);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.js"));
            zip.write(handler.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("padding.bin"));
            zip.write(new byte[33 * 1024 * 1024]);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
