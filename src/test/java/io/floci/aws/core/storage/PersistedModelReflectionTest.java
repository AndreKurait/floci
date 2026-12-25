package io.floci.aws.core.storage;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.floci.aws.testing.MainSources;
import io.floci.core.storage.StorageBackedMap;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper;
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards against the native-image persistence bug class fixed in PR #1695: every type
 * reachable from a {@link StorageFactory#create} {@code TypeReference<Map<String, V>>}
 * must carry {@code @RegisterForReflection} (directly or via a {@code targets = ...}
 * registration), or native-image builds fail to deserialize persisted state on restart.
 *
 * <p>Persistence roots are detected statically: anonymous {@link TypeReference} subclasses
 * whose enclosing class owns a {@link StorageBackend}, {@link StorageBackedMap} or
 * {@link StorageFactory} field or a {@link StorageFactory} constructor parameter, and whose
 * captured type has the persistence shape {@code Map<String, V>}. The reachable graph then
 * follows non-static, non-transient, non-{@code @JsonIgnore} fields (including generic type
 * arguments and superclasses) and {@code @JsonSubTypes} within the project package.
 */
class PersistedModelReflectionTest {

    private static final String BASE_PACKAGE = MainSources.BASE_PACKAGE;
    private static final String PROVISIONERS = BASE_PACKAGE + ".services.cloudformation.provisioners";

    @Test
    void persistedTypesAreRegisteredForReflection() throws Exception {
        List<Class<?>> projectClasses = loadProjectClasses();
        assertFalse(projectClasses.isEmpty(), "Project class scan found nothing — scan is broken");

        Set<Class<?>> roots = findPersistenceRoots(projectClasses);
        assertFalse(roots.isEmpty(), "No persistence roots found — root detection is broken");

        List<String> violations = unregistered(roots, projectClasses);
        assertTrue(violations.isEmpty(), () ->
                "Types reachable from persisted storage are missing @RegisterForReflection"
                        + " (native-image persistence breaks on restart without it):\n  "
                        + String.join("\n  ", violations));
    }

    /**
     * A provisioner keeps what a failed update puts back as JSON and reads it with a {@link TypeReference}. In the
     * native image one that is not registered ends the update with an error, and the stack stays in progress.
     */
    @Test
    void typesThatProvisionersReadBackAreRegisteredForReflection() throws Exception {
        List<Class<?>> projectClasses = loadProjectClasses();
        Set<Class<?>> roots = new LinkedHashSet<>();
        for (Class<?> c : projectClasses) {
            if (TypeReference.class.isAssignableFrom(c) && PROVISIONERS.equals(c.getPackageName())) {
                collectProjectTypes(capturedType(c), roots);
            }
        }
        assertFalse(roots.isEmpty(), "No types found that provisioners read back — root detection is broken");

        List<String> violations = unregistered(roots, projectClasses);
        assertTrue(violations.isEmpty(), () -> "Types that provisioners read from JSON are missing"
                + " @RegisterForReflection:\n  " + String.join("\n  ", violations));
    }

    /**
     * A file store writes every property a model shows and reads its file strictly: one property the model does not
     * take sets the whole file aside, and what it held is lost at the restart. A public {@code is} or {@code get}
     * method that computes its value is such a property unless it carries {@code @JsonIgnore}.
     */
    @Test
    void whatAPersistedTypeWritesIsReadBack() throws Exception {
        ObjectMapper mapper = StorageJson.mapper();
        List<String> violations = new ArrayList<>();
        int read = 0;
        for (Class<?> type : walkReachable(findPersistenceRoots(loadProjectClasses()))) {
            if (type.isEnum() || type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
                continue;
            }
            for (BeanProperty property : writtenProperties(mapper, type)) {
                read++;
                String refusal = refusal(mapper, type, property);
                if (refusal != null) {
                    violations.add(type.getName() + "." + property.getName() + ": " + refusal);
                }
            }
        }
        assertTrue(read > 0, "No written property found — the search is broken");

        assertTrue(violations.isEmpty(), () -> "Properties a file store writes and cannot read back; one of them in a"
                + " file loses all of it at a restart. Annotate a derived method with @JsonIgnore:\n  "
                + String.join("\n  ", violations.stream().sorted().toList()));
    }

    private static List<BeanProperty> writtenProperties(ObjectMapper mapper, Class<?> type) {
        List<BeanProperty> properties = new ArrayList<>();
        mapper.acceptJsonFormatVisitor(type, new JsonFormatVisitorWrapper.Base() {
            @Override
            public JsonObjectFormatVisitor expectObjectFormat(JavaType ignored) {
                return new JsonObjectFormatVisitor.Base(getContext()) {
                    @Override
                    public void property(BeanProperty property) {
                        properties.add(property);
                    }

                    @Override
                    public void optionalProperty(BeanProperty property) {
                        properties.add(property);
                    }
                };
            }
        });
        return properties;
    }

    /** Why the store cannot read {@code property}, or null when it can. */
    private static String refusal(ObjectMapper mapper, Class<?> type, BeanProperty property) {
        String name = property.getName();
        JsonTypeInfo subtype = property.getContextAnnotation(JsonTypeInfo.class);
        if (subtype != null && name.equals(subtype.property())) {
            return null;
        }
        ValueDeserializer<Object> reader =
                mapper._deserializationContext().findRootValueDeserializer(mapper.constructType(type));
        if (reader.getKnownPropertyNames() != null && reader.getKnownPropertyNames().contains(name)) {
            return null;
        }
        try {
            mapper.readValue("{" + mapper.writeValueAsString(name) + ":null}", type);
            return null;
        } catch (JacksonException e) {
            return e.getOriginalMessage().lines().findFirst().orElse("");
        }
    }

    private List<String> unregistered(Set<Class<?>> roots, List<Class<?>> projectClasses) {
        Set<Class<?>> registered = collectRegistered(projectClasses);
        return walkReachable(roots).stream()
                .filter(c -> !c.isInterface())
                .filter(c -> !registered.contains(c))
                .map(Class::getName)
                .sorted()
                .toList();
    }

    private List<Class<?>> loadProjectClasses() throws Exception {
        URI codeSource = StorageFactory.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        Path classesDir = Path.of(codeSource);
        List<Class<?>> classes = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(classesDir)) {
            paths.filter(p -> p.toString().endsWith(".class"))
                    .forEach(p -> {
                        String name = classesDir.relativize(p).toString()
                                .replace(File.separatorChar, '.')
                                .replaceAll("\\.class$", "");
                        if (!name.startsWith(BASE_PACKAGE)) {
                            return;
                        }
                        try {
                            classes.add(Class.forName(name, false, getClass().getClassLoader()));
                        } catch (Throwable ignored) {
                            // Optional dependencies may be absent at test time; such classes
                            // cannot host persisted state reachable from a loadable root.
                        }
                    });
        }
        return classes;
    }

    private Set<Class<?>> collectRegistered(List<Class<?>> projectClasses) {
        Set<Class<?>> registered = new LinkedHashSet<>();
        for (Class<?> c : projectClasses) {
            RegisterForReflection annotation = c.getAnnotation(RegisterForReflection.class);
            if (annotation == null) {
                continue;
            }
            registered.add(c);
            for (Class<?> target : annotation.targets()) {
                registered.add(target);
            }
        }
        return registered;
    }

    private Set<Class<?>> findPersistenceRoots(List<Class<?>> projectClasses) {
        Set<Class<?>> roots = new LinkedHashSet<>();
        for (Class<?> c : projectClasses) {
            if (!TypeReference.class.isAssignableFrom(c) || c == TypeReference.class) {
                continue;
            }
            Class<?> enclosing = c.getEnclosingClass();
            if (enclosing == null || !ownsStorage(enclosing)) {
                continue;
            }
            Type captured = capturedType(c);
            if (captured instanceof ParameterizedType map
                    && map.getRawType() == Map.class
                    && map.getActualTypeArguments()[0] == String.class) {
                collectProjectTypes(map.getActualTypeArguments()[1], roots);
            }
        }
        return roots;
    }

    private static boolean ownsStorage(Class<?> enclosing) {
        for (Class<?> c = enclosing; c != null && c.getName().startsWith(BASE_PACKAGE); c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (isStorage(f.getType())) {
                    return true;
                }
            }
            for (Constructor<?> constructor : c.getDeclaredConstructors()) {
                for (Class<?> param : constructor.getParameterTypes()) {
                    if (param == StorageFactory.class) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isStorage(Class<?> type) {
        return StorageBackend.class.isAssignableFrom(type) || type == StorageBackedMap.class
                || type == StorageFactory.class;
    }

    private static Type capturedType(Class<?> typeReferenceSubclass) {
        Type superType = typeReferenceSubclass.getGenericSuperclass();
        if (superType instanceof ParameterizedType p && p.getRawType() == TypeReference.class) {
            return p.getActualTypeArguments()[0];
        }
        return null;
    }

    private Set<Class<?>> walkReachable(Set<Class<?>> roots) {
        Set<Class<?>> visited = new LinkedHashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Class<?> c = queue.pop();
            if (!visited.add(c) || c.isEnum()) {
                continue;
            }
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())
                        || Modifier.isTransient(f.getModifiers())
                        || f.isAnnotationPresent(JsonIgnore.class)) {
                    continue;
                }
                Set<Class<?>> fieldTypes = new LinkedHashSet<>();
                collectProjectTypes(f.getGenericType(), fieldTypes);
                queue.addAll(fieldTypes);
            }
            JsonSubTypes subtypes = c.getAnnotation(JsonSubTypes.class);
            if (subtypes != null) {
                Stream.of(subtypes.value()).map(JsonSubTypes.Type::value).forEach(queue::add);
            }
            Class<?> superclass = c.getSuperclass();
            if (superclass != null && superclass.getName().startsWith(BASE_PACKAGE)) {
                queue.add(superclass);
            }
        }
        return visited;
    }

    private static void collectProjectTypes(Type type, Set<Class<?>> out) {
        if (type instanceof Class<?> c) {
            if (c.isArray()) {
                collectProjectTypes(c.getComponentType(), out);
            } else if (c.getName().startsWith(BASE_PACKAGE)) {
                out.add(c);
            }
        } else if (type instanceof ParameterizedType p) {
            collectProjectTypes(p.getRawType(), out);
            for (Type arg : p.getActualTypeArguments()) {
                collectProjectTypes(arg, out);
            }
        } else if (type instanceof GenericArrayType g) {
            collectProjectTypes(g.getGenericComponentType(), out);
        } else if (type instanceof WildcardType w) {
            for (Type bound : w.getUpperBounds()) {
                collectProjectTypes(bound, out);
            }
        }
    }
}
