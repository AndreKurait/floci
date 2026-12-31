package io.floci.aws.config;

import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class AwsResetPreservedPathsTest {

    private static final Set<Path> ALWAYS_PRESERVED = Stream.of("pricing",
                    SecurityGroupFirewallManager.POLICY_WRITERS_DIRECTORY, "amazonmq", "amplifygen3", "aps", "docdb",
                    "dsql", "ec2", "memorydb", "msk", "neptune", "opensearch", "rds", "timestream-influxdb")
            .map(name -> Path.of("/data", name)).collect(Collectors.toUnmodifiableSet());

    /** Settings that are named like a file and are none a reset could delete. */
    private static final Set<String> NO_FILES = Set.of(
            "services.ui.statusPath" // an HTTP path
    );

    // StorageFactory keeps everything under a preserved path, and Path.of("") resolves to the working directory,
    // which usually holds the data directory. A blank setting kept as a path would stop reset deleting anything.
    @Test
    void blankSettingsAreNotPreserved() {
        for (String blank : new String[] {"", " "}) {
            Map<String, String> configured = new TreeMap<>();
            EmulatorConfig config = config(EmulatorConfig.class, "", blank, configured);

            assertEquals(ALWAYS_PRESERVED, new AwsResetPreservedPaths(config, mock(ServiceConfigAccess.class)).paths());
        }
    }

    /** A new setting that names a file has to be kept by a reset, or to be listed above with the reason. */
    @Test
    void everyConfiguredFileIsPreserved() {
        Map<String, String> configured = new TreeMap<>();
        EmulatorConfig config = config(EmulatorConfig.class, "", null, configured);
        readAll(EmulatorConfig.class, config);

        Set<Path> preserved = new AwsResetPreservedPaths(config, mock(ServiceConfigAccess.class)).paths();

        Set<String> lost = new TreeSet<>();
        configured.forEach((setting, path) -> {
            if (!preserved.contains(Path.of(path)) && !NO_FILES.contains(setting)) {
                lost.add(setting);
            }
        });
        assertEquals(Set.of(), lost);
        assertEquals(Set.of(), missing(configured.keySet(), NO_FILES), "no such setting any more");
    }

    private static Set<String> missing(Set<String> settings, Set<String> named) {
        Set<String> missing = new TreeSet<>(named);
        missing.removeAll(settings);
        return missing;
    }

    /**
     * A configuration in which each optional setting whose name ends in {@code File} or {@code Path} has a path of its
     * own, or {@code value} when that is given. What was read is put into {@code configured}.
     */
    private static <T> T config(Class<T> type, String prefix, String value, Map<String, String> configured) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            String setting = prefix + method.getName();
            if (method.getName().equals("persistentPath")) {
                return "/data";
            }
            if (isSection(method)) {
                return config(method.getReturnType(), setting + ".", value, configured);
            }
            if (!namesFile(method)) {
                return null;
            }
            String path = value != null ? value : "/configured/" + setting;
            configured.put(setting, path);
            return Optional.of(path);
        }));
    }

    /** Reads every setting that names a file, so that {@link #config} puts it down. */
    private static void readAll(Class<?> type, Object config) {
        for (Method method : type.getMethods()) {
            if (isSection(method) || namesFile(method)) {
                try {
                    Object read = method.invoke(config);
                    if (isSection(method)) {
                        readAll(method.getReturnType(), read);
                    }
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(method.toString(), e);
                }
            }
        }
    }

    private static boolean isSection(Method method) {
        return method.getParameterCount() == 0 && method.getReturnType().isInterface()
                && method.getReturnType().getName().startsWith("io.floci.");
    }

    private static boolean namesFile(Method method) {
        return method.getParameterCount() == 0 && method.getReturnType() == Optional.class
                && method.getGenericReturnType().getTypeName().equals("java.util.Optional<java.lang.String>")
                && (method.getName().endsWith("File") || method.getName().endsWith("Path"));
    }
}
