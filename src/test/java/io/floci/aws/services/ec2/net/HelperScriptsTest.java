package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the scripts in real shells. As Docker does, each is the leader of a process group of its own, and goes on when
 * nobody waits for it any more.
 */
@EnabledOnOs(OS.LINUX)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class HelperScriptsTest {
    private static final String HELPER = "helper";

    @TempDir
    Path directory;
    private final DockerClient docker = mock(DockerClient.class);
    private final HelperScripts scripts = new HelperScripts(docker);
    private final Map<String, String[]> commands = new ConcurrentHashMap<>();
    private final Map<String, Process> processes = new ConcurrentHashMap<>();
    /** The execs that Docker begins only when the test asks for it. */
    private final List<String> queued = new ArrayList<>();
    private boolean slow;
    private RuntimeException refusal;

    @BeforeEach
    void runCommandsHere() {
        when(docker.execCreateCmd(HELPER)).thenAnswer(invocation -> {
            if (refusal != null) {
                throw refusal;
            }
            String id = "exec-" + commands.size();
            ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
            when(create.withCmd(any(String[].class))).thenAnswer(call -> {
                commands.put(id, (String[]) call.getRawArguments()[0]);
                return create;
            });
            ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
            when(created.getId()).thenReturn(id);
            when(create.exec()).thenReturn(created);
            return create;
        });
        when(docker.execStartCmd(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            ExecStartCmd start = mock(ExecStartCmd.class);
            when(start.exec(any())).thenAnswer(call -> {
                ResultCallback.Adapter<Frame> callback = call.getArgument(0);
                if (slow) {
                    queued.add(id);
                } else {
                    begin(id).onExit().thenRun(callback::onComplete);
                }
                return callback;
            });
            return start;
        });
        when(docker.inspectExecCmd(anyString())).thenAnswer(invocation -> {
            Process process = processes.get(invocation.<String>getArgument(0));
            InspectExecResponse ended = mock(InspectExecResponse.class);
            when(ended.getExitCodeLong()).thenReturn((long) process.exitValue());
            InspectExecCmd inspect = mock(InspectExecCmd.class);
            when(inspect.exec()).thenReturn(ended);
            return inspect;
        });
    }

    private Process begin(String id) throws Exception {
        List<String> command = new ArrayList<>(List.of("setsid"));
        command.addAll(List.of(commands.get(id)));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(directory.resolve(id + ".txt").toFile());
        builder.environment().put("FLOCI_SCRIPTS", Files.createDirectories(directory.resolve("shm")).toString());
        builder.environment().put("RULES", directory.resolve("rules").toString());
        Process process = builder.start();
        processes.put(id, process);
        return process;
    }

    @AfterEach
    void endAll() {
        processes.values().forEach(process -> {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        });
    }

    private static void close(HelperScripts scripts, String rules) {
        assertEquals(0, scripts.close(HELPER, writes(rules), 10).exitCode());
    }

    private static String writes(String rules) {
        return "echo " + rules + " >> \"$RULES\"\n";
    }

    private List<String> rules() throws Exception {
        Path rules = directory.resolve("rules");
        return Files.exists(rules) ? Files.readAllLines(rules) : List.of();
    }

    private List<String> names() throws Exception {
        try (Stream<Path> files = Files.list(directory.resolve("shm"))) {
            return files.map(file -> file.getFileName().toString().replaceAll("-[0-9a-f-]+$", "")).sorted().toList();
        }
    }

    private void awaitRules(String... expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!rules().equals(List.of(expected)) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(List.of(expected), rules());
    }

    /** Catches: routes that come back behind the guard, as the command that writes them wakes up after it. */
    @Test
    void aScriptThatIsLateWritesNothingBehindTheNextOne() throws Exception {
        close(scripts, "new");
        // As `ip` does, a child of the script waits, and the script then writes the rules it was made with.
        assertTrue(scripts.run(HELPER, writes("closed") + "sh -c 'sleep 3; echo routes >> \"$RULES\"'\n"
                + writes("open"), 1).timedOut());
        awaitRules("new", "closed");

        assertEquals(0, scripts.run(HELPER, writes("guard"), 10).exitCode());

        Thread.sleep(3500);
        assertEquals(List.of("new", "closed", "guard"), rules());
        assertFalse(processes.get("exec-1").isAlive());
        assertEquals(List.of("floci-over", "floci-owner"), names(), "Nothing but the name that may not begin stays");
    }

    /** Catches: a command that Docker begins only when a later one has closed the namespace. */
    @Test
    void aScriptThatHasNotBegunNeverBegins() throws Exception {
        close(scripts, "new");
        slow = true;
        assertTrue(scripts.run(HELPER, writes("open"), 1).timedOut());
        slow = false;
        assertEquals(0, scripts.run(HELPER, writes("guard"), 10).exitCode());

        Process late = begin(queued.getFirst());

        assertTrue(late.waitFor(10, TimeUnit.SECONDS));
        assertEquals(1, late.exitValue());
        assertEquals(List.of("new", "guard"), rules());
        assertEquals(List.of("floci-over", "floci-owner"), names(), "Its process number may soon be another's");
    }

    /** Catches: a guard that counts although an earlier command cannot be ended: its helper has to be stopped. */
    @Test
    void nothingIsWrittenAsLongAsAnEarlierScriptMayWrite() throws Exception {
        close(scripts, "new");
        assertTrue(scripts.run(HELPER, writes("closed") + "sleep 60\n", 1).timedOut());
        awaitRules("new", "closed");
        Path process;
        try (Stream<Path> files = Files.list(directory.resolve("shm"))) {
            process = files.filter(file -> file.getFileName().toString().startsWith("floci-script-")).findFirst()
                    .orElseThrow();
        }
        // A process that leads no group: what it has started is then not known.
        Process other = new ProcessBuilder("sh", "-c", "sleep 60 & echo $! > \"$1\"; wait", "sh", process.toString())
                .start();
        processes.put("other", other);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Files.readString(process).strip().equals(Long.toString(processes.get("exec-1").pid()))
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }

        ContainerExec.Result guard = scripts.run(HELPER, writes("guard"), 15);

        assertEquals(1, guard.exitCode());
        assertEquals(List.of("new", "closed"), rules());
        scripts.removed(HELPER);
        assertEquals(0, scripts.run(HELPER, writes("guard"), 10).exitCode(), "A helper that is gone runs none");
    }

    /** Catches: a shell that is killed, as for want of memory, while the command it waits for goes on. */
    @Test
    void whatAKilledShellHasStartedWritesNothingBehindTheNextScript() throws Exception {
        close(scripts, "new");
        CompletableFuture<ContainerExec.Result> routes = CompletableFuture.supplyAsync(() -> scripts.run(HELPER,
                writes("closed") + "sh -c 'sleep 3; echo routes >> \"$RULES\"'\n", 20));
        awaitRules("new", "closed");
        processes.get("exec-1").destroyForcibly();
        assertEquals(137, routes.get(10, TimeUnit.SECONDS).exitCode());

        assertEquals(0, scripts.run(HELPER, writes("guard"), 10).exitCode());

        Thread.sleep(3500);
        assertEquals(List.of("new", "closed", "guard"), rules());
    }

    /** A script that fails has ended. What Docker refuses may have begun, so that is asked for. */
    @Test
    void aScriptThatEndedIsNotLookedFor() throws Exception {
        close(scripts, "new");
        assertEquals(7, scripts.run(HELPER, writes("half") + "exit 7\n", 10).exitCode());
        assertEquals(0, scripts.run(HELPER, writes("open"), 10).exitCode());
        refusal = new ConflictException("The helper does not run");
        assertThrows(ConflictException.class, () -> scripts.run(HELPER, writes("more"), 10));
        refusal = null;
        assertEquals(0, scripts.run(HELPER, writes("most"), 10).exitCode());

        assertEquals(List.of("new", "half", "open", "most"), rules());
        assertFalse(commands.get("exec-2")[2].contains("floci_end"), commands.get("exec-2")[2]);
        assertTrue(commands.get("exec-3")[2].contains("floci_end"), commands.get("exec-3")[2]);
    }

    /** Catches: a helper that outlives Floci, whose next start does not know what the last one left running in it. */
    @Test
    void aHelperThatComesKeepsNoScriptOfAFormerFloci() throws Exception {
        close(scripts, "new");
        assertTrue(scripts.run(HELPER, writes("closed") + "sleep 3\n" + writes("open"), 1).timedOut());
        awaitRules("new", "closed");
        HelperScripts next = new HelperScripts(docker);

        close(next, "guard");
        close(next, "again");

        Thread.sleep(3500);
        assertEquals(List.of("new", "closed", "guard", "again"), rules());
    }

    /** Catches: a command of a former Floci that Docker begins only when the next Floci has closed the helper. */
    @Test
    void aScriptOfAFormerFlociThatHasNotBegunNeverBegins() throws Exception {
        close(scripts, "closed");
        slow = true;
        assertTrue(scripts.run(HELPER, writes("routes"), 1).timedOut());
        slow = false;
        HelperScripts next = new HelperScripts(docker);
        close(next, "guard");

        Process late = begin(queued.getFirst());

        assertTrue(late.waitFor(10, TimeUnit.SECONDS));
        assertEquals(1, late.exitValue());
        assertEquals(0, next.run(HELPER, writes("new routes"), 10).exitCode());
        assertEquals(List.of("closed", "guard", "new routes"), rules());
    }

    /** Catches: a helper that starts anew, without a rule, and is opened by what was asked for before it stopped. */
    @Test
    void aHelperThatStartsAnewIsOpenedByNoEarlierScript() throws Exception {
        close(scripts, "closed");
        slow = true;
        assertTrue(scripts.run(HELPER, writes("routes"), 1).timedOut());
        slow = false;
        try (Stream<Path> files = Files.list(directory.resolve("shm"))) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }

        Process late = begin(queued.getFirst());

        assertTrue(late.waitFor(10, TimeUnit.SECONDS));
        assertEquals(1, late.exitValue());
        assertEquals(1, scripts.run(HELPER, writes("routes"), 10).exitCode());
        close(scripts, "guard");
        assertEquals(0, scripts.run(HELPER, writes("routes"), 10).exitCode());
        assertEquals(List.of("closed", "guard", "routes"), rules());
    }

    /** One that closes is let through: the helper is closed then, until the Floci that runs closes it itself. */
    @Test
    void aGuardOfAFormerFlociThatIsLateOnlyClosesTheHelperOnceMore() throws Exception {
        slow = true;
        assertTrue(scripts.close(HELPER, writes("former guard"), 1).timedOut());
        slow = false;
        HelperScripts next = new HelperScripts(docker);
        close(next, "guard");
        assertEquals(0, begin(queued.getFirst()).waitFor());

        assertEquals(1, next.run(HELPER, writes("routes"), 10).exitCode());
        close(next, "guard");
        assertEquals(0, next.run(HELPER, writes("routes"), 10).exitCode());

        assertEquals(List.of("guard", "former guard", "guard", "routes"), rules());
    }
}
