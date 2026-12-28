package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.servicecatalog.ServiceCatalogResourceType;
import io.floci.aws.services.servicecatalog.ServiceCatalogService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::ServiceCatalog::Portfolio}, {@code CloudFormationProduct}, {@code ServiceAction} and
 * {@code TagOption}, whose physical ID is the ID Service Catalog gives them, and {@code PortfolioShare}, whose physical
 * ID is {@code <PortfolioId>|<AccountId>}.
 */
@ApplicationScoped
public class ServiceCatalogCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PORTFOLIO = "AWS::ServiceCatalog::Portfolio";
    private static final String PRODUCT = "AWS::ServiceCatalog::CloudFormationProduct";
    private static final String SHARE = "AWS::ServiceCatalog::PortfolioShare";
    private static final String ACTION = "AWS::ServiceCatalog::ServiceAction";
    private static final String TAG_OPTION = "AWS::ServiceCatalog::TagOption";
    private static final String VERSIONS = "ProvisioningArtifactParameters";

    private final ServiceCatalogService catalog;
    private final CfnResourceAccess access;

    @Inject
    public ServiceCatalogCfnProvisioner(ServiceCatalogService catalog, CfnResourceAccess access) {
        this.catalog = catalog;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PORTFOLIO, PRODUCT, SHARE, ACTION, TAG_OPTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = Map.of();
        switch (r.getResourceType()) {
            case PORTFOLIO -> {
                tags = ctx.resolveTags(props, "Tags");
                ObjectNode request = take(values, "AcceptLanguage", "DisplayName", "ProviderName", "Description");
                if (creates) {
                    r.setPhysicalId(text(catalog.createPortfolio(identified(tagged(request, tags)), ctx.region(),
                            ctx.accountId()), "Id"));
                } else {
                    String id = r.getPhysicalId();
                    change(r, text(catalog.describePortfolio(id), "ARN"), tags, ctx,
                            () -> catalog.updatePortfolio(id, request));
                }
                r.getAttributes().put("Id", r.getPhysicalId());
                r.getAttributes().put("PortfolioName", text(values, "DisplayName"));
            }
            case PRODUCT -> {
                tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    createProduct(r, values, tags, ctx);
                } else {
                    updateProduct(r, props, values, tags, ctx);
                }
                JsonNode product = catalog.describeProduct(r.getPhysicalId());
                r.getAttributes().put("Id", r.getPhysicalId());
                r.getAttributes().put("ProductName", text(product, "Name"));
                r.getAttributes().put("ProvisioningArtifactIds",
                        String.join(",", texts(product, "ProvisioningArtifactIds")));
                r.getAttributes().put("ProvisioningArtifactNames",
                        String.join(",", texts(product, "ProvisioningArtifactNames")));
            }
            case SHARE -> share(r, props, values, creates, ctx);
            case ACTION -> {
                ObjectNode request = take(values, "AcceptLanguage", "Name", "DefinitionType", "Description");
                request.set("Definition", definition(values));
                if (creates) {
                    r.setPhysicalId(text(catalog.createServiceAction(identified(request)), "Id"));
                } else {
                    change(r, null, tags, ctx, () -> catalog.updateServiceAction(r.getPhysicalId(), request));
                }
                r.getAttributes().put("Id", r.getPhysicalId());
            }
            case TAG_OPTION -> {
                if (creates) {
                    r.setPhysicalId(text(catalog.createTagOption(take(values, "Key", "Value", "Active")), "Id"));
                } else {
                    change(r, null, tags, ctx,
                            () -> catalog.updateTagOption(r.getPhysicalId(), take(values, "Active")));
                }
                r.getAttributes().put("Id", r.getPhysicalId());
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private static ObjectNode identified(ObjectNode request) {
        return request.put("IdempotencyToken", UUID.randomUUID().toString());
    }

    private static ObjectNode tagged(ObjectNode request, Map<String, String> tags) {
        tags.forEach((key, value) -> request.withArray("Tags").addObject().put("Key", key).put("Value", value));
        return request;
    }

    private static ObjectNode product(JsonNode values) {
        return take(values, "AcceptLanguage", "Name", "Owner", "Description", "Distributor", "SupportDescription",
                "SupportEmail", "SupportUrl", "SourceConnection");
    }

    /** The product is made with its first version; each other one is a request of its own. */
    private void createProduct(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        JsonNode versions = values.path(VERSIONS);
        if (versions.isEmpty() != values.hasNonNull("SourceConnection")) {
            throw new AwsException("InvalidParametersException",
                    "Specify either ProvisioningArtifactParameters or SourceConnection.", 400);
        }
        String type = text(values, "ProductType");
        ObjectNode request = identified(tagged(product(values), tags))
                .put("ProductType", type == null ? "CLOUD_FORMATION_TEMPLATE" : type);
        if (!versions.isEmpty()) {
            request.set(VERSIONS, versions.get(0));
        }
        r.setPhysicalId(text(catalog.createProduct(request, ctx.region(), ctx.accountId()), "Id"));
        // Each is asked for on the product just made, which a refusal leaves to the rollback of the stack.
        for (int i = 1; i < versions.size(); i++) {
            ObjectNode version = added(r.getPhysicalId(), versions.get(i));
            require("CreateProvisioningArtifact", version, ctx);
            catalog.createProvisioningArtifact(version, ctx.region(), ctx.accountId());
        }
    }

    /** Requires what the direct call {@code action} with {@code request} needs, on the product it names. */
    private void require(String action, ObjectNode request, ProvisionContext ctx) {
        access.require("servicecatalog:" + action, request, ctx.region());
    }

    private static ObjectNode added(String product, JsonNode version) {
        ObjectNode request = identified(MAPPER.createObjectNode().put("ProductId", product));
        request.set("Parameters", version);
        return request;
    }

    /**
     * "Provisioning artifacts are matched by a combination of provisioning artifact template URL and name", says the
     * page of the type: one that matches keeps its ID, unless {@code ReplaceProvisioningArtifacts} is on, and the
     * others of the template before go once the new ones are there. Without the property the product keeps its own.
     */
    private void updateProduct(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                               ProvisionContext ctx) {
        String id = r.getPhysicalId();
        ObjectNode held = catalog.describeProduct(id);
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = ctx.written(PRODUCT, props, values);
        ObjectNode settings = product(written).put("Id", id);
        List.copyOf(settings.propertyNames()).stream()
                .filter(name -> settings.get(name).equals(held.get(name))).filter(name -> !"Id".equals(name))
                .forEach(settings::remove);
        boolean changes = settings.size() > 1;
        if (changes) {
            require("UpdateProduct", settings, ctx);
        }
        boolean replaces = Boolean.TRUE.equals(flag(values, "ReplaceProvisioningArtifacts"));
        // Where they are replaced, any update of the product gives its versions new IDs.
        JsonNode versions = (replaces ? values : written).path(VERSIONS);
        Map<String, JsonNode> before = versionsBefore(held, ctx);
        Set<String> dropped = new LinkedHashSet<>(versions.isEmpty() ? Set.of() : before.keySet());
        List<ObjectNode> made = new ArrayList<>();
        List<ObjectNode> described = new ArrayList<>();
        for (JsonNode version : versions) {
            String kept = replaces ? null : dropped.stream()
                    .filter(artifact -> sameVersion(before.get(artifact), version)).findFirst().orElse(null);
            if (kept == null) {
                made.add(added(id, version));
                continue;
            }
            dropped.remove(kept);
            String description = text(version, "Description");
            if (description != null && !description.equals(text(before.get(kept), "Description"))) {
                described.add(artifact(id, kept).put("Description", description));
            }
        }
        if (!made.isEmpty()) {
            require("CreateProvisioningArtifact", made.getFirst(), ctx);
        }
        if (!described.isEmpty()) {
            require("UpdateProvisioningArtifact", described.getFirst(), ctx);
        }
        if (!dropped.isEmpty()) {
            require("DeleteProvisioningArtifact", artifact(id, dropped.iterator().next()), ctx);
        }
        change(r, text(held, "ARN"), tags, ctx, () -> {
            if (changes) {
                catalog.updateProduct(id, settings);
            }
            made.forEach(request -> catalog.createProvisioningArtifact(request, ctx.region(), ctx.accountId()));
            described.forEach(request -> catalog.updateProvisioningArtifact(id,
                    text(request, "ProvisioningArtifactId"), request));
            dropped.forEach(artifact -> catalog.deleteProvisioningArtifact(id, artifact));
        });
    }

    private static ObjectNode artifact(String product, String artifact) {
        return MAPPER.createObjectNode().put("ProductId", product).put("ProvisioningArtifactId", artifact);
    }

    private static boolean sameVersion(JsonNode one, JsonNode other) {
        return one.path("Info").equals(other.path("Info")) && one.path("Name").equals(other.path("Name"));
    }

    /** The versions of the template before by the ID each has, the first of its name, or the one in its place. */
    private static Map<String, JsonNode> versionsBefore(JsonNode product, ProvisionContext ctx) {
        List<String> ids = texts(product, "ProvisioningArtifactIds");
        List<String> names = texts(product, "ProvisioningArtifactNames");
        Map<String, JsonNode> versions = new LinkedHashMap<>();
        int place = 0;
        for (JsonNode version : CfnPropertyTypes.readValidated(PRODUCT, ctx.priorProperties(), ctx.priorEngine())
                .path(VERSIONS)) {
            String name = text(version, "Name");
            for (int i = 0; i < ids.size(); i++) {
                boolean named = name == null ? i == place : i < names.size() && name.equals(names.get(i));
                if (named && !versions.containsKey(ids.get(i))) {
                    versions.put(ids.get(i), version);
                    break;
                }
            }
            place++;
        }
        return versions;
    }

    private void share(StackResource r, JsonNode props, JsonNode values, boolean creates, ProvisionContext ctx) {
        String portfolio = text(values, "PortfolioId");
        String account = text(values, "AccountId");
        ObjectNode request = take(values, "AcceptLanguage", "PortfolioId", "AccountId", "ShareTagOptions");
        if (creates) {
            String id = portfolio + "|" + account;
            if (sharedWith(portfolio, account) != null) {
                throw CfnExceptions.alreadyExists(SHARE, id);
            }
            catalog.updatePortfolioShare(request);
            r.setPhysicalId(id);
        } else if (request.has("ShareTagOptions")) {
            Runnable update = () -> catalog.updatePortfolioShare(request);
            if (sharedWith(portfolio, account) == null) {
                // It was taken back outside the stack, and is given again.
                ctx.requireCreate(r, props);
                makeAgain(r, ctx, update);
            } else {
                change(r, null, Map.of(), ctx, update);
            }
        }
    }

    private JsonNode sharedWith(String portfolio, String account) {
        return catalog.describePortfolioShares(portfolio, "ACCOUNT").stream()
                .filter(share -> account.equals(text(share, "PrincipalId"))).findFirst().orElse(null);
    }

    /** The definition as the API takes it, a map; the template has it as a list of keys and values. */
    public static ObjectNode definition(JsonNode values) {
        ObjectNode definition = MAPPER.createObjectNode();
        values.path("Definition").forEach(entry -> definition.set(text(entry, "Key"), entry.path("Value")));
        return definition;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case PORTFOLIO -> catalog.describePortfolio(physicalId);
            case PRODUCT -> catalog.describeProduct(physicalId);
            case TAG_OPTION -> catalog.describeTagOption(physicalId);
            case ACTION -> catalog.listServiceActions().stream()
                    .filter(action -> physicalId.equals(text(action, "Id"))).findFirst()
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Unknown service action: " + physicalId, 400));
            case SHARE -> {
                String[] parts = physicalId.split("\\|", 2);
                JsonNode share = sharedWith(parts[0], parts[1]);
                yield share == null ? null : MAPPER.createObjectNode().put("PortfolioId", parts[0])
                        .put("AccountId", parts[1]).put("ShareTagOptions", share.path("ShareTagOptions").asBoolean());
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.isNull()) {
            // A share that was taken back outside the stack, and that the update gave again.
            delete(resourceType, physicalId, region);
            return;
        }
        ObjectNode before = (ObjectNode) held;
        switch (resourceType) {
            case PORTFOLIO -> catalog.restorePortfolio(before);
            case PRODUCT -> catalog.restoreProduct(before);
            case TAG_OPTION -> catalog.restoreTagOption(before);
            case ACTION -> catalog.restoreServiceAction(before);
            case SHARE -> {
                if (sharedWith(text(before, "PortfolioId"), text(before, "AccountId")) == null) {
                    throw new AwsException("ResourceNotFoundException", "Unknown portfolio share: " + physicalId, 400);
                }
                catalog.updatePortfolioShare(before);
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        }
    }

    private static boolean isPortfolio(String arn) {
        return AwsArnUtils.parse(arn).resource().startsWith(ServiceCatalogResourceType.PORTFOLIO.prefix());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        String id = AwsArnUtils.afterLastSlash(arn);
        Map<String, String> tags = new LinkedHashMap<>();
        (isPortfolio(arn) ? catalog.describePortfolio(id) : catalog.describeProduct(id)).path("Tags")
                .forEach(tag -> tags.put(text(tag, "Key"), JsonNodes.asText(tag.path("Value"), "")));
        return tags;
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        tags.forEach((key, value) -> request.withArray("AddTags").addObject().put("Key", key).put("Value", value));
        retag(arn, request);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        keys.forEach(request.putArray("RemoveTags")::add);
        retag(arn, request);
    }

    private void retag(String arn, ObjectNode request) {
        String id = AwsArnUtils.afterLastSlash(arn);
        if (isPortfolio(arn)) {
            catalog.updatePortfolio(id, request);
        } else {
            catalog.updateProduct(id, request);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case PORTFOLIO -> catalog.deletePortfolio(physicalId);
                case PRODUCT -> catalog.deleteProduct(physicalId);
                case TAG_OPTION -> catalog.deleteTagOption(physicalId);
                case ACTION -> catalog.deleteServiceAction(physicalId);
                case SHARE -> {
                    String[] parts = physicalId.split("\\|", 2);
                    catalog.deletePortfolioShare(MAPPER.createObjectNode().put("PortfolioId", parts[0])
                            .put("AccountId", parts[1]));
                }
                default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
