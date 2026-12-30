package io.floci.aws.core.common;

import io.floci.core.json.CoreJackson;
import io.quarkus.jackson.JsonFactoryBuilderCustomizer;
import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import io.quarkus.runtime.ImageMode;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.ConfigProvider;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.databind.AnnotationIntrospector;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.AccessorNamingStrategy;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.DefaultAccessorNamingStrategy;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.cbor.CBORFactory;
import tools.jackson.dataformat.cbor.CBORMapper;
import tools.jackson.dataformat.cbor.CBORReadFeature;
import tools.jackson.dataformat.cbor.CBORWriteFeature;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Every Jackson mapper Floci uses, and the customizers for the one Quarkus manages.
 *
 * <p>Jackson 3 changed many defaults (property order, enum names through {@code toString()}, failing on
 * trailing tokens and on null primitives, ISO dates, escaped forward slashes, raw surrogate pairs in UTF-8,
 * a nesting limit of 500). Floci reproduces AWS wire contracts and keeps stores that were written and tested
 * against the Jackson 2 behaviour, so every mapper starts from Jackson's own {@code configureForJackson2()}
 * settings plus the Jackson 2 defaults those leave out, and differs from them only where the call site says so.
 */
public final class JacksonConfig {

    // Jackson 2's longest string; Jackson 3 raised the default to 100 MB.
    private static final int JACKSON2_MAX_STRING_LENGTH = 20_000_000;

    /**
     * Jackson 2 defaults without a string limit, for a check that reads a request's body before its operation does:
     * it reads every body the operation can, whatever {@code floci.jackson.max-string-length} is. The size of a
     * request bounds it. The setting is not read here, since a static mapper is built while the native image is.
     */
    public static final JsonMapper LARGE_PAYLOAD_MAPPER = jackson2(JsonMapper.builder(
            JsonFactory.builderWithJackson2Defaults()
                    .streamReadConstraints(jackson2ReadConstraints().maxStringLength(Integer.MAX_VALUE).build())
                    .streamWriteConstraints(jackson2WriteConstraints())
                    .build())).build();

    private JacksonConfig() {
    }

    /** A JSON mapper builder with Jackson 2 defaults, including Jackson 2's nesting limit. */
    public static JsonMapper.Builder jsonMapperBuilder() {
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
                .streamReadConstraints(jackson2ReadConstraints().build())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return jackson2(JsonMapper.builder(factory));
    }

    /** A JSON mapper with Jackson 2 defaults. */
    public static JsonMapper jsonMapper() {
        return jsonMapperBuilder().build();
    }

