package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.AsyncDockerCmd;
import com.github.dockerjava.api.command.SyncDockerCmd;
import com.github.dockerjava.api.model.Version;
import com.github.dockerjava.api.model.VersionComponent;
import com.github.dockerjava.api.model.VersionPlatform;
import io.floci.aws.testing.MainSources;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerJavaNativeSupportTest {

    private static final Pattern COMMAND_CALL = Pattern.compile("\\.(\\w+Cmd)\\(");

    /**
     * Jackson builds the answer of each Docker command by reflection. One that is not registered works on the JVM and
     * fails only in the native image, as {@code listImagesCmd} did, so this reads the commands from Floci's sources.
     */
    @Test
    void theAnswerOfEveryDockerCommandFlociRunsIsRegisteredForNativeReflection() throws IOException {
        Set<String> called = commandsFlociCalls();
        List<String> registered = Arrays.asList(
                DockerJavaNativeSupport.class.getAnnotation(RegisterForReflection.class).classNames());
        Set<String> checked = new TreeSet<>();
        Set<String> missing = new TreeSet<>();
        for (Method command : DockerClient.class.getMethods()) {
            if (called.contains(command.getName())) {
                for (Class<?> answer : answerClasses(command.getReturnType())) {
                    checked.add(command.getName());
                    if (!registered.contains(answer.getName())) {
                        missing.add(command.getName() + " answers " + answer.getName());
                    }
                }
            }
        }
        assertTrue(checked.containsAll(Set.of("listImagesCmd", "inspectContainerCmd", "pullImageCmd")),
                () -> "The scan no longer finds the commands Floci runs: " + checked);
        assertEquals(Set.of(), missing);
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

    private static Set<String> commandsFlociCalls() throws IOException {
        Set<String> commands = new HashSet<>();
        try (Stream<Path> sources = Files.walk(MainSources.BASE_DIR)) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                Matcher call = COMMAND_CALL.matcher(Files.readString(source));
                while (call.find()) {
                    commands.add(call.group(1));
                }
            }
        }
        return commands;
    }

    /** The docker-java classes in the answer a command declares: its result, or the items of its stream. */
    private static Set<Class<?>> answerClasses(Class<?> command) {
        Set<Class<?>> classes = new HashSet<>();
        for (Type parent : command.getGenericInterfaces()) {
            if (parent instanceof ParameterizedType type) {
                Type[] arguments = type.getActualTypeArguments();
                if (type.getRawType() == SyncDockerCmd.class) {
                    collectDockerJavaClasses(arguments[0], classes);
                } else if (type.getRawType() == AsyncDockerCmd.class) {
                    collectDockerJavaClasses(arguments[1], classes);
                }
            }
        }
        return classes;
    }

    private static void collectDockerJavaClasses(Type type, Set<Class<?>> classes) {
        if (type instanceof ParameterizedType parameterized) {
            for (Type argument : parameterized.getActualTypeArguments()) {
                collectDockerJavaClasses(argument, classes);
            }
        } else if (type instanceof Class<?> plain && plain.getName().startsWith("com.github.dockerjava.")) {
            classes.add(plain);
        }
    }
}
