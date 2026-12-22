package io.floci.aws.services.neptune.proxy;

import org.antlr.v4.runtime.RuntimeMetaData;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * antlr4-runtime is held at 4.9.1, the release gremlin-language's parser is generated with: later runtimes cannot read
 * its parser tables, and 4.9.1 cannot read a later release's. So gremlin-language must stay the one library here
 * built on ANTLR. Maven's own version checks, enforcer's {@code requireUpperBoundDeps} and
 * {@code dependencyConvergence} among them, read each dependency's version after dependencyManagement, where the
 * pin hides any other library's request; this reads what each jar on the class path declares in its own POM.
 */
class AntlrRuntimeConsumersTest {

    private static final Pattern POM = Pattern.compile("META-INF/maven/([^/]+)/([^/]+)/pom\\.xml");
    private static final Pattern DEPENDENCY = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    private static final Pattern NOT_DEPENDED_ON = Pattern.compile(
            "<(dependencyManagement|build|profiles|reporting)>.*?</\\1>", Pattern.DOTALL);

    @Test
    void gremlinLanguageIsTheOnlyLibraryBuiltOnAntlr() throws IOException {
        assertEquals("4.9.1", RuntimeMetaData.VERSION, "the runtime gremlin-language's parser is generated for");

        Set<String> consumers = new TreeSet<>();
        Enumeration<URL> manifests = getClass().getClassLoader().getResources("META-INF/MANIFEST.MF");
        while (manifests.hasMoreElements()) {
            URL manifest = manifests.nextElement();
            if (!"jar".equals(manifest.getProtocol())) {
                continue;
            }
            JarURLConnection connection = (JarURLConnection) manifest.openConnection();
            connection.setUseCaches(false);
            try (JarFile jar = connection.getJarFile()) {
                for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements(); ) {
                    JarEntry entry = entries.nextElement();
                    Matcher coordinates = POM.matcher(entry.getName());
                    if (coordinates.matches() && !coordinates.group(1).equals("org.antlr")) {
                        try (InputStream pom = jar.getInputStream(entry)) {
                            if (dependsOnAntlr(new String(pom.readAllBytes(), StandardCharsets.UTF_8))) {
                                consumers.add(coordinates.group(1) + ":" + coordinates.group(2));
                            }
                        }
                    }
                }
            }
        }

        assertEquals(Set.of("org.apache.tinkerpop:gremlin-language"), consumers,
                "a library besides gremlin-language is built on ANTLR, whose runtime is held at 4.9.1");
    }

    /** Whether a POM declares a dependency, in a scope that reaches its users, on an {@code org.antlr} artifact. */
    static boolean dependsOnAntlr(String pom) {
        Matcher dependency = DEPENDENCY.matcher(NOT_DEPENDED_ON.matcher(pom).replaceAll(""));
        while (dependency.find()) {
            String declared = dependency.group(1);
            if (declared.contains("<groupId>org.antlr</groupId>") && !declared.contains("<optional>true</optional>")
                    && !declared.matches("(?s).*<scope>(test|provided)</scope>.*")) {
                return true;
            }
        }
        return false;
    }

    @Test
    void aPomIsReadForTheDependenciesItsUsersGet() {
        String antlr = "<dependency><groupId>org.antlr</groupId><artifactId>antlr4-runtime</artifactId>%s</dependency>";

        assertEquals(true, dependsOnAntlr("<dependencies>" + antlr.formatted("") + "</dependencies>"));
        assertEquals(false, dependsOnAntlr("<dependencies>" + antlr.formatted("<scope>test</scope>")
                + antlr.formatted("<optional>true</optional>") + "</dependencies>"));
        assertEquals(false, dependsOnAntlr("<dependencyManagement><dependencies>" + antlr.formatted("")
                + "</dependencies></dependencyManagement><build><plugins><plugin><dependencies>"
                + antlr.formatted("") + "</dependencies></plugin></plugins></build>"));
    }
}
