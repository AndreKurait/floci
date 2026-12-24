package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.servicecatalog.ServiceCatalogService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Provisions what ties a product, a principal, a service action or a TagOption to what offers it. The physical ID is
 * the identifiers of both sides with a {@code |} between them, in the order of the type's schema; any other pair is
 * another association.
 */
@ApplicationScoped
public class ServiceCatalogAssociationCfnProvisioner implements CfnResourceProvisioner {

    private static final String PRODUCT = "AWS::ServiceCatalog::PortfolioProductAssociation";
    private static final String PRINCIPAL = "AWS::ServiceCatalog::PortfolioPrincipalAssociation";
    private static final String ACTION = "AWS::ServiceCatalog::ServiceActionAssociation";
    private static final String TAG_OPTION = "AWS::ServiceCatalog::TagOptionAssociation";

    private final ServiceCatalogService catalog;

    @Inject
    public ServiceCatalogAssociationCfnProvisioner(ServiceCatalogService catalog) {
        this.catalog = catalog;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PRODUCT, PRINCIPAL, ACTION, TAG_OPTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode values = InPlaceCfnLifecycle.values(r, props, ctx);
        boolean known = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        switch (r.getResourceType()) {
            case PRODUCT -> {
                String portfolio = text(values, "PortfolioId");
                String product = text(values, "ProductId");
                associate(r, portfolio + "|" + product, known, props, ctx,
                        () -> catalog.listPortfoliosForProduct(product).stream()
                                .anyMatch(held -> portfolio.equals(text(held, "Id"))),
                        () -> catalog.associateProduct(portfolio, product));
            }
            case PRINCIPAL -> {
                String portfolio = text(values, "PortfolioId");
                String principal = text(values, "PrincipalARN");
                String type = text(values, "PrincipalType");
                boolean same = known && ctx.changes(PRINCIPAL, props).kindOf("PrincipalType")
                        == PropertyChanges.Kind.UNCHANGED;
                associate(r, portfolio + "|" + principal, same, props, ctx,
                        () -> catalog.listPrincipalsForPortfolio(portfolio).stream()
                                .anyMatch(held -> principal.equals(text(held, "PrincipalARN"))),
                        () -> catalog.associatePrincipal(portfolio, principal, type));
            }
            case ACTION -> {
                String product = text(values, "ProductId");
                String artifact = text(values, "ProvisioningArtifactId");
                String action = text(values, "ServiceActionId");
                String id = product + "|" + artifact + "|" + action;
                associate(r, id, known, props, ctx, () -> false, () -> InPlaceCfnLifecycle.create(ACTION, id,
                        "DuplicateResourceException",
                        () -> catalog.associateServiceActionWithProvisioningArtifact(product, artifact, action)));
            }
            case TAG_OPTION -> {
                String option = text(values, "TagOptionId");
                String resource = text(values, "ResourceId");
                associate(r, option + "|" + resource, known, props, ctx,
                        () -> catalog.listResourcesForTagOption(option, null).stream()
                                .anyMatch(held -> resource.equals(text(held, "Id"))),
                        () -> catalog.associateTagOption(resource, option));
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    private static String text(JsonNode values, String name) {
        return InPlaceCfnLifecycle.text(values, name);
    }

    private interface Taken {
        boolean isTaken();
    }

    /** An update that leaves both sides as they are, of the language or the source portfolio alone, changes nothing. */
    private static void associate(StackResource r, String id, boolean known, JsonNode props, ProvisionContext ctx,
                                  Taken taken, Runnable associate) {
        if (known && id.equals(ctx.priorPhysicalId())) {
            return;
        }
        ctx.requireCreate(r, props);
        if (taken.isTaken()) {
            throw CfnExceptions.alreadyExists(r.getResourceType(), id);
        }
        associate.run();
        r.setPhysicalId(id);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = physicalId.split("\\|", 3);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case PRODUCT -> catalog.disassociateProduct(parts[0], parts[1]);
                case PRINCIPAL -> catalog.disassociatePrincipal(parts[0], parts[1]);
                case ACTION -> catalog.disassociateServiceActionFromProvisioningArtifact(parts[0], parts[1], parts[2]);
                case TAG_OPTION -> catalog.disassociateTagOption(parts[1], parts[0]);
                default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        // An update that replaced nothing left the association as it was.
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
