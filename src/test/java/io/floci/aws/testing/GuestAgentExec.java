package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Where a worker check runs a command: in a guest VM's own kernel, through its QEMU guest agent, or in a container
 * worker's container. A guest VM container says so with its image's {@value #LABEL} label; it carries
 * {@value #CLIENT}, which runs the command with the agent's {@code guest-exec} and answers with the guest process's
 * output and exit status. A command is never answered from the container in a guest's place.
 */
public final class GuestAgentExec {

    public static final String LABEL = "io.floci.ec2.guest-agent";
    public static final String QEMU_GUEST_AGENT = "qemu-ga";
    public static final String CLIENT = "/usr/local/bin/floci-guest-exec";

    private GuestAgentExec() {
    }

    /** Whether {@code containerId} boots a guest VM whose commands go through its guest agent. */
    public static boolean addressesGuest(DockerClient dockerClient, String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<String, String> labels = inspect.getConfig() == null ? null : inspect.getConfig().getLabels();
        return labels != null && QEMU_GUEST_AGENT.equals(labels.get(LABEL));
    }

    /** {@code command} as it runs for {@code containerId}: in its guest, given {@code timeoutSeconds}, or as it is. */
    public static String[] forWorker(DockerClient dockerClient, String containerId, String[] command,
                                     int timeoutSeconds) {
        return addressesGuest(dockerClient, containerId) ? inGuest(command, timeoutSeconds) : command;
    }

    /** The guest-agent client invocation that runs {@code command} in the guest. */
    public static String[] inGuest(String[] command, int timeoutSeconds) {
        if (command.length == 0) {
            throw new IllegalArgumentException("A guest command needs a program");
        }
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("A guest command needs a positive timeout");
        }
        List<String> invocation = new ArrayList<>(List.of(CLIENT, "--timeout", String.valueOf(timeoutSeconds), "--"));
        invocation.addAll(List.of(command));
        return invocation.toArray(String[]::new);
    }
}
