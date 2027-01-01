package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesCmd;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.storage.StorageFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Starts Flocis on state directories of a test's own, against a Docker that has volumes and nothing else. */
public final class StateDirectories {

    private StateDirectories() {
    }

    /**
     * A configuration with deep stubs and no state directory, for tests in which several threads reach
     * {@link FlociOwnership}. It asks for the directory, and Mockito cannot make up that answer for one thread while
     * another one asks the same mock.
     */
    public static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(null);
        return config;
    }

    /** The configuration of a Floci on {@code directory} and {@code port}. */
    public static EmulatorConfig config(Path directory, String namespace, int port) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(port);
        when(config.docker().resourceNamespace()).thenReturn(Optional.ofNullable(namespace));
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        return config;
    }

    /** What a Floci on {@code directory} does with its ID at its start. */
    public static EmulatorConfig start(Path directory, String namespace, int port, DockerClient docker) {
        return start(directory, config(directory, namespace, port), docker);
    }

    /** What a Floci that keeps its state in memory does at its start, with nothing written to {@code directory}. */
    public static EmulatorConfig startInMemory(Path directory, int port, DockerClient docker) {
        EmulatorConfig config = config(directory, null, port);
        when(config.storage().mode()).thenReturn("memory");
        return start(directory, config, docker);
    }

    /** {@link #startInMemory} for a Floci that reads the files of {@code directory} first. */
    public static EmulatorConfig startOnSeedFiles(Path directory, int port, DockerClient docker) {
        EmulatorConfig config = config(directory, null, port);
        startOnSeedFiles(directory, config, docker);
        return config;
    }

    /** {@link #startOnSeedFiles(Path, int, DockerClient)} with a configuration of the test's own. */
    public static void startOnSeedFiles(Path directory, EmulatorConfig config, DockerClient docker) {
        when(config.storage().mode()).thenReturn("memory");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        start(directory, config, docker);
    }

    /**
     * Starts a Floci on {@code directory} with the storage mode {@code mode} and, for the services in {@code own}, by
     * storage key, one of their own.
     */
    public static EmulatorConfig startMixed(Path directory, int port, String mode, Map<String, String> own,
                                            DockerClient docker) {
        EmulatorConfig config = config(directory, null, port);
        startMixed(directory, config, mode, own, docker);
        return config;
    }

    /** {@link #startMixed(Path, int, String, Map, DockerClient)} with a configuration of the test's own. */
    public static void startMixed(Path directory, EmulatorConfig config, String mode, Map<String, String> own,
                                  DockerClient docker) {
        when(config.storage().mode()).thenReturn(mode);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        EmulatorConfig.ServiceStorageOverrides services = config.storage().services();
        when(services.aps().mode()).thenReturn(Optional.ofNullable(own.get("aps")));
        when(services.ec2().mode()).thenReturn(Optional.ofNullable(own.get("ec2")));
        when(services.emrserverless().mode()).thenReturn(Optional.ofNullable(own.get("emrserverless")));
        when(services.redshift().mode()).thenReturn(Optional.ofNullable(own.get("redshift")));
        start(directory, config, docker);
    }

    private static EmulatorConfig start(Path directory, EmulatorConfig config, DockerClient docker) {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.file(anyString())).thenAnswer(call -> directory.resolve(call.<String>getArgument(0)));
        new StateDirectoryId(config, storage, docker).load();
        return config;
    }

    /** A Docker that keeps its volumes in {@code volumes}, labels by name. */
    public static DockerClient docker(Map<String, Map<String, String>> volumes) {
        DockerClient docker = mock(DockerClient.class);
        when(docker.listVolumesCmd()).thenAnswer(ignored -> {
            List<String> filters = new ArrayList<>();
            ListVolumesCmd list = mock(ListVolumesCmd.class);
            when(list.withFilter(anyString(), any())).thenAnswer(call -> {
                filters.addAll(call.<List<String>>getArgument(1));
                return list;
            });
            when(list.exec()).thenAnswer(call -> {
                List<InspectVolumeResponse> found = new ArrayList<>();
                volumes.forEach((name, labels) -> {
                    if (filters.stream().allMatch(filter -> carries(labels, filter))) {
                        found.add(volume(name, labels));
                    }
                });
                ListVolumesResponse response = mock(ListVolumesResponse.class);
                when(response.getVolumes()).thenReturn(found);
                return response;
            });
            return list;
        });
        when(docker.inspectVolumeCmd(anyString())).thenAnswer(call -> {
            String name = call.getArgument(0);
            InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
            when(inspect.exec()).thenAnswer(ignored -> {
                if (!volumes.containsKey(name)) {
                    throw new NotFoundException("no such volume");
                }
                return volume(name, volumes.get(name));
            });
            return inspect;
        });
        when(docker.createVolumeCmd()).thenAnswer(ignored -> {
            Map<String, Object> asked = new TreeMap<>();
            CreateVolumeCmd create = mock(CreateVolumeCmd.class, RETURNS_SELF);
            when(create.withName(anyString())).thenAnswer(call -> {
                asked.put("name", call.getArgument(0));
                return create;
            });
            when(create.withLabels(any())).thenAnswer(call -> {
                asked.put("labels", call.getArgument(0));
                return create;
            });
            doAnswer(call -> {
                @SuppressWarnings("unchecked")
                Map<String, String> labels = (Map<String, String>) asked.get("labels");
                volumes.putIfAbsent((String) asked.get("name"), labels);
                return null;
            }).when(create).exec();
            return create;
        });
        when(docker.removeVolumeCmd(anyString())).thenAnswer(call -> {
            String name = call.getArgument(0);
            RemoveVolumeCmd remove = mock(RemoveVolumeCmd.class);
            when(remove.exec()).thenAnswer(ignored -> {
                volumes.remove(name);
                return null;
            });
            return remove;
        });
        return docker;
    }

    private static InspectVolumeResponse volume(String name, Map<String, String> labels) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }

    private static boolean carries(Map<String, String> labels, String filter) {
        int value = filter.indexOf('=');
        return value < 0 ? labels.containsKey(filter)
                : filter.substring(value + 1).equals(labels.get(filter.substring(0, value)));
    }
}
