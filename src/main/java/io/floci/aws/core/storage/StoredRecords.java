package io.floci.aws.core.storage;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.core.storage.StorageJson;
import org.jboss.logging.Logger;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.DeserializationProblemHandler;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;

import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads the records of a store past the members that their classes do not have. Going back to an earlier image starts it
 * on the files of a later one, and a store that cannot be read keeps Floci from starting. The log names each such
 * member once, and the record loses it when it is written again.
 *
 * <p>A member whose loss would let something through, delete data or restore wrong data has a name that begins with
 * {@link #MUST_BE_KNOWN}, and is not written where it says nothing. A version whose class does not have it then does
 * not open the store. That holds for a class with {@code @JsonIgnoreProperties(ignoreUnknown = true)} too, whose
 * other unknown members are left out without a word.
 */
public final class StoredRecords {

    /** For {@code @JsonProperty} of a stored member that no version may read past. */
    public static final String MUST_BE_KNOWN = "must-";

    private static final Logger LOG = Logger.getLogger(StoredRecords.class);
    private static final ReportingIntrospector INTROSPECTOR = new ReportingIntrospector();
    private static final ObjectMapper JSON = reporting(StorageJson.mapper());
    private static final ObjectMapper CBOR = reporting(StorageJson.cborMapper());

    private StoredRecords() {
    }

    /** A reader of one record that a store holds as JSON; {@code store} is its name in the log. */
    public static ObjectReader json(String store, Type type) {
        return reader(JSON, store, type);
    }

    static ObjectReader json(Path file, Type type) {
        return reader(JSON, file.toString(), type);
    }

    static ObjectReader cbor(Path journal, Type type) {
        return reader(CBOR, journal.toString(), type);
    }

    private static ObjectReader reader(ObjectMapper mapper, String store, Type type) {
        return mapper.readerFor(mapper.constructType(type)).withHandler(new UnknownMembers(store));
    }

    private static ObjectMapper reporting(ObjectMapper mapper) {
        return mapper.rebuild().annotationIntrospector(INTROSPECTOR).build();
    }

    /** Has the members a class ignores by its annotation reported like any other's, so that none is missed. */
    private static final class ReportingIntrospector extends JacksonAnnotationIntrospector {

        private static final long serialVersionUID = 1L;

        @Override
        public JsonIgnoreProperties.Value findPropertyIgnoralByName(MapperConfig<?> config, Annotated annotated) {
            return super.findPropertyIgnoralByName(config, annotated).withoutIgnoreUnknown();
        }

        boolean ignoresUnknown(DeserializationContext context, Class<?> type) {
            return super.findPropertyIgnoralByName(context.getConfig(), context.introspectClassAnnotations(type))
                    .getIgnoreUnknown();
        }
    }

    private static final class UnknownMembers extends DeserializationProblemHandler {

        private record Member(Class<?> type, String name) {
        }

        private final String store;
        private final Set<Member> met = ConcurrentHashMap.newKeySet();

        UnknownMembers(String store) {
            this.store = store;
        }

        @Override
        public boolean handleUnknownProperty(DeserializationContext context, JsonParser parser,
                                             ValueDeserializer<?> deserializer, Object beanOrClass, String name) {
            if (name.startsWith(MUST_BE_KNOWN)) {
                return false;
            }
            Class<?> type = beanOrClass instanceof Class<?> known ? known : beanOrClass.getClass();
            if (met.add(new Member(type, name)) && !INTROSPECTOR.ignoresUnknown(context, type)) {
                LOG.warnv("{0} holds the member {1} of {2}, which this version of Floci does not know. It is left out, "
                        + "and is lost when its record is written again", store, name, type.getName());
            }
            parser.skipChildren();
            return true;
        }
    }
}
