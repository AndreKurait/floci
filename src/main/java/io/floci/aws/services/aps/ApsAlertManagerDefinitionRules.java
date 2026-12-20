package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an AMP alert manager definition must be before Floci rewrites it for Cortex
 * ({@link ApsAlertManagerDefinitionFile#forCortex}): a file Cortex reads exactly as it is read here, whose receivers
 * can only publish to Amazon SNS, at the address and with the credentials the rewrite gives them.
 *
 * <p>The rewrite checks the receivers it finds and passes on, unchanged, a file it cannot read. YAML gives a file
 * several ways to be read otherwise by Cortex's parser than by this one, each of which had Cortex run receivers
 * that were neither checked nor rewritten: a member given twice, of which one parser takes the first and another the
 * last; a merge key, which brings members in from elsewhere; a tagged node, such as a {@code !!binary} scalar holding
 * the configuration; more aliases than this parser composes. And Alertmanager lets a configuration send a receiver's
 * requests elsewhere than its address, through a proxy or other HTTP settings. So a definition is refused unless:
 * <ul>
 *   <li>it and its {@code alertmanager_config} are each one YAML mapping this parser composes;</li>
 *   <li>no node of either carries a tag, no key is anything but text, none is the merge key, and no mapping gives a
 *       member twice;</li>
 *   <li>the definition has no member but {@code alertmanager_config} and {@code template_files}, whose members are
 *       named as files are, without a path;</li>
 *   <li>the configuration has no member but {@code global}, {@code route}, {@code receivers}, {@code inhibit_rules},
 *       {@code mute_time_intervals}, {@code time_intervals} and {@code templates};</li>
 *   <li>{@code templates} names members of {@code template_files} and nothing else, as the sample in the AMP user
 *       guide does ({@code templates: - 'default_template'}), so no path or pattern of Cortex's own files;</li>
 *   <li>{@code receivers} is a list of mappings, each with a {@code name} and {@code sns_configs} alone;</li>
 *   <li>no member anywhere names an integration's configurations but {@code sns_configs}, each of which has no
 *       member but its topic, target or phone number, {@code subject}, {@code message}, {@code attributes},
 *       {@code send_resolved} and a {@code sigv4} with its {@code region} alone;</li>
 *   <li>{@code global} sets nothing but {@code resolve_timeout};</li>
 *   <li>no member of the configuration, at any depth, is a transport setting: {@code http_config}, a proxy's,
 *       {@code tls_config}, {@code oauth2}.</li>
 * </ul>
 */
final class ApsAlertManagerDefinitionRules {

    private static final String CONFIG = "alertmanager_config";
    private static final String TEMPLATE_FILES = "template_files";
    private static final Set<String> DEFINITION_MEMBERS = Set.of(CONFIG, TEMPLATE_FILES);
    private static final Set<String> CONFIG_MEMBERS = Set.of("global", "route", "receivers", "inhibit_rules",
            "mute_time_intervals", "time_intervals", "templates");
    /** A template's name as a file's, with no path, parent or pattern in it. */
    private static final Pattern TEMPLATE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");
    private static final Set<String> GLOBAL_MEMBERS = Set.of("resolve_timeout");
    private static final Set<String> RECEIVER_MEMBERS = Set.of("name", "sns_configs");
    private static final Set<String> SNS_MEMBERS = Set.of("topic_arn", "target_arn", "phone_number", "subject",
            "message", "attributes", "send_resolved", "sigv4");
    /** Settings that would carry a notification through another route, refused wherever they are. */
    private static final Set<String> TRANSPORT_MEMBERS = Set.of("http_config", "proxy_url", "proxy_from_environment",
            "proxy_connect_header", "no_proxy", "tls_config", "oauth2");
    private static final Set<String> SIGV4_MEMBERS = Set.of("region");
    /** How Alertmanager names the member of a receiver that lists an integration's configurations. */
    private static final String INTEGRATIONS_SUFFIX = "_configs";
    private static final String SNS = "sns_configs";
    private static final String MERGE = "<<";

    private ApsAlertManagerDefinitionRules() {
    }

    /**
     * Refuses a definition that is not as the class describes.
     *
     * @throws AwsException {@code ValidationException}
     */
    static void require(byte[] file) {
        alertmanagerConfig(file);
    }

    /**
     * Whether the definition is as the class describes and no receiver of it notifies: it names no integration's
     * configurations at all. False for one {@link #require} refuses.
     */
    static boolean notifiesNothing(byte[] file) {
        try {
            return !namesSns(alertmanagerConfig(file), Collections.newSetFromMap(new IdentityHashMap<>()));
        } catch (AwsException ignored) {
            // Refused: nothing says what it would notify.
            return false;
        }
    }

    /** The definition's {@code alertmanager_config} as the mapping it holds, the whole definition checked. */
    private static MappingNode alertmanagerConfig(byte[] file) {
        Node root;
        try {
            root = CortexYaml.compose(file);
        } catch (IllegalArgumentException ignored) {
            throw invalid("The alert manager definition is not YAML that can be read.");
        }
        if (!(root instanceof MappingNode definition)) {
            throw invalid("The alert manager definition is not a YAML mapping.");
        }
        requireRead(definition, "the alert manager definition", Collections.newSetFromMap(new IdentityHashMap<>()));
        requireMembers(definition, DEFINITION_MEMBERS, "The alert manager definition");
        if (!(CortexYaml.member(definition, CONFIG) instanceof ScalarNode text)) {
            throw invalid("The alert manager definition gives no " + CONFIG + " written as text.");
        }
        Node parsed;
        try {
            parsed = CortexYaml.compose(text.getValue());
        } catch (IllegalArgumentException ignored) {
            throw invalid("The " + CONFIG + " is not YAML that can be read.");
        }
        if (!(parsed instanceof MappingNode alertmanager)) {
            throw invalid("The " + CONFIG + " is not a YAML mapping.");
        }
        requireRead(alertmanager, CONFIG, Collections.newSetFromMap(new IdentityHashMap<>()));
        requireNoTransport(alertmanager, Collections.newSetFromMap(new IdentityHashMap<>()));
        requireMembers(alertmanager, CONFIG_MEMBERS, "The " + CONFIG);
        Node global = CortexYaml.member(alertmanager, "global");
        if (global instanceof MappingNode settings) {
            requireMembers(settings, GLOBAL_MEMBERS, "global in " + CONFIG);
        } else if (!CortexYaml.isNull(global)) {
            throw invalid("global in " + CONFIG + " is not a mapping.");
        }
        requireTemplates(CortexYaml.member(alertmanager, "templates"), templateNames(definition));
        // Another integration is refused as AMP words it, before a receiver's other members are looked at.
        requireSnsAlone(alertmanager, Collections.newSetFromMap(new IdentityHashMap<>()));
        Node receivers = CortexYaml.member(alertmanager, "receivers");
        if (receivers instanceof SequenceNode listed) {
            for (Node receiver : listed.getValue()) {
                if (!(receiver instanceof MappingNode members)) {
                    throw invalid("A receiver in " + CONFIG + " is not a mapping.");
                }
                requireMembers(members, RECEIVER_MEMBERS, "A receiver in " + CONFIG);
            }
        } else if (!CortexYaml.isNull(receivers)) {
            throw invalid("receivers in " + CONFIG + " is not a list.");
        }
        return alertmanager;
    }

    /** The names of the definition's template files, each a file's name and its content text. */
    private static Set<String> templateNames(MappingNode definition) {
        Node files = CortexYaml.member(definition, TEMPLATE_FILES);
        Set<String> names = new HashSet<>();
        if (files instanceof MappingNode templates) {
            for (NodeTuple entry : templates.getValue()) {
                String name = ((ScalarNode) entry.getKeyNode()).getValue();
                if (!TEMPLATE_NAME.matcher(name).matches() || name.contains("..")) {
                    throw invalid("The template name " + name + " in " + TEMPLATE_FILES + " is not a file's name.");
                }
                if (!(entry.getValueNode() instanceof ScalarNode)) {
                    throw invalid("The template " + name + " in " + TEMPLATE_FILES + " is not text.");
                }
                names.add(name);
            }
        } else if (!CortexYaml.isNull(files)) {
            throw invalid(TEMPLATE_FILES + " is not a mapping.");
        }
        return names;
    }

    /** Refuses a {@code templates} member that names anything but the definition's own template files. */
    private static void requireTemplates(Node templates, Set<String> names) {
        if (CortexYaml.isNull(templates)) {
            return;
        }
        if (!(templates instanceof SequenceNode listed)) {
            throw invalid("templates in " + CONFIG + " is not a list.");
        }
        for (Node template : listed.getValue()) {
            if (!(template instanceof ScalarNode name) || !names.contains(name.getValue())) {
                throw invalid("templates in " + CONFIG + " names a template that is not in " + TEMPLATE_FILES + ".");
            }
        }
    }

    /**
     * Refuses what another parser may read otherwise in the node or anything below it: a tagged node, a key that is
     * not text, the merge key, a member a mapping gives twice. Each node is read once, so an anchor many aliases name
     * is.
     */
    private static void requireRead(Node node, String where, Set<Node> seen) {
        if (!seen.add(node)) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            requireUntagged(mapping, Tag.MAP, where);
            Set<String> keys = new HashSet<>();
            for (NodeTuple entry : mapping.getValue()) {
                if (!(entry.getKeyNode() instanceof ScalarNode key)) {
                    throw invalid("A key in " + where + " is not text.");
                }
                requireUntagged(key, Tag.STR, where);
                if (MERGE.equals(key.getValue())) {
                    throw invalid("The merge key " + MERGE + " is not supported in " + where + ".");
                }
                if (!keys.add(key.getValue())) {
                    throw invalid(key.getValue() + " is set twice in one mapping of " + where + ".");
                }
                requireRead(entry.getValueNode(), where, seen);
            }
        } else if (node instanceof SequenceNode sequence) {
            requireUntagged(sequence, Tag.SEQ, where);
            for (Node element : sequence.getValue()) {
                requireRead(element, where, seen);
            }
        } else {
            requireUntagged(node, Tag.STR, where);
        }
    }

    /** Refuses a transport setting as a member of any mapping of the node or below it. */
    private static void requireNoTransport(Node node, Set<Node> seen) {
        if (!seen.add(node)) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                String key = ((ScalarNode) entry.getKeyNode()).getValue();
                if (TRANSPORT_MEMBERS.contains(key)) {
                    throw invalid("The " + CONFIG + " sets " + key + ", which is not supported: notifications go to"
                            + " Amazon SNS only.");
                }
                requireNoTransport(entry.getValueNode(), seen);
            }
        } else if (node instanceof SequenceNode sequence) {
            for (Node element : sequence.getValue()) {
                requireNoTransport(element, seen);
            }
        }
    }

    private static void requireUntagged(Node node, Tag plain, String where) {
        if (!plain.equals(node.getTag())) {
            throw invalid("The tag " + node.getTag().getValue() + " is not supported in " + where + ".");
        }
    }

    private static void requireMembers(MappingNode mapping, Set<String> allowed, String what) {
        for (NodeTuple entry : mapping.getValue()) {
            String key = ((ScalarNode) entry.getKeyNode()).getValue();
            if (!allowed.contains(key)) {
                throw invalid(what + " sets " + key + ", which is not supported.");
            }
        }
    }

    /**
     * Refuses a member naming an integration's configurations other than Amazon SNS's anywhere in the node, and an
     * SNS configuration with a member AMP does not document for it.
     */
    private static void requireSnsAlone(Node node, Set<Node> seen) {
        if (!seen.add(node)) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                String key = ((ScalarNode) entry.getKeyNode()).getValue();
                if (SNS.equals(key)) {
                    requireSnsConfigs(entry.getValueNode());
                } else if (key.endsWith(INTEGRATIONS_SUFFIX)) {
                    throw invalid("The " + CONFIG + " sets " + key + "; the only receiver supported is Amazon SNS, in "
                            + SNS + ".");
                }
                requireSnsAlone(entry.getValueNode(), seen);
            }
        } else if (node instanceof SequenceNode sequence) {
            for (Node element : sequence.getValue()) {
                requireSnsAlone(element, seen);
            }
        }
    }

    private static void requireSnsConfigs(Node configs) {
        if (!(configs instanceof SequenceNode topics)) {
            throw invalid(SNS + " is not a list.");
        }
        for (Node topic : topics.getValue()) {
            if (!(topic instanceof MappingNode sns)) {
                throw invalid("An entry of " + SNS + " is not a mapping.");
            }
            requireMembers(sns, SNS_MEMBERS, "An entry of " + SNS);
            Node sigv4 = CortexYaml.member(sns, "sigv4");
            if (sigv4 instanceof MappingNode signing) {
                requireMembers(signing, SIGV4_MEMBERS, "sigv4 in " + SNS);
            } else if (sigv4 != null) {
                throw invalid("sigv4 in " + SNS + " is not a mapping.");
            }
        }
    }

    /** Whether the node, or anything below it, has a member naming Amazon SNS configurations. */
    private static boolean namesSns(Node node, Set<Node> seen) {
        if (!seen.add(node)) {
            return false;
        }
        if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                if (SNS.equals(((ScalarNode) entry.getKeyNode()).getValue()) || namesSns(entry.getValueNode(), seen)) {
                    return true;
                }
            }
        } else if (node instanceof SequenceNode sequence) {
            for (Node element : sequence.getValue()) {
                if (namesSns(element, seen)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
