package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.AsyncDockerCmd;
import com.github.dockerjava.api.command.SyncDockerCmd;
import com.github.dockerjava.api.model.Version;
import com.github.dockerjava.api.model.VersionComponent;
import com.github.dockerjava.api.model.VersionPlatform;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerJavaNativeSupportTest {

    private static final Pattern DOCKER_COMMAND = Pattern.compile("\\.(\\w+Cmd)\\(");

    // Catches: a new Docker command whose answer only the JVM can read, as listing images was in the native image.
    @Test
    void theAnswerOfEveryDockerCommandFlociRunsIsRegisteredForNativeReflection() throws IOException {
        Set<String> commands = new TreeSet<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                DOCKER_COMMAND.matcher(Files.readString(source)).results().map(call -> call.group(1))
                        .forEach(commands::add);
            }
        }
        List<String> registered = Arrays.asList(
                DockerJavaNativeSupport.class.getAnnotation(RegisterForReflection.class).classNames());
        Set<String> missing = new TreeSet<>();
        for (Method method : DockerClient.class.getMethods()) {
            String answer = commands.contains(method.getName()) ? answer(method.getReturnType()) : "";
            if (answer.startsWith("com.github.dockerjava.") && !registered.contains(answer)) {
                missing.add(method.getName() + " answers with " + answer);
            }
        }
        assertTrue(commands.contains("listImagesCmd"), "the search finds commands: " + commands);
        assertEquals(Set.of(), missing);
    }

    /** The class of a command's answer, or of its elements when that is a list. */
    private static String answer(Class<?> command) {
        for (Type parent : command.getGenericInterfaces()) {
            if (parent instanceof ParameterizedType type
                    && (type.getRawType() == SyncDockerCmd.class || type.getRawType() == AsyncDockerCmd.class)) {
                Type[] arguments = type.getActualTypeArguments();
                Type answer = arguments[arguments.length - 1];
                return (answer instanceof ParameterizedType list ? list.getActualTypeArguments()[0] : answer).getTypeName();
            }
        }
        return "";
    }

    @Test
    void versionCommandResponseTypesAreRegisteredForNativeReflection() {
        RegisterForReflection registration = DockerJavaNativeSupport.class.getAnnotation(RegisterForReflection.class);
        assertNotNull(registration);
        List<String> registered = Arrays.asList(registration.classNames());
        for (Class<?> type : List.of(Version.class, VersionComponent.class, VersionPlatform.class)) {
            assertTrue(registered.contains(type.getName()), type.getName());
        }
    }

    @Test
    void gatewayPriorityNetworkIsRegisteredForNativeReflection() {
        RegisterForReflection registration = DockerJavaNativeSupport.class.getAnnotation(RegisterForReflection.class);
        assertTrue(Arrays.asList(registration.classNames())
                .contains("io.floci.aws.services.ec2.net.VpcNetworkManager$GatewayPriorityNetwork"));
    }
}
