package io.floci.aws.services.elb;

import org.junit.jupiter.api.Test;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The packet integration classes extend each other for their fixtures, so a subclass runs every test it inherits
 * again, under its own profile and its own Floci start. {@code elb/packet-test-matrix.tsv} lists the tests each of
 * them is meant to run; this checks it against what JUnit would run, so a test added to a base class, a new
 * subclass or a dropped override cannot multiply the runs unnoticed.
 */
class PacketIntegrationMatrixTest {
    private static final String MATRIX = "elb/packet-test-matrix.tsv";
    private static final String SERVICES = "io.floci.aws.services.";

    @Test
    void eachPacketClassRunsExactlyTheTestsTheMatrixLists() throws Exception {
        Map<String, Set<String>> matrix = matrix();
        Map<String, Set<String>> actual = new TreeMap<>();
        for (String name : matrix.keySet()) {
            actual.put(name, effectiveTests(load(name)));
        }
        assertEquals(matrix, actual, MATRIX + " lists the tests each packet class runs");
    }

    @Test
    void anOverrideThatDropsAnInheritedTestCarriesNoJUnitAnnotation() throws Exception {
        List<String> annotated = new ArrayList<>();
        for (String name : matrix().keySet()) {
            Class<?> type = load(name);
            for (Method method : type.getDeclaredMethods()) {
                if (!isTest(method) && overridesATest(type, method)) {
                    for (Annotation annotation : method.getAnnotations()) {
                        if (annotation.annotationType().getPackageName().startsWith("org.junit")) {
                            annotated.add(name + "#" + method.getName() + " @"
                                    + annotation.annotationType().getSimpleName());
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), annotated, "an override that drops an inherited test carries no JUnit annotation");
    }

    @Test
    void everySubclassOfAPacketClassIsInTheMatrix() throws Exception {
        Set<String> listed = matrix().keySet();
        Set<Class<?>> packetClasses = new HashSet<>();
        Set<String> packages = new TreeSet<>();
        for (String name : listed) {
            Class<?> type = load(name);
            packetClasses.add(type);
            packages.add(type.getPackageName());
        }
        Set<String> missing = new TreeSet<>();
        for (String packageName : packages) {
            for (Class<?> type : classesIn(packageName)) {
                String name = type.getName().substring(SERVICES.length());
                if (!listed.contains(name) && packetClasses.stream().anyMatch(packet -> packet.isAssignableFrom(type))) {
                    missing.add(name);
                }
            }
        }
        assertEquals(Set.of(), missing, "a subclass of a packet class re-runs its tests; list it in " + MATRIX);
    }

    private static Map<String, Set<String>> matrix() throws IOException {
        Map<String, Set<String>> matrix = new TreeMap<>();
        try (InputStream in = PacketIntegrationMatrixTest.class.getClassLoader().getResourceAsStream(MATRIX)) {
            assertNotNull(in, MATRIX);
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.split("\t");
                assertEquals(3, fields.length, "class, method and reason: " + line);
                assertTrue(matrix.computeIfAbsent(fields[0], ignored -> new TreeSet<>()).add(fields[1]),
                        "listed twice: " + line);
            }
        }
        return matrix;
    }

    /** JUnit Jupiter's rule: a class runs each test method it declares or inherits, unless a subclass overrides it. */
    private static Set<String> effectiveTests(Class<?> type) {
        Set<String> seen = new HashSet<>();
        Set<String> tests = new TreeSet<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isSynthetic() || Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                if (seen.add(signature(method)) && isTest(method)) {
                    tests.add(method.getName());
                }
            }
        }
        return tests;
    }

    private static boolean overridesATest(Class<?> type, Method method) {
        for (Class<?> parent = type.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            for (Method inherited : parent.getDeclaredMethods()) {
                if (signature(inherited).equals(signature(method)) && isTest(inherited)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isTest(Method method) {
        return AnnotationSupport.isAnnotated(method, Testable.class);
    }

    private static String signature(Method method) {
        return method.getName() + Arrays.toString(method.getParameterTypes());
    }

    private static Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(SERVICES + name, false, PacketIntegrationMatrixTest.class.getClassLoader());
    }

    private static List<Class<?>> classesIn(String packageName) throws IOException, URISyntaxException,
            ClassNotFoundException {
        List<Class<?>> classes = new ArrayList<>();
        ClassLoader loader = PacketIntegrationMatrixTest.class.getClassLoader();
        for (URL url : Collections.list(loader.getResources(packageName.replace('.', '/')))) {
            if (!"file".equals(url.getProtocol())) {
                continue;
            }
            try (Stream<Path> files = Files.list(Path.of(url.toURI()))) {
                for (Path file : files.toList()) {
                    String fileName = file.getFileName().toString();
                    if (fileName.endsWith(".class") && !fileName.contains("$")) {
                        classes.add(Class.forName(packageName + "." + fileName.substring(0, fileName.length() - 6),
                                false, loader));
                    }
                }
            }
        }
        return classes;
    }
}
