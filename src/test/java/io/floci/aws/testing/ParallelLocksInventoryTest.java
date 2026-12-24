package io.floci.aws.testing;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ci.yml runs the test classes that start no Quarkus application four at a time. A plain class that opens a socket
 * or starts a child process declares {@link ParallelLocks#PORTS}, so a class that releases a port and binds or dials
 * it later never runs beside one the kernel could hand that port to, or one whose child still holds the released
 * listener. A class opens a socket when its source names one of the socket APIs below, or names, or extends, another
 * src/test/java class that does (a helper such as {@link LocalHttpsServer}). It starts a child process when its source
 * names a process API, or names a src/test/java or src/main/java class that does; a class this misses fails here
 * instead of flaking in a shard. A plain class that builds the {@code EmulatorConfig}
 * mapping with a {@code SmallRyeConfigBuilder} declares {@link ParallelLocks#CONFIG_MAPPING} the same way, and one
 * that sets a static of {@link ParallelLocks#EC2_CONTAINER_MANAGER_STATICS} declares that lock.
 */
class ParallelLocksInventoryTest {

    private static final Path TESTS = Path.of("src/test/java");
    private static final Path MAIN = Path.of("src/main/java");
    private static final Pattern QUARKUS = Pattern.compile("^\\s*@QuarkusTest\\b", Pattern.MULTILINE);
    private static final Pattern EXTENDS = Pattern.compile(
            "^\\s*(?:public\\s+)?(?:abstract\\s+)?(?:final\\s+)?class\\s+\\w+(?:<[^>]*>)?\\s+extends\\s+(\\w+)",
            Pattern.MULTILINE);
    private static final String SOCKET_APIS = "FreePorts|new ServerSocket|ServerSocketChannel|DatagramSocket"
            + "|Https?Server\\.create|new Socket\\(|createHttpServer|createNetServer|\\.listen\\(|\\.bind\\(";
    /**
     * Until a child process execs, it holds a copy of every socket the JVM has open, so a listener closed meanwhile
     * keeps its port bound.
     */
    private static final String CHILD_PROCESS_APIS = "new ProcessBuilder|Runtime\\.getRuntime\\(\\)\\.exec";
    private static final String PORT_HOLDING_APIS = SOCKET_APIS + "|" + CHILD_PROCESS_APIS;
    private static final Pattern STARTS_A_CHILD_PROCESS = Pattern.compile(CHILD_PROCESS_APIS);
    private static final Pattern CALLS_A_PORT_HOLDING_API = Pattern.compile(PORT_HOLDING_APIS);
    /**
     * {@link #PORT_HOLDING_APIS} with its plain-text spellings, which {@link #holdsAPort} checks by substring: a regex
     * alternation tries every spelling at every position of every source, which took most of the class's time. Keep in
     * step with {@link #SOCKET_APIS} and {@link #CHILD_PROCESS_APIS}.
     */
    private static final List<String> PORT_HOLDING_TEXT = List.of("FreePorts", "new ServerSocket",
            "ServerSocketChannel", "DatagramSocket", "new Socket(", "createHttpServer", "createNetServer", ".listen(",
            ".bind(", "new ProcessBuilder", "Runtime.getRuntime().exec", "getLocalPort");
    private static final Pattern HOLDS_A_PORT_PATTERN = Pattern.compile(
            "Https?Server\\.create|localhost:[0-9]{4}|127\\.0\\.0\\.1:[0-9]{4}");
    private static final Pattern PORTS_LOCK = Pattern.compile(
            "@ResourceLock\\(\\s*(?:value\\s*=\\s*)?ParallelLocks\\.PORTS\\b");
    private static final Pattern SHARED_PORTS_LOCK = Pattern.compile(
            "@ResourceLock\\(\\s*value\\s*=\\s*ParallelLocks\\.PORTS\\s*,\\s*mode\\s*=\\s*ResourceAccessMode\\.READ\\b");
    /** A port-0 listener with no address: a ServerSocket, a JDK HttpServer's address, or a Vert.x server. */
    private static final Pattern WILDCARD_LISTENER = Pattern.compile(
            "new ServerSocket\\(\\s*0\\s*\\)|new InetSocketAddress\\(\\s*0\\s*\\)|\\.listen\\(\\s*0\\s*\\)");
    private static final Pattern BUILDS_THE_CONFIG_MAPPING = Pattern.compile("withMapping\\(\\s*EmulatorConfig\\.class");
    private static final Pattern CONFIG_MAPPING_LOCK = Pattern.compile(
            "@ResourceLock\\(\\s*(?:value\\s*=\\s*)?ParallelLocks\\.CONFIG_MAPPING\\b");

    private static final Pattern USES_FLOCI_DOCKER_STREAMS = Pattern.compile(
            "new DockerClientProducer\\s*\\(|DockerClientProducer\\.newDockerClient\\s*\\("
                    + "|new FlociInvocationBuilder\\s*\\(");
    private static final Pattern DOCKER_ACTIVE_STREAMS_LOCK = Pattern.compile(
            "@ResourceLock\\(\\s*(?:value\\s*=\\s*)?ParallelLocks\\.DOCKER_ACTIVE_STREAMS\\b");
    private static final Pattern WRITES_EC2_CONTAINER_MANAGER_STATICS = Pattern.compile(
            "Ec2ContainerManager\\.containerBridgeIp(?:Attempts|PollMillis)\\s*=(?!=)"
                    + "|UserDataPipeline\\.userDataDecompressionTestHook\\s*=(?!=)");
    private static final Pattern EC2_CONTAINER_MANAGER_STATICS_LOCK = Pattern.compile(
            "@ResourceLock\\(\\s*(?:value\\s*=\\s*)?ParallelLocks\\.EC2_CONTAINER_MANAGER_STATICS\\b");

    /** The trees the checks read, read once for the class: each check would otherwise read all of them again. */
    private static Map<String, String> testSources;
    private static Map<String, String> mainSources;

    @BeforeAll
    static void readSources() {
        testSources = sources(TESTS);
        mainSources = sources(MAIN);
    }

    @AfterAll
    static void forgetSources() {
        testSources = null;
        mainSources = null;
    }

    /**
     * A write to the statics REST Assured routes every request through. A plain class shares its fork with three
     * others, so while one of them points the statics at its own server its neighbours send their requests there too.
     * Following the helpers that write these fields is not done here, because
     * {@link RestAssuredJsonUtils#configureAwsContentTypes()} is called by nearly every integration test, and those
     * run one class at a time.
     */
    private static final Pattern WRITES_THE_RESTASSURED_GLOBALS = Pattern.compile(
            "RestAssured\\.(config|baseURI|basePath|rootPath|port|urlEncodingEnabled)\\s*="
                    + "|RestAssured\\.replaceFiltersWith\\(|RestAssured\\.filters\\(|RestAssured\\.reset\\(");

    @Test
    void everyPlainFlociDockerStreamConsumerDeclaresItsLock() {
        Set<String> missing = missingLocks(USES_FLOCI_DOCKER_STREAMS, DOCKER_ACTIVE_STREAMS_LOCK);
        assertTrue(missing.isEmpty(), "Plain Floci Docker stream consumers without "
                + "@ResourceLock(ParallelLocks.DOCKER_ACTIVE_STREAMS): " + missing);
    }

    @Test
    void everyPlainClassThatOpensASocketOrStartsAProcessDeclaresThePortsLock() {
        Map<String, String> sources = testSources;
        Set<String> openers = openers(sources);
        Set<String> missing = new TreeSet<>();
        for (String name : openers) {
            if (isTestClass(name) && !isQuarkus(name, sources, new TreeSet<>())
                    && !PORTS_LOCK.matcher(sources.get(name)).find()) {
                missing.add(name);
            }
        }
        assertTrue(missing.isEmpty(), "Plain test classes that open a socket or start a process without "
                + "@ResourceLock(ParallelLocks.PORTS): "
                + missing + ". Use the default mode when the class releases a port and binds or dials it later, "
                + "ResourceAccessMode.READ otherwise.");
    }

    /**
     * Classes on the shared ports lock run beside each other. On macOS a listener bound to the wildcard address does
     * not keep another socket from binding 127.0.0.1 on the same port, and a loopback dial then reaches that other
     * socket, so the class's own {@code accept()} waits for good. A listener bound to the loopback address cannot be
     * shadowed that way. Checked in the class and in a src/test/java helper it names, such as {@link FakeRespServer}.
     */
    @Test
    void everyPlainClassOnTheSharedPortsLockBindsItsListenersToLoopback() {
        Map<String, String> sources = testSources;
        Set<String> wildcardHelpers = new TreeSet<>();
        sources.forEach((name, source) -> {
            if (!isTestClass(name) && WILDCARD_LISTENER.matcher(source).find()) {
                wildcardHelpers.add(name);
            }
        });
        Pattern helpers = wildcardHelpers.isEmpty() ? null
                : Pattern.compile("\\b(?:" + String.join("|", wildcardHelpers) + ")\\b");
        Set<String> wildcard = new TreeSet<>();
        sources.forEach((name, source) -> {
            if (isTestClass(name) && SHARED_PORTS_LOCK.matcher(source).find()
                    && (WILDCARD_LISTENER.matcher(source).find()
                    || (helpers != null && helpers.matcher(source).find()))) {
                wildcard.add(name);
            }
        });
        assertTrue(wildcard.isEmpty(), "Plain test classes on the shared ports lock with a listener on the wildcard "
                + "address: " + wildcard + ". Bind it to InetAddress.getLoopbackAddress().");
    }

    @Test
    void everyPlainClassThatChangesTheEc2ContainerManagerStaticsDeclaresItsLock() {
        Set<String> missing = missingLocks(WRITES_EC2_CONTAINER_MANAGER_STATICS, EC2_CONTAINER_MANAGER_STATICS_LOCK);
        assertTrue(missing.isEmpty(), "Plain test classes that set the Ec2ContainerManager bridge IP poll or the "
                + "UserDataPipeline decompression hook without "
                + "@ResourceLock(ParallelLocks.EC2_CONTAINER_MANAGER_STATICS): " + missing);
    }

    @Test
    void everyPlainClassThatBuildsTheConfigMappingDeclaresItsLock() {
        Set<String> missing = missingLocks(BUILDS_THE_CONFIG_MAPPING, CONFIG_MAPPING_LOCK);
        assertTrue(missing.isEmpty(), "Plain test classes that build the EmulatorConfig mapping without "
                + "@ResourceLock(ParallelLocks.CONFIG_MAPPING): " + missing);
    }

    @Test
    void everyPlainClassThatWritesTheRestAssuredGlobalsDeclaresThePortsLock() {
        Set<String> missing = missingLocks(WRITES_THE_RESTASSURED_GLOBALS, PORTS_LOCK);
        assertTrue(missing.isEmpty(), "Plain test classes that write the RestAssured globals without "
                + "@ResourceLock(ParallelLocks.PORTS): " + missing + ". No other plain class may rewrite the statics "
                + "while one of them points them at its own server.");
    }

    private static Set<String> missingLocks(Pattern usage, Pattern lock) {
        Map<String, String> sources = testSources;
        Set<String> missing = new TreeSet<>();
        sources.forEach((name, source) -> {
            if (isTestClass(name) && usage.matcher(source).find()
                    && !isQuarkus(name, sources, new TreeSet<>()) && !lock.matcher(source).find()) {
                missing.add(name);
            }
        });
        return missing;
    }

    /**
     * The classes whose source names a socket or process API, and the test classes that name, or extend, a helper whose
     * source calls one: one hop, because a fixture that only names an address (a {@code localhost:4566} endpoint) would
     * otherwise pull in every class that uses it. A src/main/java class counts as a helper only when it starts a
     * process. ParallelLocks and this class name the APIs without opening any.
     */
    private static Set<String> openers(Map<String, String> sources) {
        Set<String> skipped = Set.of(ParallelLocks.class.getSimpleName(),
                ParallelLocksInventoryTest.class.getSimpleName());
        Set<String> openers = new TreeSet<>();
        Set<String> helpers = new TreeSet<>();
        sources.forEach((name, source) -> {
            if (!skipped.contains(name) && holdsAPort(source)) {
                openers.add(name);
                if (!isTestClass(name) && CALLS_A_PORT_HOLDING_API.matcher(source).find()) {
                    helpers.add(name);
                }
            }
        });
        mainSources.forEach((name, source) -> {
            if (STARTS_A_CHILD_PROCESS.matcher(source).find()) {
                helpers.add(name);
            }
        });
        if (!helpers.isEmpty()) {
            Pattern names = Pattern.compile("\\b(?:" + String.join("|", helpers) + ")\\b");
            sources.forEach((name, source) -> {
                // Each name is a whole word, so it is also a substring: the pattern runs only where one occurs.
                if (!skipped.contains(name) && helpers.stream().anyMatch(source::contains)
                        && names.matcher(source).find()) {
                    openers.add(name);
                }
            });
        }
        return openers;
    }

    private static boolean holdsAPort(String source) {
        return PORT_HOLDING_TEXT.stream().anyMatch(source::contains) || HOLDS_A_PORT_PATTERN.matcher(source).find();
    }

    private static boolean isTestClass(String name) {
        return name.endsWith("Test") || name.endsWith("Tests") || name.endsWith("TestCase") || name.startsWith("Test");
    }

    private static boolean isQuarkus(String name, Map<String, String> sources, Set<String> seen) {
        String source = sources.get(name);
        if (source == null || !seen.add(name)) {
            return false;
        }
        if (QUARKUS.matcher(source).find()) {
            return true;
        }
        Matcher parent = EXTENDS.matcher(source);
        return parent.find() && isQuarkus(parent.group(1), sources, seen);
    }

    private static Map<String, String> sources(Path root) {
        Map<String, String> sources = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(file -> file.toString().endsWith(".java")).forEach(file -> {
                String fileName = file.getFileName().toString();
                try {
                    sources.put(fileName.substring(0, fileName.length() - ".java".length()),
                            Files.readString(file, StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sources;
    }
}
