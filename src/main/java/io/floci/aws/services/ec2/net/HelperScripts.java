package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import io.floci.core.docker.ContainerExec;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Runs the scripts that write routes and rules in network helpers, so that none writes behind a later one. Docker does
 * not end a command whose time is up: it goes on in the helper, and one that Docker had not started yet begins when its
 * turn comes. Either would put back what was withdrawn since. So each script has a name, and the next one in the helper
 * first ends those that were not seen to end, and does nothing itself as long as one of them may still write.
 */
public final class HelperScripts {

    /**
     * {@code floci_end} forbids a script to begin before it looks for its process, and a script names its process
     * before it asks whether it may begin: whichever comes first, one of them finds the other. The files are on a file
     * system in memory: a restart of the helper, which gives the process numbers out again, empties it.
     */
    private static final String PROLOGUE = """
            floci_scripts=${FLOCI_SCRIPTS:-/dev/shm}/floci
            trap 'rm -f "$floci_scripts-script-NAME"' EXIT
            echo $$ > "$floci_scripts-script-NAME" || exit 1
            [ ! -e "$floci_scripts-over-NAME" ] || exit 1
            floci_owns() {
                read -r floci_owner < "$floci_scripts-owner" && [ "$floci_owner" = OWNER ]
            }
            """;

    /**
     * Of what a former Floci asked for, or this one before the helper started anew, Docker may have a script left that
     * nobody ends any more. So a script begins only in a helper that its own Floci has closed since the start.
     */
    private static final String ASK = """
            floci_owns 2>/dev/null || {
                echo 'This Floci has not closed this helper yet' >&2
                exit 1
            }
            """;

    private static final String OWN = """
            floci_owns 2>/dev/null || echo OWNER > "$floci_scripts-owner" || exit 1
            """;

    /** Docker makes each command the leader of a process group of its own; one that is not may have left others. */
    private static final String END = """
            floci_end() {
                echo > "$floci_scripts-over-$1" || return 1
                floci_process=
                read -r floci_process 2>/dev/null < "$floci_scripts-script-$1" || :
                [ -n "$floci_process" ] || return 0
                kill -KILL "-$floci_process" 2>/dev/null || ! kill -KILL "$floci_process" 2>/dev/null || return 1
                floci_looks=100
                while kill -0 "-$floci_process" 2>/dev/null; do
                    floci_looks=$((floci_looks - 1))
                    [ "$floci_looks" -gt 0 ] || return 1
                    sleep 0.1
                done
                rm -f "$floci_scripts-script-$1"
            }
            floci_runs() {
                echo 'An earlier command of Floci may still write in this helper' >&2
                exit 1
            }
            """;

    private static final String END_ALL = """
            for floci_script in "$floci_scripts"-script-*; do
                floci_name=${floci_script##*-script-}
                [ "$floci_name" != NAME ] && [ -e "$floci_script" ] || continue
                floci_end "$floci_name" || floci_runs
            done
            """;

    private final DockerClient docker;
    private final String owner = UUID.randomUUID().toString();
    /** By helper, the names of the scripts that were not seen to end. */
    private final Map<String, Set<String>> unended = new ConcurrentHashMap<>();

    public HelperScripts(DockerClient docker) {
        this.docker = docker;
    }

    /**
     * Runs {@code script} once no earlier script of this Floci writes in the helper any more, and not at all unless
     * this Floci was the last to close it, by {@link #close}. The script has {@code arguments} as its positional ones.
     */
    public ContainerExec.Result run(String helper, String script, int timeoutSeconds, String... arguments) {
        return run(helper, script, timeoutSeconds, false, arguments);
    }

    /**
     * Runs a {@code script} that closes the helper. It also ends the scripts that a former Floci left there, and from
     * then on none of that Floci begins but one that closes it, too.
     */
    public ContainerExec.Result close(String helper, String script, int timeoutSeconds) {
        return run(helper, script, timeoutSeconds, true);
    }

    private ContainerExec.Result run(String helper, String script, int timeoutSeconds, boolean all,
                                     String... arguments) {
        String name = UUID.randomUUID().toString();
        Set<String> earlier = unended.getOrDefault(helper, Set.of());
        boolean ended = false;
        try {
            ContainerExec.Result result = ContainerExec.run(docker, helper,
                    VpcRoutingCommands.shell(named(name, earlier, all), script, arguments), timeoutSeconds);
            // Docker gives no exit code of a command that it takes for a running one. What a shell has started goes on
            // when a signal ends the shell alone.
            ended = !result.timedOut() && result.exitCode() >= 0 && result.exitCode() < 128;
            if (ended && result.exitCode() == 0 && !earlier.isEmpty()) {
                unended.computeIfPresent(helper, (key, names) -> {
                    Set<String> left = names.stream().filter(one -> !earlier.contains(one))
                            .collect(Collectors.toUnmodifiableSet());
                    return left.isEmpty() ? null : left;
                });
            }
            return result;
        } finally {
            if (!ended) {
                unended.compute(helper, (key, names) -> Stream.concat(Stream.of(name),
                        Stream.ofNullable(names).flatMap(Set::stream)).collect(Collectors.toUnmodifiableSet()));
            }
        }
    }

    private String named(String name, Set<String> earlier, boolean all) {
        StringBuilder prologue = new StringBuilder((PROLOGUE + (all ? OWN : ASK)).replace("NAME", name)
                .replace("OWNER", owner));
        if (all || !earlier.isEmpty()) {
            prologue.append(END);
        }
        earlier.forEach(one -> prologue.append("floci_end ").append(one).append(" || floci_runs\n"));
        return all ? prologue.append(END_ALL.replace("NAME", name)).toString() : prologue.toString();
    }

    /** The helper was removed, and every script with it. */
    public void removed(String helper) {
        unended.remove(helper);
    }
}
