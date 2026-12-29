package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codeartifact.CodeArtifactService;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageGroupAllowedRepositoryEdit;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageGroupDescriptionView;
import io.floci.aws.services.codeartifact.model.CodeArtifactDomain;
import io.floci.aws.services.codeartifact.model.CodeArtifactRepository;
import io.floci.aws.services.codeartifact.model.ExternalConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Provisions CodeArtifact domains, repositories and package groups. An update brings all of them to what the template
 * says, so a policy, an upstream, a connection or a restriction the template drops goes; a dropped description of a
 * repository stays, as UpdateRepository leaves one it is not given.
 */
@ApplicationScoped
public class CodeArtifactCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String DOMAIN = "AWS::CodeArtifact::Domain";
    private static final String REPOSITORY = "AWS::CodeArtifact::Repository";
    private static final String PACKAGE_GROUP = "AWS::CodeArtifact::PackageGroup";

    /** Every domain has this package group from the start, and it cannot be deleted. */
    private static final String ROOT_GROUP = "/*";
    /** The origin restrictions of a package group, and the names the API has for them. */
    private static final Map<String, String> RESTRICTIONS = Map.of("Publish", "PUBLISH",
            "ExternalUpstream", "EXTERNAL_UPSTREAM", "InternalUpstream", "INTERNAL_UPSTREAM");

    private final CodeArtifactService codeArtifact;
    private final RegionResolver regionResolver;
    private final CfnResourceAccess access;
    private final CfnOperationCaller operationCaller;

    @Inject
    public CodeArtifactCfnProvisioner(CodeArtifactService codeArtifact, RegionResolver regionResolver,
                                      CfnResourceAccess access, CfnOperationCaller operationCaller) {
        this.codeArtifact = codeArtifact;
        this.regionResolver = regionResolver;
        this.access = access;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DOMAIN, REPOSITORY, PACKAGE_GROUP);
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
        requireOwnDomain(values);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Predicate<String> left = left(r, props, creates, ctx);
        switch (r.getResourceType()) {
            case DOMAIN -> domain(r, values, tags, creates, ctx);
            case REPOSITORY -> repository(r, values, tags, creates, left, ctx);
            case PACKAGE_GROUP -> packageGroup(r, values, tags, creates, left, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** Another account's domain takes what its policy lets the caller do, which no stack is checked for here. */
    private void requireOwnDomain(JsonNode values) {
        String owner = text(values, "DomainOwner");
        if (owner != null && !owner.equals(regionResolver.getAccountId())) {
            throw new AwsException("ValidationException", "A stack changes only the CodeArtifact domains of its own"
                    + " account, and " + owner + " is another one.", 400);
        }
    }

    private void domain(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            String name = text(values, "DomainName");
            create(DOMAIN, name, "ConflictException", () -> r.setPhysicalId(codeArtifact.createDomain(region, name,
                    text(values, "EncryptionKey"), tags, operationCaller.caller(region)).domain().getArn()));
            convergeDomain(name, values, region);
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> convergeDomain(nameOf(r.getPhysicalId(), 1), values, region));
        }
        CodeArtifactDomain domain = domainOf(nameOf(r.getPhysicalId(), 1), region);
        r.getAttributes().put("Arn", domain.getArn());
        r.getAttributes().put("Name", domain.getName());
        r.getAttributes().put("Owner", domain.getOwner());
        r.getAttributes().put("EncryptionKey", domain.getEncryptionKey());
    }

    private void convergeDomain(String domain, JsonNode wanted, String region) {
        String policy = policy(wanted);
        if (policy != null) {
            codeArtifact.putDomainPermissionsPolicy(region, domain, null, policy, null);
        } else if (domainOf(domain, region).getPolicyDocument() != null) {
            codeArtifact.deleteDomainPermissionsPolicy(region, domain, null, null);
        }
    }

    private void repository(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                            Predicate<String> left, ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            String domain = text(values, "DomainName");
            String name = text(values, "RepositoryName");
            create(REPOSITORY, name, "ConflictException", () -> r.setPhysicalId(codeArtifact.createRepository(region,
                    domain, null, name, text(values, "Description"), texts(values, "Upstreams"), tags).getArn()));
            convergeRepository(r.getPhysicalId(), values, NOTHING_LEFT, region);
        } else {
            if (!left.test("ExternalConnections")) {
                String arn = r.getPhysicalId();
                ctx.requireMoves(r, connections(repositoryOf(arn, region)), listed(values, "ExternalConnections"),
                        "codeartifact:AssociateExternalConnection", "codeartifact:DisassociateExternalConnection",
                        MAPPER.createObjectNode().put("domain", nameOf(arn, 1)).put("repository", nameOf(arn, 2)));
            }
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> convergeRepository(r.getPhysicalId(), values, left, region));
        }
        CodeArtifactRepository repository = repositoryOf(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", repository.getArn());
        r.getAttributes().put("Name", repository.getName());
        r.getAttributes().put("DomainName", repository.getDomainName());
        r.getAttributes().put("DomainOwner", repository.getDomainOwner());
    }

    /** A repository has either upstreams or an external connection, so what goes does so before anything comes. */
    private void convergeRepository(String arn, JsonNode wanted, Predicate<String> left, String region) {
        String domain = nameOf(arn, 1);
        String repository = nameOf(arn, 2);
        List<String> held = connections(repositoryOf(arn, region));
        List<String> connections = left.test("ExternalConnections") ? held : listed(wanted, "ExternalConnections");
        held.stream().filter(connection -> !connections.contains(connection)).forEach(connection ->
                codeArtifact.disassociateExternalConnection(region, domain, null, repository, connection));
        if (!left.test("Description") || !left.test("Upstreams")) {
            codeArtifact.updateRepository(region, domain, null, repository, text(wanted, "Description"),
                    listed(wanted, "Upstreams"));
        }
        connections.stream().filter(connection -> !held.contains(connection)).forEach(connection ->
                codeArtifact.associateExternalConnection(region, domain, null, repository, connection));
        if (left.test("PermissionsPolicyDocument")) {
            return;
        }
        String policy = policy(wanted);
        if (policy != null) {
            codeArtifact.putRepositoryPermissionsPolicy(region, domain, null, repository, policy, null);
        } else if (repositoryOf(arn, region).getPolicyDocument() != null) {
            codeArtifact.deleteRepositoryPermissionsPolicy(region, domain, null, repository, null);
        }
    }

    private void packageGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                              Predicate<String> left, ProvisionContext ctx) {
        String region = ctx.region();
        String domain = text(values, "DomainName");
        String pattern = text(values, "Pattern");
        if (ROOT_GROUP.equals(pattern)) {
            requireRootGroup(domain, values, tags, region);
            String arn = codeArtifact.describePackageGroup(region, domain, null, pattern).arn();
            JsonNode wanted = rootGroup(arn, values, region);
            if (creates) {
                r.setPhysicalId(arn);
                takeOver(r, arn, tags, ctx, () -> convergePackageGroup(arn, wanted, NOTHING_LEFT, region));
            } else {
                change(r, arn, tags, ctx, () -> convergePackageGroup(arn, wanted, left, region));
            }
        } else if (creates) {
            create(PACKAGE_GROUP, pattern, "ConflictException", () -> r.setPhysicalId(codeArtifact
                    .createPackageGroup(region, domain, null, pattern, text(values, "ContactInfo"),
                            text(values, "Description"), tags).arn()));
            convergePackageGroup(r.getPhysicalId(), values, NOTHING_LEFT, region);
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> convergePackageGroup(r.getPhysicalId(), values, left, region));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    /** The domain had its root group before the stack, so who runs the stack has to be allowed to change it. */
    private void requireRootGroup(String domain, JsonNode values, Map<String, String> tags, String region) {
        ObjectNode group = MAPPER.createObjectNode().put("domain", domain).put("packageGroup", ROOT_GROUP);
        access.require("codeartifact:UpdatePackageGroup", group, region);
        if (values.path("OriginConfiguration").path("Restrictions").isObject()) {
            access.require("codeartifact:UpdatePackageGroupOriginConfiguration", group, region);
        }
        if (!tags.isEmpty()) {
            String arn = codeArtifact.describePackageGroup(region, domain, null, ROOT_GROUP).arn();
            ObjectNode request = MAPPER.createObjectNode().put("resourceArn", arn);
            tags.forEach((key, value) -> request.withArray("tags").addObject().put("key", key).put("value", value));
            access.require("codeartifact:TagResource", request, region);
        }
    }

    /** What the root group has, with what the template names in its place. */
    private JsonNode rootGroup(String arn, JsonNode values, String region) {
        ObjectNode wanted = held(PACKAGE_GROUP, arn, region);
        wanted.setAll(take(values, "ContactInfo", "Description"));
        JsonNode named = values.path("OriginConfiguration").path("Restrictions");
        JsonNode restrictions = wanted.path("OriginConfiguration").path("Restrictions");
        named.properties().forEach(restriction -> ((ObjectNode) restrictions.path(restriction.getKey()))
                .setAll((ObjectNode) restriction.getValue()));
        return wanted;
    }

    private void convergePackageGroup(String arn, JsonNode wanted, Predicate<String> left, String region) {
        String domain = nameOf(arn, 1);
        String pattern = codeArtifact.packageGroupPattern(arn);
        if (!left.test("ContactInfo") || !left.test("Description")) {
            codeArtifact.updatePackageGroup(region, domain, null, pattern, text(wanted, "ContactInfo"),
                    text(wanted, "Description"));
        }
        if (left.test("OriginConfiguration")) {
            return;
        }
        JsonNode restrictions = wanted.path("OriginConfiguration").path("Restrictions");
        Map<String, String> modes = new LinkedHashMap<>();
        List<PackageGroupAllowedRepositoryEdit> added = new ArrayList<>();
        List<PackageGroupAllowedRepositoryEdit> removed = new ArrayList<>();
        RESTRICTIONS.forEach((property, type) -> {
            JsonNode restriction = restrictions.path(property);
            modes.put(type, JsonNodes.asText(restriction.path("RestrictionMode"), "INHERIT"));
            List<String> allowed = listed(restriction, "Repositories");
            List<String> held = allowedRepositories(domain, pattern, type, region);
            allowed.stream().filter(name -> !held.contains(name))
                    .forEach(name -> added.add(new PackageGroupAllowedRepositoryEdit(name, type)));
            held.stream().filter(name -> !allowed.contains(name))
                    .forEach(name -> removed.add(new PackageGroupAllowedRepositoryEdit(name, type)));
        });
        codeArtifact.updatePackageGroupOriginConfiguration(region, domain, null, pattern, modes, added, removed);
    }

    private List<String> allowedRepositories(String domain, String pattern, String type, String region) {
        List<String> names = new ArrayList<>();
        String next = null;
        do {
            CodeArtifactService.ListAllowedRepositoriesForGroupResult page =
                    codeArtifact.listAllowedRepositoriesForGroup(region, domain, null, pattern, type, null, next);
            names.addAll(page.allowedRepositories());
            next = page.nextToken();
        } while (next != null);
        return names;
    }

    private static String policy(JsonNode values) {
        JsonNode policy = values.path("PermissionsPolicyDocument");
        if (policy.isMissingNode() || policy.isNull()) {
            return null;
        }
        return policy.isString() ? JsonNodes.asText(policy) : policy.toString();
    }

    private static List<String> listed(JsonNode values, String name) {
        List<String> texts = texts(values, name);
        return texts == null ? List.of() : texts;
    }

    private static List<String> connections(CodeArtifactRepository repository) {
        return repository.getExternalConnections().stream().map(ExternalConnection::getExternalConnectionName).toList();
    }

    /** The {@code part}th name of an ARN's resource, {@code repository/<domain>/<repository>} for one. */
    private static String nameOf(String arn, int part) {
        return AwsArnUtils.parse(arn).resource().split("/", -1)[part];
    }

    private CodeArtifactDomain domainOf(String domain, String region) {
        return codeArtifact.describeDomain(region, domain, null).domain();
    }

    private CodeArtifactRepository repositoryOf(String arn, String region) {
        return codeArtifact.describeRepository(region, nameOf(arn, 1), null, nameOf(arn, 2));
    }

    @Override
    ObjectNode held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        switch (resourceType) {
            case DOMAIN -> held.put("PermissionsPolicyDocument",
                    codeArtifact.policyOf(domainOf(nameOf(physicalId, 1), region)));
            case REPOSITORY -> {
                CodeArtifactRepository repository = repositoryOf(physicalId, region);
                // An empty description takes away the one an update gave.
                held.put("Description", repository.getDescription() == null ? "" : repository.getDescription());
                held.put("PermissionsPolicyDocument", codeArtifact.policyOf(repository));
                held.set("Upstreams", MAPPER.valueToTree(repository.getUpstreams()));
                held.set("ExternalConnections", MAPPER.valueToTree(connections(repository)));
            }
            default -> {
                String domain = nameOf(physicalId, 1);
                String pattern = codeArtifact.packageGroupPattern(physicalId);
                PackageGroupDescriptionView group = codeArtifact.describePackageGroup(region, domain, null, pattern);
                held.put("ContactInfo", group.contactInfo()).put("Description", group.description());
                ObjectNode restrictions = held.putObject("OriginConfiguration").putObject("Restrictions");
                RESTRICTIONS.forEach((property, type) -> restrictions.putObject(property)
                        .put("RestrictionMode", group.restrictions().get(type).mode())
                        .set("Repositories", MAPPER.valueToTree(allowedRepositories(domain, pattern, type, region))));
            }
        }
        return held;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case DOMAIN -> convergeDomain(nameOf(physicalId, 1), held, region);
            case REPOSITORY -> convergeRepository(physicalId, held, NOTHING_LEFT, region);
            default -> convergePackageGroup(physicalId, held, NOTHING_LEFT, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return codeArtifact.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        codeArtifact.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        codeArtifact.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            String domain = nameOf(physicalId, 1);
            switch (resourceType) {
                case DOMAIN -> codeArtifact.deleteDomain(region, domain, null);
                case REPOSITORY -> codeArtifact.deleteRepository(region, domain, null, nameOf(physicalId, 2));
                default -> {
                    String pattern = codeArtifact.packageGroupPattern(physicalId);
                    if (!ROOT_GROUP.equals(pattern)) {
                        codeArtifact.deletePackageGroup(region, domain, null, pattern);
                    }
                }
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
