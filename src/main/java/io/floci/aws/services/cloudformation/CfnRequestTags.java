package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.TaggingApiActions;
import io.floci.aws.core.common.TaggingApiActions.RequestKeys;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.iam.IamPolicyEvaluator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The tags in the requests of an update as far as they are known: one that gives tags has those that are new or have
 * another value, and one that takes tags away has the keys of those that are gone. No source says whether a handler
 * also sends the others that the resource has, or those of CloudFormation itself, so they may be in the request or not.
 * The condition keys these are, {@code aws:RequestTag/<key>} and {@code aws:TagKeys}, are those that the Service
 * Reference lists for the action ({@link TaggingApiActions#requestKeys}).
 *
 * @param given the tags that the update gives
 * @param kept  the keys of the others the request may have, or null where that may be any
 * @param taken the keys of the tags it takes away
 */
public record CfnRequestTags(Map<String, String> given, Set<String> kept, Set<String> taken) {

    static final String REQUEST_TAG = "aws:RequestTag/";
    static final List<String> ANY = List.of(REQUEST_TAG + "*", CfnResourceAccess.TAG_KEYS);
    /** Nothing is known of them. */
    public static final CfnRequestTags UNKNOWN = new CfnRequestTags(Map.of(), null, Set.of());

    private static final String SYSTEM = "aws:";

    /**
     * What a request has of the condition keys for tags.
     *
     * @param known those it is known to have
     * @param open  those it may have ({@link IamPolicyEvaluator#OPEN_KEYS})
     */
    record Keys(Map<String, List<String>> known, List<String> open) {

        static final Keys UNKNOWN = new Keys(Map.of(), ANY);
    }

    /**
     * What an update does that leaves the resource the tags {@code after}, in both a null value being one that is not
     * known.
     *
     * @param before       those it has
     * @param stackTagKeys the keys of the stack's own tags, or null when they are not known
     */
    public static CfnRequestTags between(Map<String, String> before, Map<String, String> after,
                                         Set<String> stackTagKeys) {
        Map<String, String> given = new TreeMap<>(after);
        given.entrySet().removeIf(tag -> tag.getValue() == null || tag.getKey().startsWith(SYSTEM)
                || before.containsKey(tag.getKey()) && mayStay(before.get(tag.getKey()), tag.getValue()));
        Set<String> kept = stackTagKeys == null ? null : new HashSet<>(stackTagKeys);
        if (kept != null) {
            kept.addAll(after.keySet());
            kept.removeAll(given.keySet());
        }
        Set<String> taken = new TreeSet<>(before.keySet());
        taken.removeIf(key -> key.startsWith(SYSTEM) || after.containsKey(key));
        return new CfnRequestTags(given, kept, taken);
    }

    /** Whether a tag that had the value {@code before}, null for one that is not known, may be left as it is. */
    private static boolean mayStay(String before, String after) {
        return before == null || before.equals(after);
    }

    /** What {@link #recorded} was made of, but for the tags it leaves as they are. */
    public static CfnRequestTags undoing(String recorded) {
        return recorded == null ? UNKNOWN : JacksonConfig.jsonMapper().readValue(recorded, CfnRequestTags.class);
    }

    /** This as a resource keeps it for the undo of its update, or empty where no tag is given or taken. */
    public Optional<String> recorded() {
        return given.isEmpty() && taken.isEmpty() ? Optional.empty()
                : Optional.of(JacksonConfig.jsonMapper().writeValueAsString(new CfnRequestTags(given, null, taken)));
    }

    /** The condition keys of the request of {@code need}, one that gives tags or takes some as {@code work} says. */
    Keys of(Need need, Work work) {
        RequestKeys listed = need.call() == null ? null : TaggingApiActions.requestKeys(need.action()).orElse(null);
        if (listed == null || work == Work.TAG && !listed.everyTags()) {
            return Keys.UNKNOWN;
        }
        Map<String, List<String>> known = new HashMap<>();
        List<String> open = new ArrayList<>(List.of(CfnResourceAccess.TAG_KEYS));
        if (work == Work.TAG) {
            known.putAll(IamConditionContextResolver.requestTagKeys(given));
            if (kept == null) {
                open.add(REQUEST_TAG + "*");
            } else {
                open.add(REQUEST_TAG + SYSTEM + "*");
                kept.forEach(key -> open.add(REQUEST_TAG + key));
            }
        } else {
            if (!taken.isEmpty()) {
                known.put(CfnResourceAccess.TAG_KEYS, List.copyOf(taken));
            }
            if (listed.someTags()) {
                open.add(REQUEST_TAG + "*");
            }
        }
        if (!listed.tagKeys()) {
            known.remove(CfnResourceAccess.TAG_KEYS);
        }
        if (known.containsKey(CfnResourceAccess.TAG_KEYS)) {
            known.put(IamPolicyEvaluator.OPEN_VALUES, List.of(CfnResourceAccess.TAG_KEYS));
        }
        return new Keys(known, open);
    }
}
