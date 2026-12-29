package io.floci.aws.services.cloudformation;

import org.jboss.logging.Logger;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Construct;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.resolver.Resolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Parses CloudFormation YAML templates, properly converting shorthand intrinsic
 * function tags (!Ref, !Sub, !GetAtt, !If, !Join, !Select, etc.) to their
 * long-form map equivalents ({"Ref": ...}, {"Fn::Sub": ...}, etc.).
 */
public class CloudFormationYamlParser {

    private static final Logger LOG = Logger.getLogger(CloudFormationYamlParser.class);

    private final ObjectMapper objectMapper;

    public CloudFormationYamlParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public JsonNode parse(String yamlContent) {
        LoaderOptions opts = new LoaderOptions();
        opts.setMaxAliasesForCollections(200);
        Yaml yaml = new Yaml(new CfnConstructor(opts));
        Object data = yaml.load(yamlContent);
        return objectMapper.convertValue(data, JsonNode.class);
    }

    /**
     * The number or the boolean that a template holds where it has {@code text} without quotes: 1.3 for 1.30, true for
     * yes, 83 for 0123. Empty where it holds the text.
     */
    static Optional<String> unquoted(String text) {
        try {
            return new CfnConstructor(new LoaderOptions()).unquoted(text).map(String::valueOf);
        } catch (NumberFormatException e) {
            // Without the message, which has the text: it can be the value of a NoEcho parameter.
            LOG.debug("A value is no number, although it is written as one");
            return Optional.empty();
        }
    }

    /**
     * SnakeYAML constructor that maps CloudFormation YAML shorthand tags to
     * their long-form intrinsic function maps.
     */
    private static class CfnConstructor extends SafeConstructor {

        private static final Set<Tag> VALUE_TAGS = Set.of(Tag.INT, Tag.FLOAT, Tag.BOOL);

        CfnConstructor(LoaderOptions opts) {
            super(opts);
            // Register all CloudFormation shorthand tags
            register("!Ref",        n -> scalarMap("Ref", scalar(n)));
            register("!Sub",        n -> fnMap("Fn::Sub", n));
            register("!GetAtt", this::fnGetAtt);
            register("!If",         n -> fnMap("Fn::If", n));
            register("!Join",       n -> fnMap("Fn::Join", n));
            register("!Select",     n -> fnMap("Fn::Select", n));
            register("!Base64",     n -> fnMap("Fn::Base64", n));
            register("!FindInMap",  n -> fnMap("Fn::FindInMap", n));
            register("!Split",      n -> fnMap("Fn::Split", n));
            register("!Cidr",       n -> fnMap("Fn::Cidr", n));
            register("!GetAZs",     n -> fnMap("Fn::GetAZs", n));
            register("!ImportValue",n -> fnMap("Fn::ImportValue", n));
            register("!GetStackOutput", n -> fnMap("Fn::GetStackOutput", n));
            register("!Condition",  n -> scalarMap("Condition", scalar(n)));
            register("!And",        n -> fnMap("Fn::And", n));
            register("!Or",         n -> fnMap("Fn::Or", n));
            register("!Not",        n -> fnMap("Fn::Not", n));
            register("!Equals",     n -> fnMap("Fn::Equals", n));
            register("!Contains",   n -> fnMap("Fn::Contains", n));
            register("!Length",     n -> fnMap("Fn::Length", n));
            register("!ToJsonString", n -> fnMap("Fn::ToJsonString", n));
            register("!Transform",  n -> fnMap("Fn::Transform", n));
            // CloudFormation has no date type: an unquoted 2010-09-09 or 2012-10-17 is the text.
            yamlConstructors.put(Tag.TIMESTAMP, yamlConstructors.get(Tag.STR));
        }

        private Optional<Object> unquoted(String text) {
            Tag tag = new Resolver().resolve(NodeId.scalar, text, true);
            return VALUE_TAGS.contains(tag) ? Optional.of(constructObject(
                    new ScalarNode(tag, text, null, null, DumperOptions.ScalarStyle.PLAIN))) : Optional.empty();
        }

        private void register(String tag, NodeConverter converter) {
            yamlConstructors.put(new Tag(tag), new Construct() {
                @Override
                public Object construct(Node node) {
                    return converter.convert(node);
                }
                @Override
                public void construct2ndStep(Node node, Object data) {}
            });
        }

        private String scalar(Node n) {
            return (n instanceof ScalarNode s) ? s.getValue() : n.toString();
        }

        private Map<String, Object> scalarMap(String key, String value) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put(key, value);
            return map;
        }

        private Object fnMap(String fnName, Node n) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put(fnName, construct(n));
            return map;
        }

        private Object fnGetAtt(Node n) {
            if (n instanceof SequenceNode) {
                return fnMap("Fn::GetAtt", n);
            }
            return scalarMap("Fn::GetAtt", scalar(n));
        }

        private Object construct(Node n) {
            if (n instanceof ScalarNode s) {
                return constructScalar(s);
            } else if (n instanceof SequenceNode seq) {
                return constructSequence(seq);
            } else if (n instanceof MappingNode m) {
                return constructMapping(m);
            }
            return constructObject(n);
        }

        @FunctionalInterface
        private interface NodeConverter {
            Object convert(Node node);
        }
    }
}
