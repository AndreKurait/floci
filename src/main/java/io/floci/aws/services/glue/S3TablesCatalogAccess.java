package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.lakeformation.LakeFormationStorage;
import io.floci.aws.services.s3tables.S3TablesResourceType;
import io.floci.aws.services.s3tables.S3TablesService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether the caller of a request to the Data Catalog on a table bucket, a catalog federated from Amazon S3 Tables, may
 * have S3 Tables do what it asks for: "you need IAM permissions on both S3 Tables resources and Data Catalog objects to
 * access resources"
 * (<a href="https://docs.aws.amazon.com/glue/latest/dg/glue-federation-s3tables.html">Glue Developer Guide</a>). A
 * request signed for Glue is decided on Glue's actions before it gets here and needs those of S3 Tables here; of one
 * Athena makes for its caller both are decided here ({@link IamAuthorizedActions#catalogActions}). The caller is the
 * signer, or whom Athena asks for ({@link RequestContext#getForwardedVia}); no AWS page says how {@code aws:CalledVia}
 * names Glue. Nothing is checked with IAM enforcement off.
 *
 * <p>"When a registered role is configured and credential vending is enabled, S3 Tables IAM permissions are not required
 * for the principal, as AWS Lake Formation vends credentials on behalf of the principal using the registered role": a
 * request signed for Glue then needs {@code lakeformation:GetDataAccess} instead, as the Amazon S3 user guide's policy
 * for Glue's Iceberg REST endpoint has it
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-glue-endpoint.html">user
 * guide</a>), and the role S3 Tables' permissions ({@link #vendsCredentials}). Floci does not evaluate Lake Formation's
 * own grants there.
 */
@ApplicationScoped
public class S3TablesCatalogAccess {

    private static final String GLUE = "glue";
    private static final String LAKE_FORMATION = "lakeformation";
    private static final String NAMESPACE_KEY = "s3tables:namespace";
    private static final String TABLE_NAME_KEY = "s3tables:tableName";

    private final IamEnforcementFilter enforcement;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final S3TablesService s3Tables;
    private final LakeFormationStorage lakeFormation;
    private final ServiceRoleAuthorizer serviceRoles;

    @Inject
    public S3TablesCatalogAccess(IamEnforcementFilter enforcement, RequestContext requestContext,
                                 RegionResolver regionResolver, S3TablesService s3Tables,
                                 LakeFormationStorage lakeFormation, ServiceRoleAuthorizer serviceRoles) {
        this.enforcement = enforcement;
        this.requestContext = requestContext;
        this.regionResolver = regionResolver;
        this.s3Tables = s3Tables;
        this.lakeFormation = lakeFormation;
        this.serviceRoles = serviceRoles;
    }

    /**
     * Refuses {@code operation}, S3 Tables' name of what a request asks of {@code bucket}, to a caller who may not have
     * it done, on {@code namespace} and the table {@code name}, null for an operation that names none.
     */
    public void require(GlueCatalogService.FederatedBucket bucket, String operation, String namespace, String name) {
        if (!enforcement.enforces()) {
            return;
        }
        String service = requestContext.getForwardedVia();
        String asking = service != null ? service.split("\\.", 2)[0]
                : vendsCredentials(bucket, operation, namespace, name) ? LAKE_FORMATION : GLUE;
        List<IamAuthorizedActions.CatalogAction> needed = IamAuthorizedActions.catalogActions(asking, operation);
        if (needed.isEmpty()) {
            throw refused("No action permits " + operation + " of S3 Tables through " + asking);
        }
        for (IamAuthorizedActions.CatalogAction use : needed) {
            Map<String, List<String>> keys = requestKeys(use.action(), namespace, name);
            try {
                enforcement.authorizeDelegatedResource(use.action(), arn(bucket, use.type(), namespace, name),
                        service == null ? IamEnforcementFilter.withUnnamedForwardedCall(keys)
                                : IamEnforcementFilter.withForwardedCall(keys, service));
            } catch (AwsException e) {
                throw refused(e.getMessage());
            }
        }
    }

    /**
     * Whether Lake Formation vends the credentials {@code operation} on {@code bucket} needs: the catalog is set up for
     * it, the bucket or every bucket ({@code arn:aws:s3tables:<region>:<account>:bucket/*}) is registered as a federated
     * resource with a role, as the Lake Formation developer guide registers them
     * (<a href="https://docs.aws.amazon.com/lake-formation/latest/dg/enable-s3-tables-catalog-integration.html">
     * guide</a>), and not for hybrid access, where IAM's permissions decide for whoever has not opted in, and that role
     * is there, trusts Lake Formation and has the permissions of S3 Tables the operation needs. Where any of it is
     * missing the caller needs them. A registration of the bucket itself decides before the one for every bucket.
     */
    private boolean vendsCredentials(GlueCatalogService.FederatedBucket bucket, String operation, String namespace,
                                     String name) {
        if (!bucket.vendsCredentials()) {
            return false;
        }
        String region = regionResolver.getRegion();
        List<ServiceRoleAuthorizer.Permission> needed = IamAuthorizedActions.catalogActions(GLUE, operation).stream()
                .map(use -> new ServiceRoleAuthorizer.Permission(use.action(), arn(bucket, use.type(), namespace, name),
                        region, requestKeys(use.action(), namespace, name)))
                .toList();
        String everyBucket = regionResolver.buildArn("s3tables", region, S3TablesResourceType.BUCKET.resource("*"));
        return !needed.isEmpty() && lakeFormation.describeResource(region, bucket.bucketArn())
                .or(() -> lakeFormation.describeResource(region, everyBucket))
                .filter(registered -> registered.getRoleArn() != null
                        && Boolean.TRUE.equals(registered.getWithFederation())
                        && !Boolean.TRUE.equals(registered.getHybridAccessEnabled()))
                .filter(registered -> serviceRoles.refusal(registered.getRoleArn(), regionResolver.getAccountId(),
                        ServicePrincipals.of(LAKE_FORMATION), null, needed).isEmpty())
                .isPresent();
    }

    /** The condition keys of S3 Tables that {@code action} takes, of a request on {@code namespace} and {@code name}. */
    private static Map<String, List<String>> requestKeys(String action, String namespace, String name) {
        List<String> taken = IamConditionContextResolver.ownKeys(action);
        Map<String, List<String>> keys = new HashMap<>();
        if (namespace != null && taken.contains(NAMESPACE_KEY)) {
            keys.put(NAMESPACE_KEY, List.of(namespace));
        }
        if (name != null && taken.contains(TABLE_NAME_KEY)) {
            keys.put(TABLE_NAME_KEY, List.of(name));
        }
        return keys;
    }

    /**
     * The ARN of what a request on {@code bucket} names, as {@code type}: S3 Tables' table bucket or table, or Glue's
     * database or table, whose names the catalog's path is a part of
     * ({@code table/s3tablescatalog/<bucket>/<namespace>/<table>}); {@code *} for an action on no resource. A table the
     * bucket doesn't hold is any of its tables, as S3 Tables has not given it an ID yet.
     */
    private String arn(GlueCatalogService.FederatedBucket bucket, String type, String namespace, String name) {
        String region = regionResolver.getRegion();
        String catalogPath = bucket.catalogId().split(":", 2)[1] + "/";
        return switch (type) {
            case "*" -> type;
            case "TableBucket" -> bucket.bucketArn();
            case "Table" -> s3Tables.tableArn(bucket.bucketArn(), namespace, name, region)
                    .orElse(bucket.bucketArn() + S3TablesResourceType.TABLE.prefix() + "*");
            case "database" -> regionResolver.buildArn(GLUE, region,
                    GlueResourceType.DATABASE.resource(catalogPath + GlueService.normalizeName(namespace)));
            case "table" -> regionResolver.buildArn(GLUE, region, GlueResourceType.TABLE.resource(catalogPath
                    + GlueService.normalizeName(namespace) + "/" + GlueService.normalizeName(name)));
            default -> throw new IllegalStateException("A request to an S3 Tables catalog names no " + type);
        };
    }

    private static AwsException refused(String message) {
        return new AwsException("AccessDeniedException", message, 400);
    }
}
