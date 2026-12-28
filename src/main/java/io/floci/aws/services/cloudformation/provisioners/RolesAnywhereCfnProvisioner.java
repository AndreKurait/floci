package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rolesanywhere.RolesAnywhereService;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IAM Roles Anywhere's trust anchors, profiles and certificate revocation lists, whose physical ID is their ID. Every
 * request is asked for when it is made: the tables' rows for tags name a resource by its ID, not by its ARN, and an
 * attribute has the ARN of its alias, on which no policy decides.
 */
@ApplicationScoped
public class RolesAnywhereCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TRUST_ANCHOR = "AWS::RolesAnywhere::TrustAnchor";
    private static final String PROFILE = "AWS::RolesAnywhere::Profile";
    private static final String CRL = "AWS::RolesAnywhere::CRL";
    private static final String CONFIGURED_BY_DEFAULT = ServicePrincipals.of("rolesanywhere");
    private static final String PEM_START = "-----BEGIN ";

    /** What the requests about one type are named after, and the properties its update request takes. */
    private record Kind(String create, String noun, String id, String arn, List<String> updated,
                        List<String> onlyCreated) {
    }

    private static final Map<String, Kind> KINDS = Map.of(
            TRUST_ANCHOR, new Kind("CreateTrustAnchor", "TrustAnchor", "trustAnchorId", "trustAnchorArn",
                    List.of("Name", "Source", "CrlDpRevocationEnabled", "AliasName"),
                    List.of("Enabled", "NotificationSettings")),
            PROFILE, new Kind("CreateProfile", "Profile", "profileId", "profileArn",
                    List.of("Name", "SessionPolicy", "RoleArns", "ManagedPolicyArns", "DurationSeconds",
                            "AcceptRoleSessionName", "AliasName"),
                    List.of("Enabled", "RequireInstanceProperties")),
            CRL, new Kind("ImportCrl", "Crl", "crlId", "crlArn", List.of("Name", "CrlData", "AliasName"),
                    List.of("Enabled", "TrustAnchorArn")));

    /** One request of the service that changes a resource, by its operation's name. */
    private record Step(String operation, ObjectNode body) {
    }

    private final RolesAnywhereService rolesAnywhere;
    private final CfnResourceAccess access;

    @Inject
    public RolesAnywhereCfnProvisioner(RolesAnywhereService rolesAnywhere, CfnResourceAccess access) {
        this.rolesAnywhere = rolesAnywhere;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return KINDS.keySet();
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Kind kind = KINDS.get(r.getResourceType());
        if (creates) {
            create(r, kind, values, tags, ctx.region());
        } else {
            update(r, kind, props, values, tags, ctx);
        }
        publish(r, kind, ctx.region());
        settle(r, tags, digest);
    }

    private void create(StackResource r, Kind kind, JsonNode values, Map<String, String> tags, String region) {
        ObjectNode request = request(values, kind.updated());
        request.setAll(request(values, kind.onlyCreated()));
        if (!tags.isEmpty()) {
            request.set("tags", tagList(tags));
        }
        require(kind.create(), request, region);
        r.setPhysicalId(switch (r.getResourceType()) {
            case TRUST_ANCHOR -> rolesAnywhere.createTrustAnchor(request, region).getTrustAnchorId();
            case PROFILE -> rolesAnywhere.createProfile(request, region).getProfileId();
            default -> rolesAnywhere.importCrl(request, region).getCrlId();
        });
        for (Map.Entry<String, JsonNode> mapping : mappings(values).entrySet()) {
            Step step = putMapping(named(kind, r.getPhysicalId()), mapping.getKey(), mapping.getValue());
            require(step.operation(), step.body(), region);
            send(r.getPhysicalId(), step, region);
        }
    }

    private void update(StackResource r, Kind kind, JsonNode props, JsonNode wanted, Map<String, String> tags,
                        ProvisionContext ctx) {
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode values = ctx.written(r.getResourceType(), props, wanted);
        String region = ctx.region();
        String id = r.getPhysicalId();
        ObjectNode before = stored(r.getResourceType(), id, region);
        if (values.hasNonNull("TrustAnchorArn")
                && !text(values, "TrustAnchorArn").equals(text(before, "trustAnchorArn"))) {
            throw new AwsException("ValidationException", "TrustAnchorArn cannot be changed: UpdateCrl takes no trust "
                    + "anchor. Import the CRL as another resource.", 400);
        }
        ObjectNode after = before.deepCopy();
        after.setAll(request(values, kind.updated()));
        if (values.hasNonNull("Enabled")) {
            after.set("enabled", values.get("Enabled"));
        }
        JsonNode prior = ctx.priorProperties() == null ? MAPPER.createObjectNode()
                : ctx.written(r.getResourceType(), props, CfnPropertyTypes.readValidated(r.getResourceType(),
                        ctx.priorProperties(), ctx.priorEngine()));
        if (kind.updated().contains("RoleArns")) {
            changeMappings(after, mappings(prior), mappings(values));
        }
        changeNotifications(after, prior, values, ctx.accountId());
        List<Step> steps = steps(kind, id, before, after);
        steps.forEach(step -> require(step.operation(), step.body(), region));
        change(r, text(before, kind.arn()), tags, ctx, () -> steps.forEach(step -> send(id, step, region)));
    }

    /** The mappings of {@code declared} replace those of their fields, and the fields only {@code prior} has go. */
    private static void changeMappings(ObjectNode after, Map<String, JsonNode> prior, Map<String, JsonNode> declared) {
        Map<String, JsonNode> mappings = byField(after);
        prior.keySet().stream().filter(field -> !declared.containsKey(field)).forEach(mappings::remove);
        mappings.putAll(declared);
        ArrayNode list = after.putArray("attributeMappings");
        mappings.forEach((field, rules) -> list.addObject().put("certificateField", field).set("mappingRules", rules));
    }

    /** The settings of {@code values} replace those of their events, and those only {@code prior} has are reset. */
    private static void changeNotifications(ObjectNode after, JsonNode prior, JsonNode values, String account) {
        Map<String, JsonNode> settings = byEvent(after.path("notificationSettings"));
        Map<String, JsonNode> declared = byEvent(settings(values, account));
        byEvent(settings(prior, account)).forEach((event, setting) -> {
            if (!declared.containsKey(event)) {
                settings.put(event, ((ObjectNode) setting).put("configuredBy", CONFIGURED_BY_DEFAULT));
            }
        });
        settings.putAll(declared);
        if (!settings.isEmpty()) {
            settings.values().forEach(after.putArray("notificationSettings")::add);
        }
    }

    /** The settings of {@code values} as the service keeps them. */
    private static ArrayNode settings(JsonNode values, String account) {
        ArrayNode settings = MAPPER.createArrayNode();
        for (JsonNode declared : values.path("NotificationSettings")) {
            ObjectNode setting = settings.addObject().put("enabled", flag(declared, "Enabled"))
                    .put("event", text(declared, "Event"));
            if (declared.hasNonNull("Threshold")) {
                setting.put("threshold", number(declared, "Threshold"));
            }
            setting.put("channel", declared.hasNonNull("Channel") ? text(declared, "Channel") : "ALL")
                    .put("configuredBy", account);
        }
        return settings;
    }

    private static Map<String, JsonNode> byEvent(JsonNode settings) {
        Map<String, JsonNode> byEvent = new LinkedHashMap<>();
        settings.forEach(setting -> byEvent.put(text(setting, "event") + " " + text(setting, "channel"), setting));
        return byEvent;
    }

    /** The rules of each certificate field that {@code values} maps, those of a field given twice together. */
    private static Map<String, JsonNode> mappings(JsonNode values) {
        Map<String, Set<String>> specifiers = new LinkedHashMap<>();
        for (JsonNode mapping : values.path("AttributeMappings")) {
            Set<String> ofField = specifiers.computeIfAbsent(text(mapping, "CertificateField"),
                    field -> new LinkedHashSet<>());
            mapping.path("MappingRules").forEach(rule -> ofField.add(text(rule, "Specifier")));
        }
        Map<String, JsonNode> mappings = new LinkedHashMap<>();
        specifiers.forEach((field, ofField) -> {
            ArrayNode rules = MAPPER.createArrayNode();
            ofField.forEach(specifier -> rules.addObject().put("specifier", specifier));
            mappings.put(field, rules);
        });
        return mappings;
    }

    private static Map<String, JsonNode> byField(JsonNode stored) {
        Map<String, JsonNode> byField = new LinkedHashMap<>();
        stored.path("attributeMappings").forEach(mapping ->
                byField.put(text(mapping, "certificateField"), mapping.path("mappingRules")));
        return byField;
    }

    /** The requests that make the resource {@code after} of the one that is {@code before}. */
    private static List<Step> steps(Kind kind, String id, JsonNode before, JsonNode after) {
        List<Step> steps = new ArrayList<>();
        ObjectNode update = named(kind, id);
        for (String property : kind.updated()) {
            String member = ApiShapeConverter.lowerFirst(property);
            if (!after.path(member).equals(before.path(member))) {
                update.set(member, after.path(member).isMissingNode() ? MAPPER.nullNode() : after.get(member));
            }
        }
        if (update.size() > 1) {
            steps.add(new Step("Update" + kind.noun(), update));
        }
        boolean enabled = after.path("enabled").asBoolean();
        if (enabled != before.path("enabled").asBoolean()) {
            steps.add(new Step((enabled ? "Enable" : "Disable") + kind.noun(), named(kind, id)));
        }
        Map<String, JsonNode> mapped = byField(before);
        byField(after).forEach((field, rules) -> {
            if (!rules.equals(mapped.remove(field))) {
                steps.add(putMapping(named(kind, id), field, rules));
            }
        });
        mapped.keySet().forEach(field -> steps.add(new Step("DeleteAttributeMapping",
                named(kind, id).put("certificateField", field))));
        ArrayNode put = MAPPER.createArrayNode();
        ArrayNode reset = MAPPER.createArrayNode();
        Map<String, JsonNode> configured = byEvent(before.path("notificationSettings"));
        byEvent(after.path("notificationSettings")).forEach((event, setting) -> {
            if (CONFIGURED_BY_DEFAULT.equals(text(setting, "configuredBy"))) {
                if (!CONFIGURED_BY_DEFAULT.equals(text(configured.getOrDefault(event, setting), "configuredBy"))) {
                    reset.addObject().put("event", text(setting, "event")).put("channel", text(setting, "channel"));
                }
            } else if (!setting.equals(configured.get(event))) {
                put.add(((ObjectNode) setting.deepCopy()).without("configuredBy"));
            }
        });
        if (!put.isEmpty()) {
            steps.add(new Step("PutNotificationSettings", named(kind, id).set("notificationSettings", put)));
        }
        if (!reset.isEmpty()) {
            steps.add(new Step("ResetNotificationSettings", named(kind, id).set("notificationSettingKeys", reset)));
        }
        return steps;
    }

    private static Step putMapping(ObjectNode named, String field, JsonNode rules) {
        return new Step("PutAttributeMapping", named.put("certificateField", field).set("mappingRules", rules));
    }

    private void send(String id, Step step, String region) {
        ObjectNode body = step.body();
        switch (step.operation()) {
            case "UpdateTrustAnchor" -> rolesAnywhere.updateTrustAnchor(id, body, region);
            case "EnableTrustAnchor" -> rolesAnywhere.enableTrustAnchor(id, region);
            case "DisableTrustAnchor" -> rolesAnywhere.disableTrustAnchor(id, region);
            case "PutNotificationSettings" -> rolesAnywhere.putNotificationSettings(body, region);
            case "ResetNotificationSettings" -> rolesAnywhere.resetNotificationSettings(body, region);
            case "UpdateProfile" -> rolesAnywhere.updateProfile(id, body, region);
            case "EnableProfile" -> rolesAnywhere.enableProfile(id, region);
            case "DisableProfile" -> rolesAnywhere.disableProfile(id, region);
            case "PutAttributeMapping" -> rolesAnywhere.putAttributeMapping(id, body, region);
            case "DeleteAttributeMapping" ->
                    rolesAnywhere.deleteAttributeMapping(id, text(body, "certificateField"), List.of(), region);
            case "UpdateCrl" -> rolesAnywhere.updateCrl(id, body, region);
            case "EnableCrl" -> rolesAnywhere.enableCrl(id, region);
            case "DisableCrl" -> rolesAnywhere.disableCrl(id, region);
            default -> throw new IllegalArgumentException("Unhandled operation " + step.operation());
        }
    }

    /** The properties {@code names} of {@code values} as members of a request. */
    private static ObjectNode request(JsonNode values, List<String> names) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(take(values, names.toArray(String[]::new)),
                ApiShapeConverter.OMIT_NULL_PROPERTIES);
        if (request.has("durationSeconds")) {
            request.put("durationSeconds", number(values, "DurationSeconds"));
        }
        String crl = text(request, "crlData");
        if (crl != null && crl.startsWith(PEM_START)) {
            request.put("crlData", Base64.getEncoder().encodeToString(crl.getBytes(StandardCharsets.UTF_8)));
        }
        return request;
    }

    private static ObjectNode named(Kind kind, String id) {
        return MAPPER.createObjectNode().put(kind.id(), id);
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("key", key).put("value", value));
        return list;
    }

    private void require(String operation, ObjectNode body, String region) {
        access.require("rolesanywhere:" + operation, body, region);
    }

    private void publish(StackResource r, Kind kind, String region) {
        ObjectNode made = stored(r.getResourceType(), r.getPhysicalId(), region);
        switch (r.getResourceType()) {
            case TRUST_ANCHOR -> {
                r.getAttributes().put("TrustAnchorId", r.getPhysicalId());
                r.getAttributes().put("TrustAnchorArn", text(made, kind.arn()));
            }
            case PROFILE -> {
                r.getAttributes().put("ProfileId", r.getPhysicalId());
                r.getAttributes().put("ProfileArn", text(made, kind.arn()));
            }
            case CRL -> r.getAttributes().put("CrlId", r.getPhysicalId());
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        if (made.hasNonNull("aliasArn")) {
            r.getAttributes().put("AliasArn", text(made, "aliasArn"));
        } else {
            r.getAttributes().remove("AliasArn");
        }
    }

    /** The resource as the service keeps it, but for its tags and the members it has no value for. */
    private ObjectNode stored(String resourceType, String id, String region) {
        ObjectNode resource = MAPPER.valueToTree(switch (resourceType) {
            case TRUST_ANCHOR -> rolesAnywhere.getTrustAnchor(id, region);
            case PROFILE -> rolesAnywhere.getProfile(id, region);
            default -> rolesAnywhere.getCrl(id, region);
        });
        return (ObjectNode) ApiShapeConverter.convert(resource.without("tags"),
                ApiShapeConverter.OMIT_NULL_PROPERTIES);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return stored(resourceType, physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Kind kind = KINDS.get(resourceType);
        for (Step step : steps(kind, physicalId, stored(resourceType, physicalId, region), held)) {
            // A rollback passes no role anew: the profile had these when the update began.
            require(step.operation(), step.body().without("roleArns"), region);
        }
        switch (resourceType) {
            case TRUST_ANCHOR -> rolesAnywhere.restoreTrustAnchor(MAPPER.convertValue(held, TrustAnchor.class), region);
            case PROFILE -> rolesAnywhere.restoreProfile(MAPPER.convertValue(held, Profile.class), region);
            default -> rolesAnywhere.restoreCrl(MAPPER.convertValue(held, Crl.class), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return rolesAnywhere.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ArrayNode list = tagList(tags);
        require("TagResource", MAPPER.createObjectNode().put("resourceArn", arn).set("tags", list), region);
        rolesAnywhere.tagResource(arn, list);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("resourceArn", arn);
        keys.forEach(request.putArray("tagKeys")::add);
        require("UntagResource", request, region);
        rolesAnywhere.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Kind kind = KINDS.get(resourceType);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            stored(resourceType, physicalId, region);
            require("Delete" + kind.noun(), named(kind, physicalId), region);
            switch (resourceType) {
                case TRUST_ANCHOR -> rolesAnywhere.deleteTrustAnchor(physicalId, region);
                case PROFILE -> rolesAnywhere.deleteProfile(physicalId, region);
                default -> rolesAnywhere.deleteCrl(physicalId, region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
