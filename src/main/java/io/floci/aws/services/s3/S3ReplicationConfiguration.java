package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.services.s3.model.ObjectAttributeName;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A bucket's replication configuration: the role S3 replicates with, and the rules that say which objects go to which
 * bucket, as "Replication configuration file elements" of the S3 user guide gives them.
 */
record S3ReplicationConfiguration(String role, List<Rule> rules) {

    static final S3ReplicationConfiguration NONE = new S3ReplicationConfiguration("", List.of());

    private static final Logger LOG = Logger.getLogger(S3ReplicationConfiguration.class);
    private static final Map<String, S3ReplicationConfiguration> STORED = BoundedMaps.leastRecentlyUsed(256);

    /** Storage classes S3 does not replicate an object from until it is restored and copied to another class. */
    private static final Set<String> ARCHIVED_STORAGE_CLASSES = Set.of("GLACIER", "DEEP_ARCHIVE");

    /** Reads the body of a PutBucketReplication, refusing with {@code MalformedXML} one that S3's schema refuses. */
    static S3ReplicationConfiguration parse(String xml) {
        // The whole document is parsed, as S3 parses it: one that is not well-formed after its
        // configuration ends is refused, not stored for the part that parsed.
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null || !"ReplicationConfiguration".equals(root.name())) {
            throw malformed();
        }
        // IAM checks iam:PassRole on this role, so there is exactly one and it is plain text.
        String role = requiredText(root, "Role");
        List<Rule> rules = children(root, "Rule").stream().map(Rule::parse).toList();
        if (rules.isEmpty()) {
            throw malformed();
        }
        return new S3ReplicationConfiguration(role, rules);
    }

    /** The configuration a bucket stores as {@code xml}. One that cannot be read replicates nothing. */
    static S3ReplicationConfiguration stored(String xml) {
        return xml == null ? NONE : STORED.computeIfAbsent(xml, document -> {
            try {
                return parse(document);
            } catch (AwsException e) {
                LOG.warnv("A stored bucket replication configuration cannot be read, so it replicates nothing: {0}",
                        e.getMessage());
                return NONE;
            }
        });
    }

    /** Refuses the combinations of elements the S3 user guide does not allow in a rule. */
    void requireAllowed() {
        for (Rule rule : rules) {
            if (rule.hasFilter() && rule.deleteMarkerStatus() == null) {
                throw invalid("DeleteMarkerReplication must be specified for this version of Cross Region Replication "
                        + "configuration schema. Please refer to S3 Developer Guide for more information.");
            }
            if (rule.filter().usesTags() && Boolean.TRUE.equals(rule.deleteMarkerStatus())) {
                throw invalid("Delete marker replication is not supported if any Tag filter is specified. "
                        + "Please refer to S3 Developer Guide for more information.");
            }
            if (rule.kmsObjects() && rule.destination().replicaKmsKeyId() == null
                    && !rule.destination().useSourceMultiRegionKey()) {
                throw invalid("ReplicaKmsKeyID must be specified if SseKmsEncryptedObjects tag is present.");
            }
        }
    }

    /** The rules that replicate the new object {@code object}, one for each destination bucket. */
    List<Rule> rulesFor(S3Object object) {
        if (object.getStorageClass() != null && ARCHIVED_STORAGE_CLASSES.contains(object.getStorageClass())) {
            return List.of();
        }
        boolean kms = isKmsEncrypted(object);
        return onePerDestination(rule -> rule.filter().matches(object) && (!kms || rule.kmsObjects()));
    }

    /** The rules that replicate a delete marker for {@code key}, one for each destination bucket. */
    List<Rule> rulesForDeleteMarker(String key) {
        return onePerDestination(rule -> rule.replicatesDeleteMarkers() && rule.filter().matchesKey(key));
    }

    /**
     * The rules that replicate a change to the tags, ACL or retention of {@code object}, an object already
     * replicated. Its tags at the time it was written decided whether it was, so they are not looked at again.
     */
    List<Rule> rulesForChange(S3Object object) {
        return onePerDestination(rule -> rule.filter().matchesKey(object.getKey()));
    }

    /** Where several rules name one destination bucket, S3 replicates by the one with the highest priority. */
    private List<Rule> onePerDestination(Predicate<Rule> matches) {
        Map<String, Rule> chosen = new LinkedHashMap<>();
        for (Rule rule : rules) {
            if (rule.enabled() && matches.test(rule)) {
                chosen.merge(rule.destination().bucketArn(), rule,
                        (first, other) -> other.priority() > first.priority() ? other : first);
            }
        }
        return List.copyOf(chosen.values());
    }

    static boolean isKmsEncrypted(S3Object object) {
        return object.getServerSideEncryption() != null && object.getServerSideEncryption().startsWith("aws:kms");
    }

    /**
     * One rule. {@code deleteMarkerStatus} is null where the rule has no {@code DeleteMarkerReplication}, and
     * {@code hasFilter} tells a rule of the current schema from one of the first, whose prefix is the rule's own child.
     */
    record Rule(String id, int priority, boolean enabled, boolean hasFilter, Filter filter,
                Boolean deleteMarkerStatus, boolean kmsObjects, boolean replicationTime, Destination destination) {

        private static Rule parse(XmlElement rule) {
            XmlElement filter = optional(rule, "Filter");
            XmlElement deleteMarkers = optional(rule, "DeleteMarkerReplication");
            XmlElement selection = optional(rule, "SourceSelectionCriteria");
            XmlElement kmsObjects = selection == null ? null : optional(selection, "SseKmsEncryptedObjects");
            XmlElement destination = required(rule, "Destination");
            return new Rule(optionalText(rule, "ID"), priority(rule), isEnabled(rule), filter != null,
                    filter == null ? Filter.ofPrefix(rule) : Filter.parse(filter),
                    deleteMarkers == null ? null : deleteMarkers.count("Status") > 0 && isEnabled(deleteMarkers),
                    kmsObjects != null && isEnabled(kmsObjects),
                    optional(destination, "ReplicationTime") != null,
                    Destination.parse(destination));
        }

        /**
         * A rule of the first schema replicates the delete markers of its prefix. One with a filter or replication
         * time control does only where it says so, and one that looks at tags never does.
         */
        private boolean replicatesDeleteMarkers() {
            if (filter.usesTags()) {
                return false;
            }
            return deleteMarkerStatus != null ? deleteMarkerStatus : !hasFilter && !replicationTime;
        }

        private static int priority(XmlElement rule) {
            String priority = optionalText(rule, "Priority");
            try {
                return priority == null ? 0 : Integer.parseInt(priority);
            } catch (NumberFormatException e) {
                throw malformed();
            }
        }
    }

    record Tag(String key, String value) {

        private static Tag parse(XmlElement tag) {
            return new Tag(rawText(required(tag, "Key")), rawText(required(tag, "Value")));
        }

        private boolean isOn(S3Object object) {
            return object.getTags() != null && value.equals(object.getTags().get(key));
        }
    }

    /** The objects a rule applies to: those with the prefix and every tag, but none with an excluded prefix or tag. */
    record Filter(String prefix, List<Tag> tags, List<String> excludedPrefixes, List<Tag> excludedTags) {

        /** The {@code Prefix} a rule of the first schema has as its own child. */
        private static Filter ofPrefix(XmlElement rule) {
            return new Filter(prefix(rule), List.of(), List.of(), List.of());
        }

        private static Filter parse(XmlElement filter) {
            requireOnly(filter, Set.of("Prefix", "Tag", "And", "Not"));
            if (filter.children().size() > 1) {
                throw malformed();
            }
            XmlElement and = optional(filter, "And");
            XmlElement conditions = and == null ? filter : and;
            requireOnly(conditions, Set.of("Prefix", "Tag", "Not"));
            XmlElement not = optional(conditions, "Not");
            List<String> excludedPrefixes = List.of();
            List<Tag> excludedTags = List.of();
            if (not != null) {
                requireOnly(not, Set.of("Prefix", "Tag", "Or"));
                if (not.children().size() != 1) {
                    throw malformed();
                }
                XmlElement or = optional(not, "Or");
                XmlElement excluded = or == null ? not : or;
                requireOnly(excluded, Set.of("Prefix", "Tag"));
                excludedPrefixes = children(excluded, "Prefix").stream()
                        .map(S3ReplicationConfiguration::rawText).toList();
                excludedTags = children(excluded, "Tag").stream().map(Tag::parse).toList();
            }
            return new Filter(prefix(conditions), children(conditions, "Tag").stream().map(Tag::parse).toList(),
                    excludedPrefixes, excludedTags);
        }

        private static String prefix(XmlElement parent) {
            XmlElement prefix = optional(parent, "Prefix");
            return prefix == null ? "" : rawText(prefix);
        }

        boolean usesTags() {
            return !tags.isEmpty() || !excludedTags.isEmpty();
        }

        boolean matchesKey(String key) {
            return key.startsWith(prefix) && excludedPrefixes.stream().noneMatch(key::startsWith);
        }

        boolean matches(S3Object object) {
            return matchesKey(object.getKey()) && tags.stream().allMatch(tag -> tag.isOn(object))
                    && excludedTags.stream().noneMatch(tag -> tag.isOn(object));
        }
    }

    /** Where a rule's replicas go. {@code account}, {@code storageClass} and {@code replicaKmsKeyId} may be null. */
    record Destination(String bucketArn, String account, String storageClass, boolean ownerOverride,
                       String replicaKmsKeyId, boolean useSourceMultiRegionKey) {

        private static Destination parse(XmlElement destination) {
            XmlElement translation = optional(destination, "AccessControlTranslation");
            if (translation != null && !"Destination".equals(requiredText(translation, "Owner"))) {
                throw malformed();
            }
            XmlElement encryption = optional(destination, "EncryptionConfiguration");
            XmlElement sourceKey = encryption == null ? null : optional(encryption, "UseSourceMultiRegionKey");
            return new Destination(requiredText(destination, "Bucket"), optionalText(destination, "Account"),
                    storageClass(optionalText(destination, "StorageClass")), translation != null,
                    encryption == null ? null : optionalText(encryption, "ReplicaKmsKeyID"),
                    sourceKey != null && isEnabled(sourceKey));
        }

        private static String storageClass(String storageClass) {
            try {
                return storageClass == null ? null : ObjectAttributeName.normalizeStorageClass(storageClass);
            } catch (AwsException e) {
                throw malformed();
            }
        }
    }

    private static boolean isEnabled(XmlElement parent) {
        return switch (requiredText(parent, "Status")) {
            case "Enabled" -> true;
            case "Disabled" -> false;
            default -> throw malformed();
        };
    }

    private static List<XmlElement> children(XmlElement parent, String name) {
        return parent.children().stream().filter(child -> name.equals(child.name())).toList();
    }

    /** The one child called {@code name}, or null. A second one does not validate, so it is not passed over. */
    private static XmlElement optional(XmlElement parent, String name) {
        List<XmlElement> found = children(parent, name);
        if (found.size() > 1) {
            throw malformed();
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    private static XmlElement required(XmlElement parent, String name) {
        XmlElement child = optional(parent, name);
        if (child == null) {
            throw malformed();
        }
        return child;
    }

    /** The trimmed text of the one child called {@code name}, which holds no elements, or null where it is empty. */
    private static String optionalText(XmlElement parent, String name) {
        XmlElement child = optional(parent, name);
        if (child != null && !child.children().isEmpty()) {
            throw malformed();
        }
        return child == null || child.text().isBlank() ? null : child.text();
    }

    private static String requiredText(XmlElement parent, String name) {
        String text = optionalText(parent, name);
        if (text == null) {
            throw malformed();
        }
        return text;
    }

    /** A prefix or a tag as it was sent: spaces around it are part of it. */
    private static String rawText(XmlElement element) {
        if (!element.children().isEmpty()) {
            throw malformed();
        }
        return element.rawText();
    }

    private static void requireOnly(XmlElement parent, Set<String> allowed) {
        if (!parent.children().stream().allMatch(child -> allowed.contains(child.name()))) {
            throw malformed();
        }
    }

    private static AwsException malformed() {
        return new AwsException("MalformedXML", S3Service.S3_XML_SCHEMA_ERROR, 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequest", message, 400);
    }
}
