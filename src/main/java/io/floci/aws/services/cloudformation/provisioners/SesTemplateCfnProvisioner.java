package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesResourceType;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesTemplateService;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Provisions {@code AWS::SES::Template}; {@code Ref} and {@code Id} are the template's name. */
@ApplicationScoped
public class SesTemplateCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SES::Template";
    private static final String SNAPSHOT_ATTR = "__FlociSesTemplateUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociSesTemplateTagKeys";
    private static final int NAME_MAX = 64;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SesTemplateService templates;
    private final SesService ses;

    @Inject
    public SesTemplateCfnProvisioner(SesTemplateService templates, SesService ses) {
        this.templates = templates;
        this.ses = ses;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        JsonNode parts = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get("Template"));
        if (parts == null) {
            parts = MAPPER.createObjectNode();
        }
        ProvisionContext.NamedChange name = ctx.changes(TYPE, props, CfnRollback.snapshotText(parts, "TemplateName"),
                r.getLogicalId(), NAME_MAX, false, UnaryOperator.identity(), stub);
        boolean update = ctx.isUpdate() && !stub && !name.replaces();
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        EmailTemplate template = new EmailTemplate(name.name(), CfnRollback.snapshotText(parts, "SubjectPart"),
                CfnRollback.snapshotText(parts, "TextPart"), CfnRollback.snapshotText(parts, "HtmlPart"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            update(r, template, ctx.leaves(TYPE, props, "Template"), tags, ctx);
        } else {
            ctx.requireCreate(r, props);
            template.setTags(tagList(tags));
            templates.createTemplate(template, ctx.region(), ctx.accountId());
            r.setPhysicalId(name.name());
            r.getAttributes().put("Id", name.name());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private void update(StackResource r, EmailTemplate template, boolean leavesTemplate, Map<String, String> tags,
                        ProvisionContext ctx) {
        String region = ctx.region();
        String name = template.getTemplateName();
        String arn = AwsArnUtils.Arn.of("ses", region, ctx.accountId(), SesResourceType.TEMPLATE.resource(name))
                .toString();
        EmailTemplate held = templates.getTemplate(name, region);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("arn", arn).put("region", region)
                .put("subject", held.getSubject()).put("text", held.getTextPart()).put("html", held.getHtmlPart());
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), tagMap(held.getTags()));
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            if (!leavesTemplate) {
                templates.updateTemplate(template, region);
            }
            if (!ctx.leavesTags(r)) {
                retag(arn, region, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
        });
    }

    private void undo(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        if (!CfnRollback.takeTagsAlone(before)) {
            templates.updateTemplate(new EmailTemplate(r.getPhysicalId(), CfnRollback.snapshotText(before, "subject"),
                    CfnRollback.snapshotText(before, "text"), CfnRollback.snapshotText(before, "html")), region);
        }
        retag(CfnRollback.snapshotText(before, "arn"), region, CfnRollback.snapshotTagKeys(before),
                CfnRollback.snapshotTags(before));
        r.getAttributes().put(TAG_KEYS_ATTR, before.path("ownedTagKeys").toString());
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void retag(String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(tagMap(ses.listResourceTags(arn, region)), managed, tags,
                keys -> ses.untagResource(arn, region, keys),
                changed -> ses.tagResource(arn, region, tagList(changed)));
    }

    private static Map<String, String> tagMap(List<Tag> tags) {
        Map<String, String> map = new LinkedHashMap<>();
        tags.forEach(tag -> map.put(tag.key(), tag.value()));
        return map;
    }

    private static List<Tag> tagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> new Tag(tag.getKey(), tag.getValue())).toList();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("SES template", physicalId, () -> ses.deleteTemplate(physicalId, region),
                "TemplateDoesNotExist");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undo(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
