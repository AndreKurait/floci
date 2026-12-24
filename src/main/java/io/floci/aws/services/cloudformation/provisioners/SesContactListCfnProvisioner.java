package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesContactService;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Topic;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Provisions the contact list of an account, which has at most one in a Region. */
@ApplicationScoped
public class SesContactListCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String CONTACT_LIST = "AWS::SES::ContactList";
    private static final int NAME_MAX = 64;

    private final SesContactService contacts;
    private final RegionResolver regionResolver;

    @Inject
    public SesContactListCfnProvisioner(SesContactService contacts, RegionResolver regionResolver) {
        this.contacts = contacts;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CONTACT_LIST);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(CONTACT_LIST, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        String description = text(values, "Description");
        List<Topic> topics = topics(values.path("Topics"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            String declared = text(values, "ContactListName");
            String name = declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            contacts.createContactList(name, description, topics == null ? List.of() : topics, listed(tags), region);
            r.setPhysicalId(name);
        } else {
            String name = r.getPhysicalId();
            change(r, name, tags, ctx,
                    () -> contacts.updateContactList(name, description, description != null, topics, region));
        }
        settle(r, tags, digest);
    }

    /** The topics of a template or of a list, which name their members alike; null where there are none given. */
    private static List<Topic> topics(JsonNode topics) {
        return topics.isArray() ? topics.valueStream().map(topic -> MAPPER.convertValue(topic, Topic.class)).toList()
                : null;
    }

    private static List<Tag> listed(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> new Tag(tag.getKey(), tag.getValue())).toList();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> contacts.deleteContactList(physicalId, region),
                "NotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return contacts.getContactList(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        List<Topic> topics = topics(held.path("Topics"));
        contacts.updateContactList(physicalId, text(held, "Description"), true, topics == null ? List.of() : topics,
                region);
    }

    @Override
    Map<String, String> heldTags(String name, String region) {
        return contacts.storedTags(name, region, regionResolver.getAccountId()).stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    @Override
    void tag(String name, Map<String, String> tags, String region) {
        contacts.tag(name, region, listed(tags));
    }

    @Override
    void untag(String name, List<String> keys, String region) {
        contacts.untag(name, region, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
