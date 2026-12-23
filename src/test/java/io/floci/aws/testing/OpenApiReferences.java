package io.floci.aws.testing;

import org.junit.jupiter.params.provider.Arguments;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * OpenAPI and Swagger documents for the tests of what an API Gateway import does with a {@code $ref}: the same
 * reference in each syntax, version and depth an importer reads, the places such a reference can name, and a Swagger
 * document whose references all stay inside it.
 */
public final class OpenApiReferences {

    /** The title of every document built here, unless the caller names another. */
    public static final String TITLE = "external-reference";

    /** What a Swagger 2.0 document that refers only to itself declares: a definition and a query parameter. */
    public static final String LOCAL_REFERENCES = """
            {"swagger":"2.0","info":{"title":"local-references","version":"1"},
             "parameters":{"limit":{"name":"limit","in":"query","type":"integer","required":false}},
             "definitions":{"Item":{"type":"object","properties":{"id":{"type":"string"}}}},
             "paths":{"/items":{"get":{
               "parameters":[{"$ref":"#/parameters/limit"}],
               "responses":{"200":{"description":"ok","schema":{"$ref":"#/definitions/Item"}}}}}}}
            """;

    private OpenApiReferences() {
    }

    /** A document with one {@code $ref}, at the place and in the syntax its name says. */
    public enum Shape {
        SWAGGER2_JSON("""
                {"swagger":"2.0","info":{"title":"%1$s","version":"1"},
                 "paths":{"/items":{"get":{
                   "responses":{"200":{"description":"ok","schema":{"$ref":"%2$s"}}}}}}}
                """),
        SWAGGER2_YAML("""
                swagger: "2.0"
                info:
                  title: "%1$s"
                  version: "1"
                paths:
                  /items:
                    get:
                      responses:
                        "200":
                          description: ok
                          schema:
                            $ref: "%2$s"
                """),
        SWAGGER2_NESTED_DEFINITION("""
                {"swagger":"2.0","info":{"title":"%1$s","version":"1"},
                 "definitions":{"Item":{"type":"object","properties":{
                   "parts":{"type":"array","items":{"allOf":[{"$ref":"%2$s"}]}}}}},
                 "paths":{"/items":{"get":{"responses":{"200":{"description":"ok"}}}}}}
                """),
        SWAGGER2_PARAMETER("""
                {"swagger":"2.0","info":{"title":"%1$s","version":"1"},
                 "paths":{"/items":{"get":{
                   "parameters":[{"$ref":"%2$s"}],
                   "responses":{"200":{"description":"ok"}}}}}}
                """),
        OPENAPI3_JSON("""
                {"openapi":"3.0.1","info":{"title":"%1$s","version":"1"},
                 "paths":{"/items":{"get":{"responses":{"200":{"description":"ok"}}}}},
                 "components":{"schemas":{"Item":{"type":"object","properties":{"part":{"$ref":"%2$s"}}}}}}
                """),
        OPENAPI3_YAML("""
                openapi: "3.0.1"
                info:
                  title: "%1$s"
                  version: "1"
                paths:
                  /items:
                    get:
                      responses:
                        "200":
                          description: ok
                components:
                  schemas:
                    Item:
                      type: object
                      properties:
                        part:
                          $ref: "%2$s"
                """);

        private final String template;

        Shape(String template) {
            this.template = template;
        }

        public String document(String title, String reference) {
            return template.formatted(title, reference);
        }
    }

    /** What a reference outside the document names. */
    public enum Target {
        LOOPBACK_URL,
        ABSOLUTE_FILE,
        RELATIVE_FILE
    }

    /** Every {@link Shape} with every {@link Target}. */
    public static Stream<Arguments> externalReferences() {
        return Arrays.stream(Shape.values())
                .flatMap(shape -> Arrays.stream(Target.values()).map(target -> Arguments.of(shape, target)));
    }

    /**
     * The text of a reference to {@code target}: the probe's URL, the path of a schema file written under
     * {@code directory}, or a file name that is not there.
     */
    public static String reference(Target target, ExternalReferenceProbe probe, Path directory) throws IOException {
        return switch (target) {
            case LOOPBACK_URL -> probe.url();
            case ABSOLUTE_FILE -> Files.writeString(directory.resolve("schema.json"), "{\"type\":\"string\"}")
                    .toAbsolutePath().toString();
            case RELATIVE_FILE -> "definitions.json#/Item";
        };
    }
}
