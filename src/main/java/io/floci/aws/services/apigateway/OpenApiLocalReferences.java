package io.floci.aws.services.apigateway;

import com.fasterxml.jackson.databind.JsonNode;
import io.floci.aws.core.common.AwsException;
import io.swagger.v3.parser.util.DeserializationUtils;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Supplier;

/**
 * Refuses an OpenAPI or Swagger document whose {@code $ref} names anything but a place in the document itself. API
 * Gateway documents that a {@code $ref} cannot reference another file, and the parser would otherwise fetch what a
 * Swagger 2.0 document names, a URL or a file on this host, so both OpenAPI imports run this before they parse.
 */
public final class OpenApiLocalReferences {

    /** The sentence the API Gateway documentation gives for the limit. */
    private static final String MESSAGE = "$ref cannot be used to reference other files.";

    private static final String REF = "$ref";

    private OpenApiLocalReferences() {
    }

    /**
     * Throws a {@code BadRequestException} when a {@code $ref} of the JSON or YAML {@code document}, at any depth,
     * holds a scalar that is not text starting with {@code #}: a YAML scalar of another type, such as a binary one, is
     * read as a reference as well. An object under that name is not a reference. A document the parser cannot read is
     * left to the parser's own error.
     */
    public static void require(String document) {
        // Two readers parse a document, the 2.0 one that resolves what a reference names and the 3.x one the parser
        // tries first. Each reads the text its own way, so each tree is checked.
        if (namesOtherFile(read(() -> swagger2Tree(document))) || namesOtherFile(read(() -> swagger3Tree(document)))) {
            throw new AwsException("BadRequestException", MESSAGE, 400);
        }
    }

    private static JsonNode swagger2Tree(String document) {
        // Qualified because the 3.x reader has the same simple name.
        return io.swagger.parser.util.DeserializationUtils.deserializeIntoTree(document, null);
    }

    private static JsonNode swagger3Tree(String document) {
        return DeserializationUtils.deserializeIntoTree(document, null);
    }

    private static JsonNode read(Supplier<JsonNode> reader) {
        try {
            return reader.get();
        } catch (RuntimeException expected) {
            // A reader that cannot read the document cannot resolve its references either, and the parser
            // answers an unreadable document with its own error.
            return null;
        }
    }

    /** Walks without recursion, so that the depth of the document does not matter. */
    private static boolean namesOtherFile(JsonNode root) {
        Deque<JsonNode> pending = new ArrayDeque<>();
        if (root != null) {
            pending.push(root);
        }
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            JsonNode ref = node.get(REF);
            if (ref != null && ref.isValueNode() && !(ref.isTextual() && ref.textValue().startsWith("#"))) {
                return true;
            }
            for (JsonNode child : node) {
                pending.push(child);
            }
        }
        return false;
    }
}
