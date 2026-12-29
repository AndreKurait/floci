package io.floci.aws.testing;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import jakarta.ws.rs.Path;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Floci's REST controllers, read from its compiled classes, so that a new one is found without being named. */
public final class RestControllers {

    private static final String PACKAGE = "io.floci.aws.";

    private RestControllers() {
    }

    /** Every top-level class with a {@code @Path} of its own. */
    public static List<Class<?>> all() throws IOException, URISyntaxException {
        java.nio.file.Path classes = java.nio.file.Path.of(
                ResolvedServiceCatalog.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<Class<?>> controllers = new ArrayList<>();
        try (Stream<java.nio.file.Path> files = Files.walk(classes)) {
            for (java.nio.file.Path file : files.filter(file -> file.toString().endsWith(".class")).toList()) {
                StringBuilder name = new StringBuilder();
                classes.relativize(file).forEach(part -> name.append(name.isEmpty() ? "" : ".").append(part));
                name.setLength(name.length() - ".class".length());
                if (!name.toString().startsWith(PACKAGE) || name.indexOf("$") >= 0) {
                    continue;
                }
                Class<?> type = loaded(name.toString());
                if (type.isAnnotationPresent(Path.class)) {
                    controllers.add(type);
                }
            }
        }
        return controllers;
    }

    private static Class<?> loaded(String name) {
        try {
            return Class.forName(name, false, RestControllers.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("the scan found " + name + " but cannot load it", e);
        }
    }
}
