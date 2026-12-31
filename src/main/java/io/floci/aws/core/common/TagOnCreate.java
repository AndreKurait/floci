package io.floci.aws.core.common;

import io.floci.aws.services.appconfig.AppConfigResourceType;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.iam.StsSessionTags;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The tagging actions a request that tags what it creates also needs, and the tags it attaches.
 *
 * <p>AWS checks the service's tagging action as well as the operation's own when the request carries
 * tags: the SNS API reference has "To be able to tag a topic on creation, you must have the
 * {@code sns:CreateTopic} and {@code sns:TagResource} permissions." Which action each operation needs and
 * where its request carries the tags come from {@link TagOnCreateMembers}, generated from AWS's Service
 * Reference and botocore. The operation's own action is checked with the tags too, where the Service
 * Reference lists {@code aws:RequestTag} or {@code aws:TagKeys} for it. An operation the table gives several
 * tagging actions needs every one of them, each checked as the one action of any other is, unless the table says any
 * one will do ({@link Tagging#anyTagging}), as CreateLogGroup's API reference says of its two.
 *
 * <p>The tags are read as an SDK sends them, as the table gives the member: a form's tag list under its Query name,
 * numbered as the Query serializer numbers it, from 1 to the first number with no key, and a body's member under its
 * own name. Each resource's tags are a set of their own, checked apart: a member's, or a tag specification's for each
 * type of resource it names. The tags under any other spelling a handler might read, the member's name in the model
 * among them, are checked too, each spelling alone and all of them together, so no tag a handler applies goes
 * unchecked whichever spelling it reads.
 *
 * <p>A request that removes tags carries their keys alone, as SQS's UntagQueue does, and its own action is checked with
 * them as {@code aws:TagKeys}: the list the table names, in a form, a body or the query string, under its name in any
 * case, each spelling a list of its own and all of them one more, so a deny on a key holds whichever one a handler
 * reads.
 */
final class TagOnCreate {

    /** The key of a resource's own tag, before the tag's key. */
    private static final String RESOURCE_TAG = "aws:ResourceTag/";

    /** Numbers in number order, however many digits and leading zeros they are written with. */
    private static final Comparator<String> BY_NUMBER = Comparator.comparing((String number) ->
            number.replaceFirst("^0+(?=.)", ""), Comparator.comparingInt(String::length)
            .thenComparing(Comparator.naturalOrder())).thenComparing(Comparator.naturalOrder());

    /**
     * The tags one resource gets, and the type of that resource where a tag specification names it, else null, with the
     * index of the entry holding them where AWS authorizes the request's entries one by one
     * ({@link RequestConditionKeys#entryList}), whose resource they go to: a Marketplace change's {@code EntityTags},
     * the entity's of that change. Null for tags the whole request gives.
     */
    record TagSet(String resourceType, Map<String, String> tags, Integer entry) {
        TagSet(String resourceType, Map<String, String> tags) {
            this(resourceType, tags, null);
        }
    }

    /**
     * The tagging actions a request needs, every one of them, each set of tags it attaches as an SDK sends them, the
     * further sets it carries under spellings a handler might read, each alone and all together, whether a tagging
     * action takes
     * the CreateAction key, whether the operation's own action takes the tags as well, the keys naming a resource
     * type's tags that take them too ({@code s3tables:TableBucketTag/} for a table bucket's create),
     * the keys of its namespace for a request's tags the operation's own action takes ({@code ownTagKeys},
     * {@code rds:req-tag/} for a DB instance's create), whether AWS grants the tagging actions on any resource
     * ({@code *}), whether any one of the actions allowing every set will do ({@code anyTagging}) rather than every one
     * of them, the keys of the tags a request removing them lists, once as an SDK sends them, once under each other
     * spelling and once all together, and the sets of a member AWS checks a tagging action of its own for ({@code
     * scoped}), one holding no tags where the request sends the member empty, which none of the others is checked for
     * nor the operation's own action takes. {@code names} are the keys the tags are checked under ({@link
     * TagOnCreateMembers.RequestTagNames}). {@code through} gives, of the actions, each one the tags need as the
     * namespace's tagging operation needs them, for a request of an API it is needed for ({@link
     * TagOnCreateMembers.Through}), with that operation, which places its check where it would check it for the
     * resource tagged ({@link RequestResources#taggedThrough}). {@code checkedAs} gives the actions checked in place of
     * the operation's own ({@link #checkedApart}), null for most. {@code madeTagKeys} are the keys of a resource's own
     * tags that a resource the request makes takes from it ({@link #madeChecks}), none for most.
     */
    record Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                   boolean requestTags, List<String> requestTagKeys, List<String> ownTagKeys, boolean anyResource,
                   boolean anyTagging, List<List<String>> tagKeys, List<Scoped> scoped,
                   TagOnCreateMembers.RequestTagNames names, boolean onOperation, Map<String, String> through,
                   TagOnCreateMembers.CheckedAs checkedAs, List<String> madeTagKeys) {

        Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                boolean requestTags, List<String> requestTagKeys, List<String> ownTagKeys, boolean anyResource,
                boolean anyTagging, List<List<String>> tagKeys, List<Scoped> scoped,
                TagOnCreateMembers.RequestTagNames names, boolean onOperation, Map<String, String> through,
                TagOnCreateMembers.CheckedAs checkedAs) {
            this(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, ownTagKeys, anyResource,
                    anyTagging, tagKeys, scoped, names, onOperation, through, checkedAs, List.of());
        }

        Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                boolean requestTags, List<String> requestTagKeys, boolean anyResource, boolean anyTagging,
                List<List<String>> tagKeys, List<Scoped> scoped) {
            this(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, List.of(), anyResource,
                    anyTagging, tagKeys, scoped, TagOnCreateMembers.RequestTagNames.AWS, false, Map.of(), null);
        }

        Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                boolean requestTags, List<String> requestTagKeys, boolean anyResource, boolean anyTagging,
                List<List<String>> tagKeys) {
            this(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, anyResource, anyTagging,
                    tagKeys, List.of());
        }

        /** The same request with {@code sets} and {@code otherSpellings} in place of its own. */
        private Tagging with(List<TagSet> sets, List<TagSet> otherSpellings) {
            return new Tagging(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, ownTagKeys,
                    anyResource, anyTagging, tagKeys, scoped, names, onOperation, through, checkedAs, madeTagKeys);
        }

        /** The same request with its sets of {@code types} of resource alone, empty where it has none of them. */
        private Optional<Tagging> only(Collection<String> types) {
            Predicate<TagSet> kept = set -> types.contains(set.resourceType());
            Tagging only = with(sets.stream().filter(kept).toList(), otherSpellings.stream().filter(kept).toList());
            return only.checked().isEmpty() ? Optional.empty() : Optional.of(only);
        }

        /** Every set each tagging action is checked for, so no tag a handler might apply goes unchecked. */
        List<TagSet> checked() {
            List<TagSet> checked = new ArrayList<>(sets);
            checked.addAll(otherSpellings);
            return checked;
        }
    }

    /**
     * A tagging action AWS checks only for one member's tags, and each set of them, as an SDK sends them and under
     * any other spelling: {@code batch:SetCapacityTags}, which "AWS Batch evaluates [...] as an additional
     * authorization check whenever a CreateComputeEnvironment or UpdateComputeEnvironment request includes
     * capacityTags", for the {@code computeResources.capacityTags} a compute environment's instances get.
     */
    record Scoped(String action, List<TagSet> sets) {
    }

    /** The prefix an SDK numbers a tag list or map under, and its tags' key and value. */
    private record Reading(String prefix, String key, String value) {
    }

    private TagOnCreate() {
    }

    /**
     * What a request for {@code operation}, as {@code <namespace>:<Operation>}, needs to tag what it creates:
     * empty when the table does not read the operation or the request carries no tags. A tag's key given
     * twice keeps its last value, as the services keep it, and each value it replaced is checked too
     * ({@link ReadTags}).
     */
    static Optional<Tagging> of(String operation, ContainerRequestContext ctx) {
        return of(operation, ctx, operation.startsWith("cloudfront:"));
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a request to a service speaking REST-XML when
     * {@code restXml}, whose body is read as XML: CloudFront's tags are at {@code Tags/Items/Tag} below its document
     * element, Route 53's at {@code AddTags/Tag}. A body is read only for a member it carries, so an S3 object's
     * content, whose tags are in a header, is not.
     */
    static Optional<Tagging> of(String operation, ContainerRequestContext ctx, boolean restXml) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return Optional.empty();
        }
        Map<String, List<String>> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        if (restXml) {
            boolean inBody = !entry.tagKeys().isEmpty()
                    || entry.members().stream().anyMatch(member -> member.header() == null);
            String xml = inBody ? IamConditionContextResolver.bodyText(ctx) : null;
            return of(operation, entry, Map.of(), null, query, xml == null || xml.isBlank() ? null : xml,
                    ctx::getHeaderString, needed -> RequestResources.readFor(operation, ctx, needed.apis(),
                            needed.endpoints()));
        }
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        return of(operation, entry, form, form.isEmpty() ? PassedRoles.jsonBody(ctx) : null, query, null,
                ctx::getHeaderString, needed -> RequestResources.readFor(operation, ctx, needed.apis(),
                        needed.endpoints()));
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a service checking its own resource policies with the
     * request's tags ({@link RequestTagChecks}), from the request's headers and query string, and the text of its body
     * where the service read it, else null.
     */
    static Optional<Tagging> ofRequest(String operation, Function<String, String> header,
                                       Map<String, List<String>> query, String body) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return Optional.empty();
        }
        return of(operation, entry, Map.of(), null, query, body == null || body.isBlank() ? null : body, header,
                needed -> true);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a JSON request that is not an HTTP request of its own (a
     * state machine's task to its integrated service). {@code header} reads the header a member of the body stands for,
     * as a direct request sends an S3 object's tags in {@code x-amz-tagging} where the body has {@code Tagging}, null
     * where the request has none.
     */
    static Optional<Tagging> ofBody(String operation, JsonNode body, Function<String, String> header) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty()
                : of(operation, entry, Map.of(), body, null, null, header, needed -> true);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a Query request an operation reads itself from its form (an
     * AssumeRole whose role's trust policy STS evaluates).
     */
    static Optional<Tagging> ofForm(String operation, Map<String, String> form) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty() : of(operation, entry, form, null, null, null, null, needed -> true);
    }

    /**
     * The tags a request gives what it creates with those it takes from a thing it names beside its own ({@code sent},
     * empty for none): a launch's with those of its launch template. The tagging action is needed for them, as the EC2
     * User Guide says ("The {@code ec2:CreateTags} action is also evaluated if tags are provided in a launch
     * template"), and the operation's own action has them as the request's, as the Auto Scaling User Guide's policy
     * for launches from a template takes it ("only if a tag with {@code owner=dev} is used in the request").
     * {@code taken} is what it takes, as {@link StoredResourceArns#parameters} gives it, null for nothing. The tags of
     * a resource type are the request's over the thing's, key by key, as the launch applies them, and the thing's
     * alone where the request sends that type none.
     */
    static Optional<Tagging> withTaken(String operation, Optional<Tagging> sent, JsonNode taken) {
        // A launch applies each set its template holds, however the parameters spell it.
        return over(sent, taken == null ? Optional.empty() : ofBody(operation, taken, header -> null)
                .map(tagging -> tagging.with(tagging.checked(), List.of())));
    }

    /**
     * The tags of {@code first} over those of {@code under}, both of one operation: of a resource type both give
     * tags, key by key, and of one only {@code under} does, those.
     */
    static Optional<Tagging> over(Optional<Tagging> first, Optional<Tagging> under) {
        if (first.isEmpty() || under.isEmpty()) {
            return under.isEmpty() ? first : under;
        }
        Tagging own = first.get();
        List<TagSet> held = under.get().checked();
        List<TagSet> sets = new ArrayList<>(over(held, own.sets()));
        held.stream().filter(set -> own.sets().stream().noneMatch(each -> sameType(each, set))).forEach(sets::add);
        return Optional.of(own.with(List.copyOf(sets), over(held, own.otherSpellings())));
    }

    /** Each of {@code sets} over each of {@code held} of its resource type, its own tag winning where both have one. */
    private static List<TagSet> over(List<TagSet> held, List<TagSet> sets) {
        List<TagSet> found = new ArrayList<>();
        for (TagSet set : sets) {
            List<TagSet> under = held.stream().filter(each -> sameType(each, set)).toList();
            for (TagSet each : under.isEmpty() ? List.of(new TagSet(set.resourceType(), Map.of())) : under) {
                Map<String, String> tags = new LinkedHashMap<>(each.tags());
                tags.putAll(set.tags());
                found.add(new TagSet(set.resourceType(), Collections.unmodifiableMap(tags), set.entry()));
            }
        }
        return List.copyOf(found);
    }

    /**
     * The tags {@code launch} gives what it makes: those of the request making it, read as one of the launch's own
     * action, over those of the thing it launches from ({@link #withTaken}); a fleet's of its volumes over its launch
     * template's. The launch is checked with them as with a request's own, as AWS's policy for launching the nodes of
     * a cluster takes it, allowing {@code ec2:RunInstances} on what a launch makes only with their tags
     * (https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonEKSComputePolicy.html). A set of a type
     * that action has none of, the fleet's own, is not the launch's.
     */
    static Optional<Tagging> ofLaunch(RequestResources.Launch launch) {
        Optional<Tagging> sent = ofForm(launch.action(), launch.request()).flatMap(tagging -> tagging.only(
                RequestResourceMembers.table().types().getOrDefault(launch.action(), List.of())));
        return withTaken(launch.action(), sent, launch.inheritance().parameters());
    }

    /**
     * Of the tags {@code launch} gives ({@link #ofLaunch}) those it needs the tagging action for beside the request
     * that makes it: of each type the thing it launches from tags.
     */
    static Optional<Tagging> taggedByLaunch(RequestResources.Launch launch) {
        Set<String> types = new HashSet<>();
        withTaken(launch.action(), Optional.empty(), launch.inheritance().parameters())
                .ifPresent(taken -> taken.checked().forEach(set -> types.add(set.resourceType())));
        return ofLaunch(launch).flatMap(tagging -> tagging.only(types));
    }

    private static boolean sameType(TagSet one, TagSet other) {
        return Objects.equals(one.resourceType(), other.resourceType());
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, from the request's form, its body where the form is empty, and
     * its query string, null where it has none of its own (a state machine's task, whose body holds every member);
     * {@code xml} the text of a REST-XML request's body, or null for any other; {@code header} reads a request header,
     * null where the request has none of its own; {@code readFor} says whether the request is one an action its tags
     * need as the tagging operation does is needed for ({@link TagOnCreateMembers.Through}), true for each where
     * neither its API nor the client serving it is known.
     */
    private static Optional<Tagging> of(String operation, TagOnCreateMembers.Entry entry, Map<String, String> form,
                                        JsonNode body, Map<String, List<String>> query, String xml,
                                        Function<String, String> header,
                                        Predicate<TagOnCreateMembers.Through> readFor) {
        // Trust conditions and issuance must see the same consumed STS tags.
        if ("sts:AssumeRole".equals(operation) && !form.isEmpty()) {
            Map<String, String> tags = StsSessionTags.readForm(form);
            return tags.isEmpty() ? Optional.empty() : Optional.of(new Tagging(entry.tagging(),
                    List.of(new TagSet(null, tags)), List.of(), entry.createAction(), entry.requestTags(),
                    entry.requestTagKeys(), entry.anyResource(), entry.anyTagging(), List.of()));
        }
        Set<TagSet> sets = new LinkedHashSet<>();
        Set<TagSet> otherSpellings = new LinkedHashSet<>();
        Map<String, Set<TagSet>> scoped = new LinkedHashMap<>();
        String entries = RequestConditionKeys.entryList(operation);
        for (TagOnCreateMembers.Member member : entry.members()) {
            if (member.header() != null) {
                sets.addAll(inHeader(member, header, query));
                continue;
            }
            // Entries that are not a list of a JSON body, as in a form, are read as the rest of the request is.
            if (member.steps().size() > 1 && member.steps().getFirst().name().equals(entries)
                    && form.isEmpty() && body != null && body.path(entries).isArray()) {
                eachEntry(body, member, sets, otherSpellings);
                continue;
            }
            boolean own = !member.tagging().isEmpty();
            Set<TagSet> read = new LinkedHashSet<>();
            Set<TagSet> spelled = new LinkedHashSet<>();
            if (!form.isEmpty()) {
                if (member.inForm()) {
                    read.addAll(fromForm(form, member));
                }
                spelled.addAll(anySpellingInForm(form, member));
            } else if (xml != null) {
                read.addAll(anyElement(xml, member));
            } else if (body != null && body.isObject()) {
                Map<String, Map<String, String>> byType = new LinkedHashMap<>();
                collect(body.get(member.steps().getFirst().name()), member, 0, null, byType);
                // MemoryDB's JSON handlers replace exact duplicate keys on one resource. Case-distinct
                // keys remain separate; multi-resource readers such as Auto Scaling still check every value.
                boolean includeReplaced = !operation.startsWith("memorydb:");
                byType.forEach((type, tags) -> read.addAll(setsOf(type, tags, includeReplaced)));
                if (own) {
                    // AWS checks the member's own action whenever the request includes the member, empty too.
                    byType.forEach((type, tags) -> {
                        if (tags.isEmpty()) {
                            read.add(new TagSet(type, Map.of()));
                        }
                    });
                }
                spelled.addAll(anySpellingInBody(body, member, includeReplaced));
            }
            withoutRepeats(spelled, read);
            spelled.addAll(together(read, spelled));
            withoutRepeats(spelled, read);
            if (own) {
                read.addAll(spelled);
                member.tagging().forEach(action -> scoped.computeIfAbsent(action, ignored -> new LinkedHashSet<>())
                        .addAll(read));
            } else {
                sets.addAll(read);
                otherSpellings.addAll(spelled);
            }
        }
        withoutRepeats(otherSpellings, sets);
        // Two lists the table names, read where a request holds both under one name, are one list.
        Set<List<String>> tagKeys = new LinkedHashSet<>();
        for (TagOnCreateMembers.KeyList list : entry.tagKeys()) {
            if (!form.isEmpty()) {
                tagKeys.addAll(keysInForm(form, list));
                continue;
            }
            if (list.inQueryString() && query != null) {
                tagKeys.addAll(keysInQuery(query, list));
            }
            // A list the model gives in the query string is in the body where the operation is sent over the JSON
            // protocol its service also serves it by (Athena's UntagResource), and in a state machine's task.
            if (body != null && body.isObject()) {
                tagKeys.addAll(keysInBody(body, list));
            }
            // No REST-XML service takes a list the model gives in the query string in its body.
            if (xml != null && !list.inQueryString()) {
                tagKeys.addAll(keysAt(xml, list));
            }
        }
        if (tagKeys.size() > 1) {
            // A handler reading several spellings as one list removes their keys together, so a deny naming keys
            // listed under different spellings holds.
            tagKeys.add(distinct(tagKeys.stream().flatMap(List::stream).toList()));
        }
        List<Scoped> scopedSets = new ArrayList<>();
        scoped.forEach((action, read) -> {
            if (!read.isEmpty()) {
                scopedSets.add(new Scoped(action, List.copyOf(read)));
            }
        });
        Map<String, String> through = new LinkedHashMap<>();
        entry.through().stream().filter(readFor)
                .forEach(needed -> through.putIfAbsent(needed.action(), needed.operation()));
        List<String> actions = new ArrayList<>(entry.tagging());
        through.keySet().stream().filter(action -> !actions.contains(action)).forEach(actions::add);
        return sets.isEmpty() && otherSpellings.isEmpty() && tagKeys.isEmpty() && scopedSets.isEmpty()
                ? Optional.empty()
                : Optional.of(new Tagging(List.copyOf(actions), List.copyOf(sets), List.copyOf(otherSpellings),
                        entry.createAction(), entry.requestTags(), entry.requestTagKeys(), entry.ownTagKeys(),
                        entry.anyResource(), entry.anyTagging(), List.copyOf(tagKeys), List.copyOf(scopedSets),
                        entry.requestTagNames(), entry.onOperation(), Collections.unmodifiableMap(through),
                        entry.checkedAs(), entry.madeTagKeys()));
    }

    /**
     * Adds the tags each entry of a JSON body gives at {@code member}, as an SDK sends them to {@code sets} and under
     * any other spelling to {@code otherSpellings}, read as the body with that entry alone, each with its index.
     */
    private static void eachEntry(JsonNode body, TagOnCreateMembers.Member member, Set<TagSet> sets,
                                  Set<TagSet> otherSpellings) {
        String list = member.steps().getFirst().name();
        int index = 0;
        for (JsonNode element : body.path(list)) {
            Integer entry = index++;
            JsonNode alone = JsonNodeFactory.instance.objectNode()
                    .set(list, JsonNodeFactory.instance.arrayNode().add(element));
            Map<String, Map<String, String>> byType = new LinkedHashMap<>();
            collect(alone.get(list), member, 0, null, byType);
            Set<TagSet> read = new LinkedHashSet<>();
            byType.forEach((type, tags) -> read.addAll(setsOf(type, tags)));
            Set<TagSet> spelled = new LinkedHashSet<>(anySpellingInBody(alone, member, true));
            withoutRepeats(spelled, read);
            spelled.addAll(together(read, spelled));
            withoutRepeats(spelled, read);
            read.forEach(set -> sets.add(new TagSet(set.resourceType(), set.tags(), entry)));
            spelled.forEach(set -> otherSpellings.add(new TagSet(set.resourceType(), set.tags(), entry)));
        }
    }

    /**
     * The tags of a member in a header holding them as a query string, as S3's handler reads an object's
     * {@code x-amz-tagging} and IoT's a topic rule's: the header, or where the request has none, the query parameter
     * of its name, which an SDK presigner hoists the header into, parsed as the handlers parse it
     * ({@link UrlEncodedTags#pairs}), each service's own limit on how many tags it takes left to its handler, which
     * checks it once IAM has authorized the request, as a principal "can perform actions or operations on resources"
     * only "once authorized" (IAM User Guide, "Understanding how IAM works"). None for a member the service applies
     * only when another header has a value it does not have, case aside: a CopyObject's {@code x-amz-tagging} under
     * any {@code x-amz-tagging-directive} but {@code REPLACE}.
     */
    private static List<TagSet> inHeader(TagOnCreateMembers.Member member, Function<String, String> header,
                                         Map<String, List<String>> query) {
        if (header == null || member.when() != null
                && !member.when().value().equalsIgnoreCase(header.apply(member.when().header()))) {
            return List.of();
        }
        Map<String, String> tags = UrlEncodedTags.pairs(
                UrlEncodedTags.headerOrQuery(header.apply(member.header()), query, member.header()));
        return tags.isEmpty() ? List.of() : List.of(new TagSet(null, tags));
    }

    /**
     * The tags of every element anywhere in a REST-XML body named as the member's list names its elements, as the
     * handlers read them ({@link XmlTags#parse}): CloudFront's and Route 53's apply each {@code Tag} they find,
     * wherever it sits, its {@code Key} and its {@code Value}, empty when it has none, a key given again keeping its
     * last value, and CloudFront's refuses one with no key as {@code InvalidTagging}, as this does; S3's
     * {@code CreateBucket} and S3 Control's {@code TagResource} read theirs the same way. A list whose model names no
     * elements holds {@code member} ones, as REST-XML serializes it (S3 Control's {@code CreateJob} {@code Tags}), and
     * is read at its path alone ({@link XmlTags#parseAt}): an unnamed list elsewhere in the body, such as a job
     * manifest's {@code Fields}, holds {@code member} elements too. None for a member that is no list of tags, which
     * {@code regen_iam_tag_on_create.py} gives no XML body.
     */
    private static List<TagSet> anyElement(String xml, TagOnCreateMembers.Member member) {
        PassedRoleMembers.Step last = member.steps().getLast();
        if (last.into() != PassedRoleMembers.Into.LIST || member.key() == null) {
            return List.of();
        }
        if (last.key().isEmpty()) {
            return PassedRoles.xmlPath(member.steps())
                    .map(path -> setsOf(null, XmlTags.parseAt(xml, path, member.key(), member.value())))
                    .orElse(List.of());
        }
        return setsOf(null, XmlTags.parse(xml, last.key(), member.key(), member.value()));
    }

    /**
     * The keys a REST-XML body lists at the list's path below its document element, read as the handlers removing them
     * read them ({@link XmlParser#valuesAt}): CloudFront's at {@code Items/Key}, Route 53's at
     * {@code RemoveTagKeys/Key}. None where the body lists none or does not parse.
     */
    private static List<List<String>> keysAt(String xml, TagOnCreateMembers.KeyList list) {
        return PassedRoles.xmlPath(List.of(list.step())).map(elements -> list.key() == null ? elements
                : elements + "." + list.key()).map(path -> {
            Map<String, List<String>> values = XmlParser.valuesAt(xml, List.of(path));
            List<String> keys = values == null ? List.of() : values.getOrDefault(path, List.of());
            return keys.isEmpty() ? List.<List<String>>of() : List.of(distinct(keys));
        }).orElse(List.of());
    }

    /**
     * Every tag a member carries under any spelling, by resource type, as one set: a handler reading several spellings
     * as one list applies their tags together, so a deny naming tags given under different spellings holds. None
     * where the member gives no other spelling than the one read.
     */
    private static List<TagSet> together(Set<TagSet> read, Set<TagSet> spelled) {
        if (spelled.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, String>> byType = new LinkedHashMap<>();
        for (Set<TagSet> each : List.of(read, spelled)) {
            each.forEach(set -> set.tags().forEach((key, value) -> byType
                    .computeIfAbsent(set.resourceType(), ignored -> new ReadTags()).put(key, value)));
        }
        List<TagSet> found = new ArrayList<>();
        byType.forEach((type, tags) -> found.addAll(setsOf(type, tags)));
        return found;
    }

    /**
     * Drops each of {@code spelled} that {@code read} holds, of the same resource type with the same tags: it adds
     * nothing to check. A set holding fewer tags is kept, as a condition on a tag's absence may hold for it alone.
     */
    private static void withoutRepeats(Set<TagSet> spelled, Set<TagSet> read) {
        spelled.removeAll(read);
    }

    /**
     * The tag keys a form lists: the list an SDK sends, as the table gives its Query name and numbering
     * ({@link #keyReading}), and, apart, the list under each other spelling a handler might read, the list's name in
     * any case and with a trailing {@code s} dropped, bare or under any one word, every number under it in number
     * order. Each is a list of its own, so keys a handler ignores are never checked
     * in one list with the keys it removes; a spelling's list the same as the SDK's adds nothing to check, while one
     * holding fewer keys is kept, as a condition on every key may hold for it alone.
     */
    private static List<List<String>> keysInForm(Map<String, String> form, TagOnCreateMembers.KeyList list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>(form);
        List<List<String>> read = new ArrayList<>();
        List<String> sent = keyReading(list, params);
        if (!sent.isEmpty()) {
            read.add(distinct(sent));
        }
        Pattern name = Pattern.compile("(?<spelling>" + anyCase(list.modelStep().name(), list.step().name(),
                list.queryStep().name())
                + "(?:\\.[A-Za-z]+)?)\\.(?<index>\\d+)" + (list.key() == null ? "" : "\\." + anyCase(list.key())));
        Map<String, List<Map.Entry<String, String>>> spellings = new LinkedHashMap<>();
        form.forEach((parameter, value) -> {
            Matcher matcher = name.matcher(parameter);
            if (matcher.matches() && value != null) {
                spellings.computeIfAbsent(matcher.group("spelling"), ignored -> new ArrayList<>())
                        .add(Map.entry(matcher.group("index"), value));
            }
        });
        List<List<String>> found = new ArrayList<>(read);
        for (List<Map.Entry<String, String>> keys : spellings.values()) {
            List<String> listed = distinct(keys.stream().sorted(Map.Entry.comparingByKey(BY_NUMBER))
                    .map(Map.Entry::getValue).toList());
            if (!read.contains(listed)) {
                found.add(listed);
            }
        }
        return found;
    }

    /**
     * The keys of the tags a form lists as an SDK sends them: the list's Query name, numbered under the name its shape
     * gives elements, or {@code member}, or right under its name where the table says the serializer flattens it, from
     * 1 to the first number with no key. A handler reading the list under another spelling is read apart
     * ({@link #keysInForm}).
     */
    private static List<String> keyReading(TagOnCreateMembers.KeyList list, MultivaluedMap<String, String> params) {
        return numberedToFirstGap(params, sdkPrefix(list.queryStep(), list.flattened()),
                list.key() == null ? "" : "." + list.key());
    }

    /**
     * The values of {@code prefix.N} followed by {@code suffix}, from 1 to the first number with none: with a suffix
     * naming a field, that field of each numbered structure, as an SDK sends Classic Elastic Load Balancing's
     * RemoveTags its {@code Tags.member.N.Key}.
     */
    private static List<String> numberedToFirstGap(MultivaluedMap<String, String> params, String prefix,
                                                   String suffix) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = params.getFirst(prefix + "." + i + suffix);
            if (value == null) {
                return values;
            }
            values.add(value);
        }
    }

    /**
     * The tag keys a query string lists under the list's name, as the request sends it or as the model gives it, in
     * any case: one list for each spelling.
     */
    /** Whether a parameter or a body's member names the list, as the request sends it or as the model gives it. */
    private static boolean namedAs(String name, TagOnCreateMembers.KeyList list) {
        return name.equalsIgnoreCase(list.step().name()) || name.equalsIgnoreCase(list.modelStep().name());
    }

    private static List<List<String>> keysInQuery(Map<String, List<String>> query, TagOnCreateMembers.KeyList list) {
        List<List<String>> found = new ArrayList<>();
        query.forEach((parameter, values) -> {
            if (namedAs(parameter, list) && values != null && !values.isEmpty()) {
                found.add(distinct(values.stream().filter(Objects::nonNull).toList()));
            }
        });
        return found;
    }

    /**
     * The tag keys a body lists under the list's name in any case, each element as text: a list for each spelling. An
     * object's values are read as its elements, as the CloudWatch Logs and KMS handlers iterate whichever they get.
     */
    private static List<List<String>> keysInBody(JsonNode body, TagOnCreateMembers.KeyList list) {
        List<List<String>> found = new ArrayList<>();
        body.properties().forEach(member -> {
            if (namedAs(member.getKey(), list) && member.getValue().isContainer()
                    && !member.getValue().isEmpty()) {
                List<String> keys = new ArrayList<>();
                member.getValue().forEach(element -> {
                    if (list.key() == null && !element.isNull()) {
                        keys.add(JsonNodes.asText(element));
                    } else if (list.key() != null) {
                        // A structure holding the key alone, under its name in any case.
                        element.properties().stream().filter(field -> field.getKey().equalsIgnoreCase(list.key())
                                && !field.getValue().isNull()).forEach(field -> keys.add(JsonNodes.asText(
                                field.getValue())));
                    }
                });
                // A list of structures none of which holds a key lists no key to check.
                if (list.key() == null || !keys.isEmpty()) {
                    found.add(distinct(keys));
                }
            }
        });
        return found;
    }

    private static List<String> distinct(Collection<String> keys) {
        return List.copyOf(new LinkedHashSet<>(keys));
    }

    /**
     * The tags a form carries at the member under any spelling a handler might read: its names, as the model and as
     * the Query protocol give them, in any case and a trailing {@code s} dropped, any one word between a list's name
     * and its numbers, and the tag's key and value under either name in any case. Each spelling is read at every
     * number and from 1 to its first gap, and each two spellings under the words a handler falling back from one to
     * the other reads ({@link #words}) number by number, one taking each number the other gives no tag at, at every
     * number and to the first number neither gives one at; the spellings each read to its first gap are read together
     * too. One set for
     * each reading, and for a tag specification each resource type.
     */
    private static List<TagSet> anySpellingInForm(Map<String, String> form, TagOnCreateMembers.Member member) {
        List<PassedRoleMembers.Step> steps = member.querySteps();
        if (!member.inForm()) {
            return List.of();
        }
        String key = anyCase(member.key() == null ? "key" : member.key(), member.queryKey());
        String value = anyCase(member.value() == null ? "value" : member.value(), member.queryValue());
        String field = "\\.(?<field>(?<key>" + key + ")|" + value + ")";
        String tag = "(?<spelling>" + names(member, steps.size() - 1) + "(?:\\.[A-Za-z]+)?)\\.(?<number>\\d+)";
        Pattern name = Pattern.compile(steps.size() == 1 ? tag + field
                : "(?<specification>(?<specifications>" + names(member, 0) + "(?:\\.[A-Za-z]+)?)\\.(?<at>\\d+))\\."
                        + tag + field);
        // By resource type (none outside a tag specification), then spelling: each tag specification's number (none
        // outside one), and under it each tag's number, with the tag's key and value.
        Map<String, Map<String, Map<String, Map<String, String[]>>>> byType = new LinkedHashMap<>();
        // The form's parameters by name in lower case, the first of each kept, to find a specification's resource
        // type without reading the form again for each tag.
        Map<String, String> anyCase = new HashMap<>();
        if (steps.size() == 2 && member.resourceType() != null) {
            form.forEach((parameter, given) -> anyCase.putIfAbsent(parameter.toLowerCase(Locale.ROOT), given));
        }
        form.forEach((parameter, given) -> {
            Matcher matcher = name.matcher(parameter);
            if (!matcher.matches()) {
                return;
            }
            String spelling = matcher.group("spelling").toLowerCase(Locale.ROOT);
            String specification = "";
            String type = null;
            if (steps.size() == 2) {
                String at = matcher.group("specification");
                type = member.resourceType() == null ? null
                        : anyCase.get((at + "." + member.resourceType()).toLowerCase(Locale.ROOT));
                spelling = matcher.group("specifications").toLowerCase(Locale.ROOT) + "|" + spelling;
                specification = matcher.group("at");
            }
            byType.computeIfAbsent(type, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(spelling, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(specification, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(matcher.group("number"), ignored -> new String[2])
                    [matcher.group("key") != null ? 0 : 1] = given;
        });
        // The tag specifications a handler reading to the first gap reads: from 1 to the first number no parameter
        // under any spelling of the member's specifications has, its tags or its resource type alike.
        Set<String> toFirstSpecificationGap = new HashSet<>(Set.of(""));
        if (steps.size() == 2) {
            Pattern specification = Pattern.compile(names(member, 0) + "(?:\\.[A-Za-z]+)?\\.(?<at>\\d+)\\..+");
            Set<String> numbered = new HashSet<>();
            form.keySet().forEach(parameter -> {
                Matcher matcher = specification.matcher(parameter);
                if (matcher.matches()) {
                    numbered.add(matcher.group("at"));
                }
            });
            toFirstSpecificationGap.clear();
            for (int at = 1; numbered.contains(String.valueOf(at)); at++) {
                toFirstSpecificationGap.add(String.valueOf(at));
            }
        }
        // The spellings read in pairs: the member's names under the words the protocol and the model give alone, so
        // the pairs are as few as the model makes them, however many words a request sends.
        Pattern paired = Pattern.compile(steps.size() == 1 ? names(member, 0) + words(member, 0)
                : names(member, 0) + words(member, 0) + "\\|" + names(member, 1) + words(member, 1));
        List<TagSet> found = new ArrayList<>();
        byType.forEach((type, spellings) -> {
            List<Map<String, Map<String, String[]>>> each = List.copyOf(spellings.values());
            List<Map<String, Map<String, String[]>>> pairable = new ArrayList<>();
            spellings.forEach((spelling, tags) -> {
                if (paired.matcher(spelling).matches()) {
                    pairable.add(tags);
                }
            });
            ReadTags toFirstGaps = new ReadTags();
            for (Map<String, Map<String, String[]>> one : each) {
                found.addAll(setsOf(type, numbered(List.of(one), null)));
                ReadTags toFirstGap = numbered(List.of(one), toFirstSpecificationGap);
                found.addAll(setsOf(type, toFirstGap));
                toFirstGap.forEach(toFirstGaps::put);
            }
            for (Map<String, Map<String, String[]>> one : pairable) {
                for (Map<String, Map<String, String[]>> other : pairable) {
                    if (other != one) {
                        found.addAll(setsOf(type, numbered(List.of(one, other), null)));
                        found.addAll(setsOf(type, numbered(List.of(one, other), toFirstSpecificationGap)));
                    }
                }
            }
            if (each.size() > 1) {
                found.addAll(setsOf(type, toFirstGaps));
            }
        });
        return found;
    }

    /**
     * The tags the spellings give number by number, each number taking the first spelling giving a tag there: at
     * every number in number order, or from 1 to the first number none of them gives a tag at, in each tag
     * specification {@code toFirstGap} holds (none outside one), null to read every specification in number order.
     * Only the specifications the spellings number are read, so a spelling costs what it sends.
     */
    private static ReadTags numbered(List<Map<String, Map<String, String[]>>> spellings, Set<String> toFirstGap) {
        ReadTags tags = new ReadTags();
        List<String> specifications = spellings.stream().flatMap(spelling -> spelling.keySet().stream()).distinct()
                .filter(specification -> toFirstGap == null || toFirstGap.contains(specification))
                .sorted(BY_NUMBER).toList();
        for (String specification : specifications) {
            List<String> numbers = toFirstGap != null ? null : spellings.stream()
                    .flatMap(spelling -> spelling.getOrDefault(specification, Map.of()).keySet().stream())
                    .distinct().sorted(BY_NUMBER).toList();
            for (int index = 1; ; index++) {
                if (numbers != null && index > numbers.size()) {
                    break;
                }
                String number = numbers == null ? String.valueOf(index) : numbers.get(index - 1);
                String[] pair = spellings.stream()
                        .map(spelling -> spelling.getOrDefault(specification, Map.of()).get(number))
                        .filter(Objects::nonNull).findFirst().orElse(null);
                if (pair == null || pair[0] == null) {
                    if (numbers == null) {
                        break;
                    }
                    continue;
                }
                tags.put(pair[0], pair[1] == null ? "" : pair[1]);
            }
        }
        return tags;
    }

    /** The words a handler might read between the member's list at {@code step} and its numbers ({@link #words}). */
    private static String words(TagOnCreateMembers.Member member, int step) {
        return words(member.modelSteps().get(step), member.steps().get(step), member.querySteps().get(step));
    }

    /**
     * The words between a list's name and its numbers the Query protocol and the table give, in any case: none, as a
     * flattened list is numbered, {@code member}, a map's {@code entry}, and the name the list's shape gives its
     * elements. They are few, so the spellings read in pairs are as few, however many words a request sends.
     */
    private static String words(PassedRoleMembers.Step... steps) {
        Set<String> words = new LinkedHashSet<>(List.of("member", "entry"));
        for (PassedRoleMembers.Step step : steps) {
            if (step.key() != null && !step.key().isEmpty()) {
                words.add(step.key());
            }
        }
        return "(?:\\.(?i:" + String.join("|", words.stream().map(Pattern::quote).toList()) + "))?";
    }

    /** A member's step under its names in the model, a request's body and the Query protocol ({@link #anyCase}). */
    private static String names(TagOnCreateMembers.Member member, int step) {
        return anyCase(member.modelSteps().get(step).name(), member.steps().get(step).name(),
                member.querySteps().get(step).name());
    }

    /**
     * Any of the names in any case, and without a trailing {@code s} too, as {@code Tag.N} stands for {@code Tags}:
     * a member's name in the model and in the Query protocol, which a handler might read either of.
     */
    private static String anyCase(String... names) {
        Set<String> spellings = new LinkedHashSet<>();
        for (String name : names) {
            spellings.add(Pattern.quote(name));
            if (name.endsWith("s")) {
                spellings.add(Pattern.quote(name.substring(0, name.length() - 1)));
            }
        }
        return "(?i:" + String.join("|", spellings) + ")";
    }

    /**
     * The tags a body carries at the member under any spelling a handler might read: its names, and a tag's
     * key and value, in any case, and a list or a map whichever the member is. One set for each top-level
     * spelling, and for a tag specification each resource type; an object gives two, its elements read as tags
     * and its members read as a map.
     */
    private static List<TagSet> anySpellingInBody(JsonNode body, TagOnCreateMembers.Member member,
                                                boolean includeReplaced) {
        List<TagSet> found = new ArrayList<>();
        body.properties().forEach(top -> {
            if (!top.getKey().equalsIgnoreCase(member.steps().getFirst().name())
                    && !top.getKey().equalsIgnoreCase(member.modelSteps().getFirst().name())) {
                return;
            }
            Map<String, Map<String, String>> asTags = new LinkedHashMap<>();
            Map<String, Map<String, String>> asMap = new LinkedHashMap<>();
            anySpelling(top.getValue(), member, 0, null, asTags, asMap);
            for (Map<String, Map<String, String>> byType : List.of(asTags, asMap)) {
                byType.forEach((type, tags) -> found.addAll(setsOf(type, tags, includeReplaced)));
            }
        });
        return found;
    }

    private static void anySpelling(JsonNode value, TagOnCreateMembers.Member member, int index, String type,
                                    Map<String, Map<String, String>> asTags, Map<String, Map<String, String>> asMap) {
        List<PassedRoleMembers.Step> steps = member.steps();
        if (value == null) {
            return;
        }
        if (index == steps.size() - 1) {
            Map<String, String> tags = asTags.computeIfAbsent(type, ignored -> new ReadTags());
            // Every element is a tag, its key as text whatever it holds and a missing one empty, as a handler that
            // reads it with asText takes it; an object's values that are structures are elements too, as a handler
            // iterating it reads them.
            for (JsonNode tag : value) {
                if (value.isObject() && !tag.isObject()) {
                    continue;
                }
                JsonNode key = field(tag, member.key() == null ? "key" : member.key());
                tags.put(key == null || key.isNull() ? "" : JsonNodes.asText(key),
                        text(field(tag, member.value() == null ? "value" : member.value())));
            }
            // An object's members are a map's tags, a set of their own: in one with its elements, a member named as
            // a structure's key would replace the tag a handler iterating the object applies.
            if (value.isObject()) {
                Map<String, String> map = asMap.computeIfAbsent(type, ignored -> new ReadTags());
                value.properties().forEach(tag -> map.put(tag.getKey(), tag.getValue().isNull() ? ""
                        : JsonNodes.asText(tag.getValue())));
            }
            return;
        }
        Set<String> next = new LinkedHashSet<>(List.of(steps.get(index + 1).name().toLowerCase(Locale.ROOT),
                member.modelSteps().get(index + 1).name().toLowerCase(Locale.ROOT)));
        for (String name : next) {
            if (value.isArray()) {
                for (JsonNode element : value) {
                    JsonNode kind = member.resourceType() == null ? null : field(element, member.resourceType());
                    anySpelling(field(element, name), member, index + 1,
                            kind != null && kind.isString() ? JsonNodes.asText(kind) : type, asTags, asMap);
                }
            } else if (value.isObject()) {
                anySpelling(field(step(value, steps.get(index)), name), member, index + 1, type, asTags, asMap);
            }
        }
    }

    /** A structure under a step that names a map's key, or the structure itself. */
    private static JsonNode step(JsonNode value, PassedRoleMembers.Step step) {
        return step.into() == PassedRoleMembers.Into.KEY ? field(value, step.key()) : value;
    }

    /** A tag's value as text, empty when it has none. */
    private static String text(JsonNode value) {
        return value == null || value.isNull() ? "" : JsonNodes.asText(value);
    }

    /** The object's member {@code name} in any case; null for no such member, or no object. */
    private static JsonNode field(JsonNode node, String name) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode exact = node.get(name);
        return exact != null ? exact : node.propertyStream().filter(member -> member.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private static void add(Set<TagSet> sets, String type, Map<String, String> tags) {
        sets.addAll(setsOf(type, tags));
    }

    /** The sets {@code tags} gives the resources of {@code type}: its own, and each of the values it replaced. */
    private static List<TagSet> setsOf(String type, Map<String, String> tags) {
        return setsOf(type, tags, true);
    }

    private static List<TagSet> setsOf(String type, Map<String, String> tags, boolean includeReplaced) {
        List<TagSet> sets = new ArrayList<>();
        if (!tags.isEmpty()) {
            sets.add(new TagSet(type, Collections.unmodifiableMap(tags)));
        }
        if (includeReplaced && tags instanceof ReadTags read) {
            read.replaced().forEach(replaced -> sets.add(new TagSet(type, Collections.unmodifiableMap(replaced))));
        }
        return sets;
    }

    /**
     * Tags as a reader takes them, in order, a key given again keeping its last value, as the services keep it. The
     * values it replaced are kept apart, in sets of their own: a list may give one key to several resources (Auto
     * Scaling's {@code CreateOrUpdateTags}, a tag for each group it names), so every value a request gives a key is
     * checked, and a deny on any of them holds.
     */
    private static final class ReadTags extends LinkedHashMap<String, String> {

        private final List<Map<String, String>> replaced = new ArrayList<>();
        // How many rounds hold each key: a key's values replaced fill the rounds from the first, so the next one goes
        // to the round at that count, with no scan of the rounds.
        private final Map<String, Integer> rounds = new HashMap<>();

        @Override
        public String put(String key, String value) {
            String previous = super.put(key, value);
            if (previous != null && !previous.equals(value)) {
                int round = rounds.getOrDefault(key, 0);
                if (round == replaced.size()) {
                    replaced.add(new LinkedHashMap<>());
                }
                replaced.get(round).put(key, previous);
                rounds.put(key, round + 1);
            }
            return previous;
        }

        List<Map<String, String>> replaced() {
            return replaced;
        }
    }

    /**
     * The sets of tags a form carries at the member as an SDK sends them ({@link #reading}): a tag list's tags, or each
     * tag specification's, from 1 to the first without a resource type, by its type. A handler reading the member
     * under another spelling is read apart ({@link #anySpellingInForm}).
     */
    private static List<TagSet> fromForm(Map<String, String> form, TagOnCreateMembers.Member member) {
        List<PassedRoleMembers.Step> steps = member.querySteps();
        Set<TagSet> sets = new LinkedHashSet<>();
        if (steps.size() == 1) {
            Map<String, String> tags = new ReadTags();
            read(form, reading(member, ""), tags);
            add(sets, null, tags);
            return List.copyOf(sets);
        }
        Map<String, Map<String, String>> byType = new LinkedHashMap<>();
        String specifications = sdkPrefix(steps.getFirst(), member.flattened());
        Set<String> numbered = numberedUnder(form, specifications);
        for (int i = 1; ; i++) {
            String specification = specifications + "." + i;
            String type = member.resourceType() == null ? null : form.get(specification + "." + member.resourceType());
            if (member.resourceType() != null ? type == null : !numbered.contains(String.valueOf(i))) {
                break;
            }
            read(form, reading(member, specification + "."), byType.computeIfAbsent(type, ignored -> new ReadTags()));
        }
        byType.forEach((type, tags) -> add(sets, type, tags));
        return List.copyOf(sets);
    }

    /**
     * The tags of a tag list or map as an SDK sends them in a Query request, under {@code within} (a tag
     * specification's own prefix, or none): under its last step's Query name, numbered as the table says the
     * serializer numbers it, with its key and value under their Query names.
     */
    private static Reading reading(TagOnCreateMembers.Member member, String within) {
        return new Reading(within + sdkPrefix(member.querySteps().getLast(), member.flattened()), member.queryKey(),
                member.queryValue());
    }

    /**
     * The prefix an SDK numbers a list or a map under: right under its name where it is {@code flattened}, as EC2
     * numbers every list and the Query protocol a flattened one, else a list under the name its shape gives elements,
     * or {@code member}, and a map's entries under {@code entry}.
     */
    private static String sdkPrefix(PassedRoleMembers.Step step, boolean flattened) {
        if (flattened) {
            return step.name();
        }
        if (step.into() == PassedRoleMembers.Into.MAP) {
            return step.name() + ".entry";
        }
        return step.name() + "." + (step.key().isEmpty() ? "member" : step.key());
    }

    /** The numbers some parameter of the form has right under {@code prefix}, its name read once. */
    private static Set<String> numberedUnder(Map<String, String> form, String prefix) {
        Set<String> numbers = new HashSet<>();
        for (String name : form.keySet()) {
            if (name.startsWith(prefix + ".")) {
                int end = name.indexOf('.', prefix.length() + 1);
                if (end > prefix.length() + 1) {
                    numbers.add(name.substring(prefix.length() + 1, end));
                }
            }
        }
        return numbers;
    }

    /**
     * The tags the form numbers under the reading's prefix, from 1 to the first number with no key, a tag with no
     * value taking an empty one.
     */
    private static void read(Map<String, String> form, Reading reading, Map<String, String> tags) {
        for (int i = 1; ; i++) {
            String key = form.get(reading.prefix() + "." + i + "." + reading.key());
            if (key == null) {
                return;
            }
            tags.put(key, form.getOrDefault(reading.prefix() + "." + i + "." + reading.value(), ""));
        }
    }

    /**
     * The tags a body carries at the member, by the resource type of the tag specification they are in, null
     * outside one: a type for each list or map the body sends there, holding no tags where it is empty.
     */
    private static void collect(JsonNode value, TagOnCreateMembers.Member member, int index,
                                String type, Map<String, Map<String, String>> byType) {
        List<PassedRoleMembers.Step> steps = member.steps();
        PassedRoleMembers.Step step = steps.get(index);
        if (index == steps.size() - 1) {
            if (step.into() == PassedRoleMembers.Into.LIST && value != null && value.isArray()) {
                Map<String, String> tags = byType.computeIfAbsent(type, ignored -> new ReadTags());
                for (JsonNode tag : value) {
                    JsonNode key = tag.get(member.key());
                    if (key != null && key.isValueNode() && !key.isNull()) {
                        tags.put(JsonNodes.asText(key), text(tag.get(member.value())));
                    }
                }
            } else if (step.into() == PassedRoleMembers.Into.MAP && value != null && value.isObject()) {
                Map<String, String> tags = byType.computeIfAbsent(type, ignored -> new ReadTags());
                value.properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().isNull() ? ""
                        : JsonNodes.asText(tag.getValue())));
            }
            return;
        }
        if (value == null || !value.isContainer()) {
            return;
        }
        String next = steps.get(index + 1).name();
        switch (step.into()) {
            case NONE -> collect(value.get(next), member, index + 1, type, byType);
            case KEY -> collect(value.path(step.key()).get(next), member, index + 1, type, byType);
            case LIST, MAP -> {
                if (step.into() == PassedRoleMembers.Into.LIST ? value.isArray() : value.isObject()) {
                    for (JsonNode element : value) {
                        JsonNode kind = member.resourceType() == null ? null : element.get(member.resourceType());
                        collect(element.get(next), member, index + 1,
                                kind != null && kind.isString() ? JsonNodes.asText(kind) : type, byType);
                    }
                }
            }
        }
    }

    /**
     * The condition keys a set of tags is checked with on one of the tagging actions, {@code action}: each tag as
     * {@code aws:RequestTag/<key>} and under each of {@link Tagging#requestTagKeys()} and of the keys of its
     * namespace the action takes a request's tags as ({@code rds:req-tag/} for {@code rds:AddTagsToResource}), their
     * keys as {@code aws:TagKeys}, and, when a tagging action takes it, the operation as the action's namespace's
     * {@code CreateAction} key.
     */
    static Map<String, List<String>> conditionContext(Tagging tagging, String action, TagSet set, String operation) {
        Map<String, List<String>> context = requestTagContext(tagging,
                TagOnCreateMembers.table().requestTagKeys(action), set);
        if (tagging.createAction()) {
            String namespace = action.substring(0, action.indexOf(':'));
            context.put(namespace + ":CreateAction", List.of(operation.substring(operation.indexOf(':') + 1)));
        }
        return context;
    }

    /**
     * The request's tags as condition keys, once for each reading of them: each tag as {@code aws:RequestTag/<key>}
     * and under each of {@link Tagging#requestTagKeys()} and {@link Tagging#ownTagKeys()}, and their keys as
     * {@code aws:TagKeys}. The operation's own action is checked with each when it takes them, as
     * {@link Tagging#requestTags()} says, and refused if any is denied: the sets an SDK sends, the sets under any other
     * spelling, and no tags where the request sends none as an SDK does. So a deny on a tag holds whichever reading a
     * handler applies, and a create that requires a tag gets it only where the request sends it as an SDK does. A
     * request removing tags is checked with the keys it lists as {@code aws:TagKeys}, once as an SDK sends them, once
     * under each other spelling and once all together.
     */
    static List<Map<String, List<String>>> requestTagContexts(Tagging tagging) {
        List<Map<String, List<String>>> contexts = addedContexts(tagging);
        contexts.addAll(removedContexts(tagging));
        return contexts;
    }

    /**
     * The actions a request is checked as in place of its operation's own, each with the condition keys of the tags
     * it is checked for, one map for each reading of them as {@link #requestTagContexts} gives them:
     * {@code elasticbeanstalk:AddTags} for the tags an UpdateTagsForResource adds and
     * {@code elasticbeanstalk:RemoveTags} for the keys of those it removes. Empty for an operation checked as its own
     * action.
     */
    static Map<String, List<Map<String, List<String>>>> checkedApart(Tagging tagging) {
        Map<String, List<Map<String, List<String>>>> apart = new LinkedHashMap<>();
        if (tagging.checkedAs() != null) {
            apart.put(tagging.checkedAs().tags(), addedContexts(tagging));
            apart.put(tagging.checkedAs().tagKeys(), removedContexts(tagging));
            apart.values().removeIf(List::isEmpty);
        }
        return apart;
    }

    private static List<Map<String, List<String>>> addedContexts(Tagging tagging) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        if (tagging.sets().isEmpty() && !tagging.otherSpellings().isEmpty()) {
            // The request sends none of its tags as an SDK does, so a create that requires a tag does not get it.
            contexts.add(new HashMap<>());
        }
        for (TagSet set : tagging.checked()) {
            contexts.add(requestTagContext(tagging, tagging.ownTagKeys(), set));
        }
        return contexts;
    }

    private static List<Map<String, List<String>>> removedContexts(Tagging tagging) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (List<String> keys : tagging.tagKeys()) {
            contexts.add(new HashMap<>(Map.of(tagging.names().keys(), keys)));
        }
        return contexts;
    }

    /**
     * {@code tags} as the keys a request passing them carries, {@code aws:RequestTag/<key>} and {@code aws:TagKeys}.
     */
    static Map<String, List<String>> requestTagContext(Map<String, String> tags) {
        return requestTagContext(List.of(), TagOnCreateMembers.RequestTagNames.AWS, new TagSet(null, tags));
    }

    private static Map<String, List<String>> requestTagContext(Tagging tagging, List<String> actionKeys, TagSet set) {
        List<String> keys = new ArrayList<>(tagging.requestTagKeys());
        keys.addAll(actionKeys);
        return requestTagContext(keys, tagging.names(), set);
    }

    /**
     * {@code set}'s tags under {@code names}, each tag as {@code aws:RequestTag/<key>} and their keys as
     * {@code aws:TagKeys} for most operations ({@link TagOnCreateMembers.RequestTagNames}), and as each of
     * {@code typedKeys}, the keys naming a resource type's tags that act on the request's tags when it creates that
     * resource ({@code s3tables:TableBucketTag/<key>}) and those of the namespace for a request's tags
     * ({@code rds:req-tag/<key>}).
     */
    private static Map<String, List<String>> requestTagContext(List<String> typedKeys,
                                                               TagOnCreateMembers.RequestTagNames names, TagSet set) {
        Map<String, List<String>> context = new HashMap<>();
        set.tags().forEach((key, value) -> {
            context.put(names.tag() + key, List.of(value));
            typedKeys.forEach(prefix -> context.put(prefix + key, List.of(value)));
        });
        context.put(names.keys(), List.copyOf(set.tags().keySet()));
        return context;
    }

    /**
     * A check of the operation's own action: on {@code resources}, with each of {@code requestTags} (none at all
     * checks it with the request's other keys alone).
     */
    record OwnCheck(List<String> resources, List<Map<String, List<String>>> requestTags) {
    }

    /**
     * Where the operation's own action is checked with the request's tags: each tag specification's on the resources
     * of its type among {@code resources}, the ones the action is checked on, or on the ARN the table gives its type
     * where none is of it, in the request's partition, Region and account. So EC2's {@code RunInstances} is checked on
     * the instance with the instance's tags and on the volume with the volume's, as the EC2 User Guide's policies
     * require each of its own ("The tag must be applied to both instances and volumes"), and a volume's tags never
     * stand in for an instance's nor refuse it. A resource the request makes, among {@code created} or beside those
     * ({@link RequestResources#madeBeside}), of a type no set names is checked with none of them, as it is made with
     * none: a fleet's instances, where the request tags only the fleet, or a launch's volumes, where it tags only the
     * instance. Every other resource is checked with each set, as are all of them for a request whose tags name no
     * resource type. Of those, a resource whose type doesn't take the request's tags is checked without them
     * ({@link #taken}), the VPC a subnet is made in or a launch's image, beside one whose type does. {@code held} says
     * whether a resource is there already ({@link StoredResourceArns#holds}), which one the request makes is not.
     */
    static List<OwnCheck> ownChecks(Tagging tagging, String operation, String partition, String region,
                                    String accountId, List<String> resources, List<String> created,
                                    List<Set<String>> entries, Function<String, Optional<Boolean>> held) {
        List<OwnCheck> checks = placedChecks(tagging, operation, partition, region, accountId, resources, created,
                entries);
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return checks;
        }
        String namespace = operation.substring(0, operation.indexOf(':'));
        if (!entry.requestTagTypes().isEmpty()) {
            checks = taken(namespace, entry.requestTagTypes(), checks);
        }
        // What an action is checked on as * may be what it makes or what it makes it in.
        return entry.made().own().types().isEmpty() ? checks : byContexts(checks, (check, resource) -> asMade(
                operation, entry.made().own(), entry.made(), "*".equals(resource), resource, resources, created,
                check.requestTags(), held));
    }

    /** {@code checks} with the contexts {@code contexts} gives each of their resources, those with the same as one. */
    private static List<OwnCheck> byContexts(
            List<OwnCheck> checks, BiFunction<OwnCheck, String, List<Map<String, List<String>>>> contexts) {
        List<OwnCheck> apart = new ArrayList<>();
        for (OwnCheck check : checks) {
            Map<List<Map<String, List<String>>>, List<String>> resources = new LinkedHashMap<>();
            check.resources().forEach(resource -> resources.computeIfAbsent(contexts.apply(check, resource),
                    ignored -> new ArrayList<>()).add(resource));
            resources.forEach((tags, checked) -> apart.add(new OwnCheck(List.copyOf(checked), tags)));
        }
        return apart;
    }

    /**
     * {@code contexts}, for a resource the request makes ({@link #makes}) with its tags also as those of the resource,
     * {@code aws:ResourceTag/<key>}: the IAM User Guide has that key in the context of "requests that create a resource
     * with an attached tag" too, and the service's own keys as {@link #tagKeys} says. One that may be there already is
     * checked both ways.
     */
    private static List<Map<String, List<String>>> asMade(String operation, TagOnCreateMembers.MadeTypes types,
                                                          TagOnCreateMembers.Made made, boolean any, String resource,
                                                          List<String> resources, List<String> created,
                                                          List<Map<String, List<String>>> contexts,
                                                          Function<String, Optional<Boolean>> held) {
        Optional<Boolean> makes = makes(operation, types.types(), made, any, resource, resources, created, held);
        if (!makes.orElse(true)) {
            return contexts;
        }
        Set<Map<String, List<String>>> own = new LinkedHashSet<>(makes.isEmpty() ? contexts : List.of());
        contexts.forEach(context -> own.addAll(withTagsAsOwn(context, types, made)));
        return List.copyOf(own);
    }

    /**
     * Whether a request makes {@code resource}, with its tags as the resource's own, or empty where it may be there
     * already. One it makes is of one of {@code types} and among {@code created}, or, for a request whose new resource
     * isn't told from the others ({@code created} empty), the one resource of {@code resources} of those types, or
     * {@code *}. A resource there already has the tags its service holds and none of the request's: the one a create
     * names is where {@code held} says so, as a create made again names what the first made. It may be either where
     * {@code held} can't tell, and so may one of several of those types, {@code *} with {@code any}, and what an
     * operation may be checked on that is there already ({@link TagOnCreateMembers.Made}).
     */
    private static Optional<Boolean> makes(String operation, Set<String> types, TagOnCreateMembers.Made made,
                                           boolean any, String resource, List<String> resources, List<String> created,
                                           Function<String, Optional<Boolean>> held) {
        Predicate<String> ofTypes = each -> {
            String type = IamConditionContextResolver.resourceType(operation, types, each);
            return type == null ? "*".equals(each) : types.contains(type);
        };
        if (!ofTypes.test(resource) || !created.isEmpty() && !created.contains(resource)) {
            return Optional.of(false);
        }
        boolean either = any || made.mayExist(created)
                || created.isEmpty() && resources.stream().filter(ofTypes).count() > 1;
        if (!created.isEmpty() || !either || made.mayExist()) {
            Optional<Boolean> there = held.apply(resource);
            if (there.orElse(false)) {
                return Optional.of(false);
            }
            // A wildcard stands for the id the service will give what it makes, which nothing there already has.
            either = resource.indexOf('*') < 0 ? there.isEmpty() : either;
        }
        return either ? Optional.empty() : Optional.of(true);
    }

    /**
     * Whether a request for {@code operation} makes {@code resource}, one of the {@code resources} its own action or,
     * with {@code tagging}, its tagging action is checked on, with its tags as the resource's own, or empty where that
     * may be there already ({@link #makes(String, Set, TagOnCreateMembers.Made, boolean, String, List, List,
     * Function)}).
     */
    static Optional<Boolean> makes(String operation, boolean tagging, String resource, List<String> resources,
                                   List<String> created, Function<String, Optional<Boolean>> held) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        Set<String> types = entry == null ? Set.of() : entry.made().of(tagging).types();
        return types.isEmpty() ? Optional.of(false) : makes(operation, types, entry.made(),
                !tagging && "*".equals(resource), resource, resources, created, held);
    }

    /**
     * The contexts {@code action} of {@code operation}, its own or a tagging action, is checked with on {@code made},
     * which the request makes, each of which must be allowed: {@code context} with the request's tags also as those of
     * the resource where its type has them ({@link TagOnCreateMembers.Made}).
     */
    static List<Map<String, List<String>>> ofMade(String operation, String action, String made,
                                                  Map<String, List<String>> context) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return List.of(context);
        }
        TagOnCreateMembers.MadeTypes types = action.equals(operation) ? entry.made().own() : entry.made().tagged();
        String type = IamConditionContextResolver.resourceType(operation, types.types(), made);
        return type != null && types.types().contains(type) ? withTagsAsOwn(context, types, entry.made())
                : List.of(context);
    }

    /**
     * {@code context} with each of the request's tags in it also as one of the resource's own, once for each of the
     * ways {@link #tagKeys} says.
     */
    private static List<Map<String, List<String>>> withTagsAsOwn(Map<String, List<String>> context,
                                                                 TagOnCreateMembers.MadeTypes types,
                                                                 TagOnCreateMembers.Made made) {
        return tagKeys(types, made).stream().map(keys -> withTagsUnder(keys, context)).distinct().toList();
    }

    /**
     * The condition keys, as prefixes, a request's tags are under as those of what it makes, for each of the ways it is
     * checked: {@code aws:ResourceTag} and the service's own. Where AWS isn't known to give a create those
     * ({@link TagOnCreateMembers.Made#keysGranted}), it is checked both with them and without: a policy's Allow on one
     * doesn't open the create then, and its Deny still applies.
     */
    private static List<List<String>> tagKeys(TagOnCreateMembers.MadeTypes types, TagOnCreateMembers.Made made) {
        List<String> aws = List.of(RESOURCE_TAG);
        List<String> all = Stream.concat(aws.stream(), types.keys().stream()).toList();
        return made.keysGranted() || types.keys().isEmpty() ? List.of(all) : List.of(aws, all);
    }

    /**
     * {@link #tagKeys(TagOnCreateMembers.MadeTypes, TagOnCreateMembers.Made)} for what {@code operation}, which makes
     * something ({@link #makes(String, boolean, String, List, List, Function)}), is checked on for its own action, or,
     * with {@code tagging}, for its tagging action. The last of the ways has every key.
     */
    static List<List<String>> tagKeys(String operation, boolean tagging) {
        TagOnCreateMembers.Made made = TagOnCreateMembers.of(operation).made();
        return tagKeys(made.of(tagging), made);
    }

    private static Map<String, List<String>> withTagsUnder(List<String> prefixes, Map<String, List<String>> context) {
        String tag = TagOnCreateMembers.RequestTagNames.AWS.tag();
        Map<String, List<String>> own = new HashMap<>(context);
        context.forEach((key, value) -> {
            if (key.startsWith(tag)) {
                prefixes.forEach(prefix -> own.put(prefix + key.substring(tag.length()), value));
            }
        });
        return own;
    }

    /**
     * {@code checks} with, on each resource, only the keys for the request's tags its type takes: the Service Reference
     * lists {@code aws:RequestTag} and {@code aws:TagKeys} for some types of these operations alone
     * ({@link TagOnCreateMembers.Entry#requestTagTypes}), as the IAM User Guide says a key may be supported "with an
     * action and a specific resource". A resource of none of the types, such as {@code *}, may be one that takes them
     * or one that doesn't, so it is checked both ways. Where no resource checked with tags is of a type that takes
     * them, the one that does isn't among those the request table gives (the endpoint Comprehend's CreateEndpoint
     * makes), so every resource keeps them: a policy's condition on them holds somewhere.
     */
    private static List<OwnCheck> taken(String namespace, Map<String, Set<String>> types, List<OwnCheck> checks) {
        if (checks.stream().filter(check -> !check.requestTags().isEmpty())
                .allMatch(check -> noneTaken(namespace, types, check.resources()))) {
            return checks;
        }
        return byContexts(checks, (check, resource) -> {
            String type = IamConditionContextResolver.resourceType(namespace, resource);
            return taken(type == null ? null : types.get(type), check.requestTags());
        });
    }

    /** {@code requestTags} with {@code keys} alone of the keys for a request's tags, both ways where those are null. */
    private static List<Map<String, List<String>>> taken(Set<String> keys,
                                                         List<Map<String, List<String>>> requestTags) {
        Set<Map<String, List<String>>> contexts = new LinkedHashSet<>(keys == null ? requestTags : List.of());
        requestTags.forEach(tags -> contexts.add(onlyTaken(tags, keys == null ? Set.of() : keys)));
        return contexts.stream().allMatch(Map::isEmpty) ? List.of() : List.copyOf(contexts);
    }

    /** Whether every one of {@code resources} is of a type that takes no key for the request's tags. */
    private static boolean noneTaken(String namespace, Map<String, Set<String>> types, List<String> resources) {
        return resources.stream().allMatch(resource -> {
            String type = IamConditionContextResolver.resourceType(namespace, resource);
            return type != null && types.containsKey(type) && types.get(type).isEmpty();
        });
    }

    /**
     * The keys for the request's tags that {@code resource}, one of the {@code resources} the own action of
     * {@code operation} is checked on, doesn't take, {@code aws:RequestTag/} as a prefix, for each of the ways it is
     * checked: one, or two for a resource of no type the table knows ({@link #taken(String, Map, List)}).
     */
    static List<Set<String>> tagKeysNotTaken(String operation, String resource, List<String> resources) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        String namespace = operation.substring(0, operation.indexOf(':'));
        if (entry == null || entry.requestTagTypes().isEmpty()
                || noneTaken(namespace, entry.requestTagTypes(), resources)) {
            return List.of(Set.of());
        }
        TagOnCreateMembers.RequestTagNames names = TagOnCreateMembers.RequestTagNames.AWS;
        Set<String> all = Set.of(names.tag(), names.keys());
        String type = IamConditionContextResolver.resourceType(namespace, resource);
        Set<String> taken = type == null ? null : entry.requestTagTypes().get(type);
        return taken == null ? List.of(Set.of(), all) : List.of(all.stream().filter(key -> !taken.contains(key))
                .collect(Collectors.toUnmodifiableSet()));
    }

    /** {@code tags} without the keys for a request's tags that {@code keys} doesn't have. */
    private static Map<String, List<String>> onlyTaken(Map<String, List<String>> tags, Set<String> keys) {
        TagOnCreateMembers.RequestTagNames names = TagOnCreateMembers.RequestTagNames.AWS;
        Map<String, List<String>> taken = new HashMap<>(tags);
        taken.keySet().removeIf(key -> key.startsWith(names.tag()) && !keys.contains(names.tag())
                || key.equals(names.keys()) && !keys.contains(names.keys()));
        return taken;
    }

    private static List<OwnCheck> placedChecks(Tagging tagging, String operation, String partition, String region,
                                               String accountId, List<String> resources, List<String> created,
                                               List<Set<String>> entries) {
        if (!tagging.madeTagKeys().isEmpty()) {
            return madeChecks(tagging, resources, created, entries);
        }
        Map<String, String> arns = TagOnCreateMembers.table().resourceArns()
                .getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of());
        Map<String, List<TagSet>> byType = new LinkedHashMap<>();
        for (TagSet set : tagging.checked()) {
            if (set.resourceType() != null && arns.containsKey(set.resourceType())) {
                byType.computeIfAbsent(set.resourceType(), ignored -> new ArrayList<>()).add(set);
            }
        }
        if (byType.isEmpty()) {
            return List.of(new OwnCheck(resources, requestTagContexts(tagging)));
        }
        List<OwnCheck> checks = new ArrayList<>();
        Set<String> typed = new LinkedHashSet<>();
        byType.forEach((type, sets) -> {
            String arn = TagOnCreateMembers.placed(arns.get(type), partition, region, accountId);
            Pattern ofType = Pattern.compile(Pattern.quote(arn).replace("*", "\\E.*\\Q"));
            List<String> matching = resources.stream().filter(resource -> ofType.matcher(resource).matches()).toList();
            typed.addAll(matching);
            List<Map<String, List<String>>> contexts = new ArrayList<>();
            if (tagging.sets().stream().noneMatch(set -> type.equals(set.resourceType()))) {
                // The request sends none of this type's tags as an SDK does, so a create requiring a tag lacks it.
                contexts.add(new HashMap<>());
            }
            sets.forEach(set -> contexts.add(requestTagContext(tagging, tagging.ownTagKeys(), set)));
            checks.add(new OwnCheck(matching.isEmpty() ? List.of(arn) : matching, contexts));
        });
        Set<String> made = new HashSet<>(created);
        made.addAll(RequestResources.madeBeside(operation, resources, partition, region, accountId));
        List<String> untagged = resources.stream()
                .filter(resource -> !typed.contains(resource) && made.contains(resource)).toList();
        if (!untagged.isEmpty()) {
            checks.add(new OwnCheck(untagged, List.of()));
        }
        List<String> rest = resources.stream()
                .filter(resource -> !typed.contains(resource) && !untagged.contains(resource)).toList();
        if (!rest.isEmpty()) {
            checks.add(new OwnCheck(rest, requestTagContexts(tagging)));
            return checks;
        }
        // Every resource is of a type a set names, or made with none: a set naming none, and the keys a request
        // removes, go on each.
        List<Map<String, List<String>>> untyped = new ArrayList<>();
        tagging.checked().stream().filter(set -> !byType.containsKey(set.resourceType()))
                .forEach(set -> untyped.add(requestTagContext(tagging, tagging.ownTagKeys(), set)));
        tagging.tagKeys().forEach(keys -> untyped.add(new HashMap<>(Map.of(tagging.names().keys(), keys))));
        if (!untyped.isEmpty()) {
            checks.add(new OwnCheck(resources, untyped));
        }
        return checks;
    }

    /**
     * As {@link #ownChecks}, for an operation whose resources take their own tags from the request that makes them
     * ({@link Tagging#madeTagKeys}): each resource apart, one the request makes with the tags it gives it as its own
     * ({@code aws:ResourceTag/<key>}) besides as the request's. A StartChangeSet's condition on {@code aws:ResourceTag}
     * "must match both the tag on the newly created entity and the tag on the newly created change set". What the
     * request makes whichever its entries are ({@code created}, the change set) gets the tags the whole request gives,
     * and what an entry makes, whose id is open, that entry's: {@code entries} gives what each names. A resource an
     * entry names that is there already keeps the tags its service holds, and one made with no tags has none. Tags the
     * request sends under another spelling than an SDK's alone may not be read, so each is checked without them too.
     */
    private static List<OwnCheck> madeChecks(Tagging tagging, List<String> resources, List<String> created,
                                             List<Set<String>> entries) {
        List<TagSet> whole = tagging.checked().stream().filter(set -> set.entry() == null).toList();
        List<OwnCheck> checks = new ArrayList<>();
        for (String resource : resources) {
            Set<Map<String, List<String>>> contexts = new LinkedHashSet<>();
            if (created.contains(resource)) {
                if (mayBeUnread(tagging, whole)) {
                    contexts.add(new HashMap<>());
                }
                whole.forEach(set -> contexts.add(madeContext(tagging, set, set)));
            } else {
                for (int entry = 0; entry < entries.size(); entry++) {
                    if (entries.get(entry).contains(resource)) {
                        for (List<TagSet> request : readings(tagging, whole)) {
                            for (List<TagSet> own : readings(tagging, ofEntry(tagging, entry))) {
                                contexts.addAll(entryContexts(tagging, request, own, madeByEntry(resource)));
                            }
                        }
                    }
                }
                if (contexts.isEmpty()) {
                    // Not read as an entry's: with every set of the request, none of them as its own.
                    contexts.addAll(requestTagContexts(tagging));
                }
            }
            checks.add(new OwnCheck(List.of(resource), List.copyOf(contexts)));
        }
        return checks;
    }

    private static List<TagSet> ofEntry(Tagging tagging, Integer entry) {
        return tagging.checked().stream().filter(set -> entry.equals(set.entry())).toList();
    }

    /** Whether {@code sets} are sent, but none of them as an SDK sends them, so the handler may not read any. */
    private static boolean mayBeUnread(Tagging tagging, List<TagSet> sets) {
        return !sets.isEmpty() && sets.stream().noneMatch(tagging.sets()::contains);
    }

    /** {@code sets} and, where the handler may not read any ({@link #mayBeUnread}), no set. */
    private static List<List<TagSet>> readings(Tagging tagging, List<TagSet> sets) {
        return mayBeUnread(tagging, sets) ? List.of(List.of(), sets) : List.of(sets);
    }

    /** Whether an entry's resource is one it makes, its id open. */
    private static boolean madeByEntry(String resource) {
        return resource.endsWith("*");
    }

    /** An entry's own tags, and the whole request's, each with the entry's as those of the resource it makes. */
    private static Set<Map<String, List<String>>> entryContexts(Tagging tagging, List<TagSet> whole, List<TagSet> own,
                                                                boolean made) {
        Set<Map<String, List<String>>> contexts = new LinkedHashSet<>();
        TagSet none = new TagSet(null, Map.of());
        own.forEach(set -> contexts.add(madeContext(tagging, set, made ? set : none)));
        for (TagSet set : whole) {
            (made && !own.isEmpty() ? own : List.of(none)).forEach(its -> contexts.add(madeContext(tagging, set, its)));
        }
        if (contexts.isEmpty()) {
            contexts.add(new HashMap<>());
        }
        return contexts;
    }

    /** {@code request}'s tags as the request's, and {@code resource}'s as those of the resource it makes. */
    private static Map<String, List<String>> madeContext(Tagging tagging, TagSet request, TagSet resource) {
        Map<String, List<String>> context = requestTagContext(tagging, tagging.ownTagKeys(), request);
        context.putAll(madeKeys(tagging.madeTagKeys(), resource));
        return context;
    }

    /** {@code resource}'s tags as those of the resource the request makes with them, under each of {@code prefixes}. */
    private static Map<String, List<String>> madeKeys(List<String> prefixes, TagSet resource) {
        Map<String, List<String>> keys = new HashMap<>();
        prefixes.forEach(prefix -> resource.tags().forEach((key, value) ->
                keys.put(prefix + key, List.of(value))));
        return keys;
    }

    /** A check of a tagging action for one set of tags: the resources it goes to and its condition keys. */
    record TagCheck(List<String> resources, Map<String, List<String>> context) {
    }

    /**
     * {@code tagAction} for each of {@code sets}, as the filter and a state machine's task check it: on the resources
     * each set goes to ({@link #resources}) and with its condition keys ({@link #conditionContext}). A create normally
     * checks tagging on the resources it makes. Use the operation's own resources when AWS checks tagging
     * there ({@link Tagging#onOperation}) or when the request names no created resources, and the ARN the table gives
     * where AWS checks it on that ({@link TagOnCreateMembers.TaggedOn}). An entry's tags go to what
     * that entry names, which {@code entries} gives for each. A resource made with the tags has them as its own where
     * the operation's do ({@link #madeChecks}), unless {@code held} says it is there already. Tags under a spelling the
     * handler may not read may not be stored, so those are checked both as the resource's own and not.
     */
    static List<TagCheck> checks(Tagging tagging, String operation, String tagAction, List<TagSet> sets,
                                 List<String> created, List<String> resources, List<Set<String>> entries,
                                 String partition, String region, String accountId,
                                 Function<String, Optional<Boolean>> held) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        TagOnCreateMembers.TaggedOn on = TagOnCreateMembers.taggedOn(operation).orElse(null);
        List<String> targets = on != null ? List.of(on.in(partition, region, accountId))
                : tagging.onOperation() || created.isEmpty() ? resources : created;
        List<TagCheck> checks = new ArrayList<>();
        for (TagSet set : sets) {
            boolean maybeStored = tagging.otherSpellings().contains(set);
            if (!tagging.madeTagKeys().isEmpty()) {
                List<String> tagged = set.entry() == null ? targets : set.entry() >= entries.size() ? resources
                        : entries.get(set.entry()).stream().filter(resource -> !created.contains(resource)).toList();
                for (String resource : tagged) {
                    Map<String, List<String>> context = conditionContext(tagging, tagAction, set, operation);
                    if (created.contains(resource) || madeByEntry(resource)) {
                        if (maybeStored) {
                            checks.add(new TagCheck(List.of(resource), new HashMap<>(context)));
                        }
                        context.putAll(madeKeys(tagging.madeTagKeys(), set));
                    }
                    checks.add(new TagCheck(List.of(resource), context));
                }
                continue;
            }
            Map<String, List<String>> context = conditionContext(tagging, tagAction, set, operation);
            List<String> tagged = resources(tagging, operation, set, partition, region, accountId, targets);
            if (on != null) {
                if (maybeStored) {
                    checks.add(new TagCheck(tagged, new HashMap<>(context)));
                }
                context.putAll(madeKeys(on.tagKeys(), set));
            }
            if (entry == null || entry.made().tagged().types().isEmpty()) {
                checks.add(new TagCheck(tagged, context));
                continue;
            }
            if (maybeStored) {
                checks.add(new TagCheck(tagged, context));
            }
            byContexts(List.of(new OwnCheck(tagged, List.of(context))), (check, resource) -> asMade(operation,
                    entry.made().tagged(), entry.made(), false, resource, tagged, created, check.requestTags(), held))
                    .forEach(check -> check.requestTags().forEach(each ->
                            checks.add(new TagCheck(check.resources(), each))));
        }
        return checks;
    }

    /**
     * The resources a set of tags goes to for {@code tagging}'s actions: {@code *} where AWS grants them on any
     * resource ({@link Tagging#anyResource}), as the Aurora User Guide grants the two a data group's create needs;
     * for a tag specification's, the ARN the table gives its type, in the request's partition, Region and account, as
     * AWS checks the tagging action on the resource being tagged; otherwise {@code resources}, the ones the operation
     * itself is checked on.
     */
    static List<String> resources(Tagging tagging, String operation, TagSet set, String partition, String region,
                                  String accountId, List<String> resources) {
        if (tagging.anyResource()) {
            return List.of("*");
        }
        return resources(operation, set, partition, region, accountId, resources);
    }

    static List<String> resources(String operation, TagSet set, String partition, String region, String accountId,
                                  List<String> resources) {
        AppConfigResourceType createdType = switch (operation) {
            case "appconfig:CreateApplication" -> AppConfigResourceType.APPLICATION;
            case "appconfig:CreateDeploymentStrategy" -> AppConfigResourceType.DEPLOYMENT_STRATEGY;
            case null, default -> null;
        };
        if (createdType != null) {
            return List.of(new AwsArnUtils.Arn(partition, "appconfig", region, accountId,
                    createdType.resource("*")).toString());
        }
        if (set.resourceType() == null
                || ("ec2:CreatePlacementGroup".equals(operation) && Ec2ResourceType.PLACEMENT_GROUP.stem().equals(set.resourceType()))) {
            return resources;
        }
        String arn = TagOnCreateMembers.table().resourceArns()
                .getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of()).get(set.resourceType());
        return arn == null ? resources : List.of(TagOnCreateMembers.placed(arn, partition, region, accountId));
    }
}