    /**
     * Jackson 2 defaults with {@code java.time} values as ISO-8601 strings: what {@code JavaTimeModule} plus
     * {@code disable(WRITE_DATES_AS_TIMESTAMPS)} gave in Jackson 2.
     */
    public static JsonMapper.Builder isoDateMapperBuilder() {
        return jsonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** See {@link #isoDateMapperBuilder()}. */
    public static JsonMapper isoDateMapper() {
        return isoDateMapperBuilder().build();
    }

    /** A CBOR mapper builder with Jackson 2 defaults, the format's own included. */
    public static CBORMapper.Builder cborMapperBuilder() {
        CBORFactory factory = CBORFactory.builder()
                .configureForJackson2()
                // Jackson 3 turned these on; Jackson 2 read and wrote CBOR without them.
                .disable(CBORReadFeature.DECODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING)
                .disable(CBORReadFeature.READ_SIMPLE_VALUE_AS_EMBEDDED_OBJECT)
                .disable(CBORReadFeature.READ_UNDEFINED_AS_EMBEDDED_OBJECT)
                .disable(CBORWriteFeature.ENCODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING)
                .streamReadConstraints(jackson2ReadConstraints().build())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return jackson2(CBORMapper.builder(factory));
    }

    /** A CBOR mapper with Jackson 2 defaults. */
    public static CBORMapper cborMapper() {
        return cborMapperBuilder().build();
    }

    /** A YAML mapper builder with Jackson 2 defaults, YAML 1.1's scalar types included (see {@link Yaml11Factory}). */
    public static YAMLMapper.Builder yamlMapperBuilder() {
        YAMLFactory factory = Yaml11Factory.yaml11Builder()
                .configureForJackson2()
                .streamReadConstraints(jackson2ReadConstraints().build())
                .streamWriteConstraints(jackson2WriteConstraints())
                .build();
        return jackson2(YAMLMapper.builder(factory));
    }

    /** A YAML mapper with Jackson 2 defaults. */
    public static YAMLMapper yamlMapper() {
        return yamlMapperBuilder().build();
    }

    /**
     * The Quarkus-managed mapper: the Jackson 2 defaults Quarkus has no {@code quarkus.jackson.*} setting for, beyond
     * floci-core's customizers (which run first, and set the nesting limits). The ones Quarkus does have are set in
     * {@code application.yml}, because Quarkus applies its own configuration to them.
     */
    @Singleton
    public static class MapperCustomizer implements JsonMapperBuilderCustomizer {

        @Override
        public void customize(JsonMapper.Builder builder) {
            // Quarkus 3 registered Jackson 2's parameter-names module, so DETECT_PARAMETER_NAMES stays on here;
            // floci-core's customizer, which runs first, turns it off for the other emulators.
            builder.accessorNaming(new Jackson2AccessorNaming())
                    .enable(MapperFeature.DETECT_PARAMETER_NAMES)
                    .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                    .disable(MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX)
                    .disable(MapperFeature.ALLOW_VOID_VALUED_PROPERTIES)
                    .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
                    .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
                    .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .enable(SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY)
                    .disable(DateTimeFeature.ONE_BASED_MONTHS)
                    .enable(DateTimeFeature.WRITE_UTC_AS_OFFSET)
                    .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
        }
    }

    /**
     * The Quarkus-managed mapper's string limit. floci-core's customizer, which runs first, reads it while the mapper
     * is made, and for a native image that is while the image is built.
     *
     * <p>Shared code: the image of every emulator needs this. Remove it when floci-core's customizer does it, see
     * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
     */
    @Singleton
    public static class FactoryCustomizer implements JsonFactoryBuilderCustomizer {

        @Override
        public void customize(JsonFactoryBuilder builder) {
            builder.streamReadConstraints(new RunningReadConstraints(FactoryCustomizer::maxStringLength,
                    () -> ImageMode.current() != ImageMode.NATIVE_BUILD));
        }

        // Looked up for Floci's class loader: any thread may be the first to check a string.
        private static int maxStringLength() {
            return ConfigProvider.getConfig(JacksonConfig.class.getClassLoader())
                    .getOptionalValue("floci.jackson.max-string-length", Integer.class)
                    .orElse(CoreJackson.DEFAULT_MAX_STRING_LENGTH);
        }
    }

    /**
     * Jackson 2's limits, with the string limit the running program is configured with: read when a string is first
     * checked against it, and kept from then on, unless the native image is still being built.
     */
    static final class RunningReadConstraints extends StreamReadConstraints {

        private static final long serialVersionUID = 1L;

        private final transient IntSupplier maxStringLength;
        private final transient BooleanSupplier running;
        private transient volatile StreamReadConstraints configured;

        RunningReadConstraints(IntSupplier maxStringLength, BooleanSupplier running) {
            super(CoreJackson.JACKSON2_MAX_NESTING_DEPTH, DEFAULT_MAX_DOC_LEN, DEFAULT_MAX_TOKEN_COUNT,
                    DEFAULT_MAX_NUM_LEN, JACKSON2_MAX_STRING_LENGTH, DEFAULT_MAX_NAME_LEN);
            this.maxStringLength = maxStringLength;
            this.running = running;
        }

        private StreamReadConstraints configured() {
            StreamReadConstraints limits = configured;
            if (limits == null) {
                limits = super.rebuild().maxStringLength(maxStringLength.getAsInt()).build();
                if (running.getAsBoolean()) {
                    configured = limits;
                }
            }
            return limits;
        }

        @Override
        public Builder rebuild() {
            return configured().rebuild();
        }

        @Override
        public int getMaxStringLength() {
            return configured().getMaxStringLength();
        }

        @Override
        public void validateStringLength(int length) {
            configured().validateStringLength(length);
        }

        @Override
        public void validateStringLengthLong(long length) {
            configured().validateStringLengthLong(length);
        }
    }

    /**
     * {@code configureForJackson2()} and the Jackson 2 defaults it leaves at Jackson 3's: property names from
     * accessors, views include unannotated properties, {@code void} getters are not properties, and ordering a
     * map by incomparable keys fails.
     */
    private static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B jackson2(B builder) {
        return builder.configureForJackson2()
                .accessorNaming(new Jackson2AccessorNaming())
                .enable(MapperFeature.DEFAULT_VIEW_INCLUSION)
                .disable(MapperFeature.ALLOW_VOID_VALUED_PROPERTIES)
                .enable(SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY);
    }

    /**
     * Jackson 2's property names for getters and setters. Jackson 3 follows the JavaBeans rule and keeps a name
     * whose first two letters are capitals as it is ({@code getETag()} is {@code ETag}); Jackson 2 lower-cased
     * the leading capitals ({@code etag}), which is the name Floci's responses and stored records carry.
     */
    public static final class Jackson2AccessorNaming extends DefaultAccessorNamingStrategy.Provider {

        private static final long serialVersionUID = 1L;

        @Override
        public AccessorNamingStrategy forPOJO(MapperConfig<?> config, AnnotatedClass targetClass) {
            return new Naming(config, targetClass, _setterPrefix, _getterPrefix, _isGetterPrefix, _baseNameValidator);
        }

        @Override
        public AccessorNamingStrategy forBuilder(MapperConfig<?> config, AnnotatedClass builderClass,
                                                 BeanDescription valueTypeDesc) {
            // As DefaultAccessorNamingStrategy.Provider picks the builder's mutator prefix.
            AnnotationIntrospector introspector = config.getAnnotationIntrospector();
            String mutatorPrefix = valueTypeDesc == null
                    ? null : introspector.findBuilderPrefix(config, valueTypeDesc.getClassInfo());
            if (mutatorPrefix == null) {
                JsonPOJOBuilder.Value builderConfig = introspector.findPOJOBuilderConfig(config, builderClass);
                mutatorPrefix = builderConfig != null ? builderConfig.withPrefix : _withPrefix;
            }
            return new Naming(config, builderClass, mutatorPrefix, _getterPrefix, _isGetterPrefix,
                    _baseNameValidator);
        }

        @Override
        public AccessorNamingStrategy forRecord(MapperConfig<?> config, AnnotatedClass recordClass) {
            if (config.isEnabled(MapperFeature.INFER_RECORD_GETTERS_FROM_COMPONENTS_ONLY)) {
                return super.forRecord(config, recordClass);
            }
            return new DefaultAccessorNamingStrategy.RecordNaming(config, recordClass) {
                @Override
                protected String stdManglePropertyName(String basename, int offset) {
                    return jackson2Name(basename, offset, _baseNameValidator);
                }
            };
        }

        private static final class Naming extends DefaultAccessorNamingStrategy {

            Naming(MapperConfig<?> config, AnnotatedClass forClass, String mutatorPrefix, String getterPrefix,
                   String isGetterPrefix, BaseNameValidator baseNameValidator) {
                super(config, forClass, mutatorPrefix, getterPrefix, isGetterPrefix, baseNameValidator);
            }

            @Override
            protected String stdManglePropertyName(String basename, int offset) {
                return jackson2Name(basename, offset, _baseNameValidator);
            }
        }

        /** Jackson 2's {@code legacyManglePropertyName}: every leading capital is lower-cased. */
        static String jackson2Name(String basename, int offset, DefaultAccessorNamingStrategy.BaseNameValidator validator) {
            int end = basename.length();
            if (end == offset) {
                return null;
            }
            char first = basename.charAt(offset);
            if (validator != null && !validator.accept(first, basename, offset)) {
                return null;
            }
            if (first == Character.toLowerCase(first)) {
                return basename.substring(offset);
            }
            StringBuilder name = new StringBuilder(end - offset);
            for (int i = offset; i < end; i++) {
                char c = basename.charAt(i);
                char lower = Character.toLowerCase(c);
                if (c == lower) {
                    name.append(basename, i, end);
                    break;
                }
                name.append(lower);
            }
            return name.toString();
        }
    }

    // Jackson 2's read and write nesting limit, which floci-core sets on the Quarkus-managed mapper too. Jackson 3
    // lowered both defaults to 500, and its builderWithJackson2Defaults() / configureForJackson2() leave them at 500.
    private static StreamReadConstraints.Builder jackson2ReadConstraints() {
        return StreamReadConstraints.builder()
                .maxNestingDepth(CoreJackson.JACKSON2_MAX_NESTING_DEPTH)
                .maxStringLength(JACKSON2_MAX_STRING_LENGTH);
    }

    private static StreamWriteConstraints jackson2WriteConstraints() {
        return StreamWriteConstraints.builder().maxNestingDepth(CoreJackson.JACKSON2_MAX_NESTING_DEPTH).build();
    }
}
