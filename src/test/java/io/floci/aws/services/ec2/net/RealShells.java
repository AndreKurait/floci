package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.model.Frame;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the commands that are meant for a helper in shells of this host. As Docker does, each is the leader of a process
 * group of its own, and goes on when nobody waits for it any more.
 */
public final class RealShells {
    /** What each command finds in its environment. */
    public final Map<String, String> environment = new ConcurrentHashMap<>();
    final Map<String, String[]> commands = new ConcurrentHashMap<>();
    final Map<String, Process> processes = new ConcurrentHashMap<>();
    /** The execs that Docker begins only when the test asks for it. */
    final List<String> queued = new ArrayList<>();
    boolean slow;
    RuntimeException refusal;
    private final Path directory;

    /** Those that {@code docker}, a mock, is asked for; their files are in {@code directory}. */
    public RealShells(DockerClient docker, Path directory) throws IOException {
        this.directory = directory;
        environment.put("FLOCI_SCRIPTS", Files.createDirectories(directory.resolve("shm")).toString());
        when(docker.execCreateCmd(anyString())).thenAnswer(invocation -> {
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

    Process begin(String id) throws IOException {
        List<String> command = new ArrayList<>(List.of("setsid"));
        command.addAll(List.of(commands.get(id)));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(directory.resolve(id + ".txt").toFile());
        builder.environment().putAll(environment);
        Process process = builder.start();
        processes.put(id, process);
        return process;
    }

    public void endAll() {
        processes.values().forEach(process -> {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        });
    }
}
