package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.PreSignedUrlFilter;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

/**
 * Records the use of the access key a request was signed with, which {@code GetAccessKeyLastUsed} and the
 * credential report answer: the key's last use, the Region of the request, and the namespace of the service it was
 * made to, which the credential report documents as the service's namespace (s3 for Amazon S3, for example).
 *
 * <p>A use is a request whose credentials have been authenticated: the report's column is the date the key "was most
 * recently used to sign an AWS API request". So this runs after the authentication filters, which abort a request
 * whose signature does not verify when {@code floci.auth.validate-signatures} is on, and before
 * {@link IamEnforcementFilter}, which decides whether the caller may act: a call the caller's policies refuse was
 * still signed with the key. A request no filter authenticates is not recorded
 * ({@link SigV4HeaderSignatureFilter#unauthenticatedByFilters}): one for a resource that verifies its own signature
 * later, and a CloudFront viewer request whose signature S3 verifies once the distribution forwards it, which is
 * recorded then ({@link #recordPassedOn}). Nor is a browser's CORS preflight, which no filter verifies: it carries the
 * credential of a presigned URL, but the signature is the request's that follows it. A browser POST upload names its
 * key in its form, which S3 reads, and records, itself ({@code S3Controller}).
 *
 * <p>The request path is hot, and IAM keeps one use per key every 15 minutes, so all but one request in that span
 * cost a single read of the key: the service is worked out only for a use that is recorded.
 */
@Provider
@ApplicationScoped
@Priority(Priorities.AUTHENTICATION + 500)
public class AccessKeyUseFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(AccessKeyUseFilter.class);

    // Lazily resolved, as in SigV4HeaderSignatureFilter.
    private final MemoizedSupplier<EmulatorConfig> config;
    private final IamService iamService;
    private final RequestContext requestContext;
    private final RequestOperationResolver operationResolver;
    private final ResolvedServiceCatalog catalog;

    @Context
    ResourceInfo resourceInfo;

    @Inject
    public AccessKeyUseFilter(jakarta.inject.Provider<EmulatorConfig> configProvider, IamService iamService,
                              RequestContext requestContext, RequestOperationResolver operationResolver,
                              ResolvedServiceCatalog catalog) {
        this.config = new MemoizedSupplier<>(configProvider::get);
        this.iamService = iamService;
        this.requestContext = requestContext;
        this.operationResolver = operationResolver;
        this.catalog = catalog;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        String accessKeyId = requestContext.getAccessKeyId();
        // A request a filter resolved to its account is not signed, though a service sends it for the key's holder.
        if (accessKeyId == null || ctx.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY) != null
                || PreSignedUrlFilter.isCorsPreflight(ctx)) {
            return;
        }
        Class<?> resource = resourceInfo != null ? resourceInfo.getResourceClass() : null;
        if (SigV4HeaderSignatureFilter.unauthenticatedByFilters(resource, ctx.getHeaderString("Authorization"),
                config.get())) {
            return;
        }
        iamService.recordAccessKeyUse(accessKeyId, requestContext.getRegion(), () -> serviceNamespace(ctx, resource));
    }

    /**
     * Records the key the current request is signed with as used with {@code service}, which has verified the signature
     * the service that received the request passed on to it.
     */
    public void recordPassedOn(String service) {
        iamService.recordAccessKeyUse(requestContext.getAccessKeyId(), requestContext.getRegion(), () -> service);
    }

    /**
     * The namespace of the IAM action the request is authorized as, which is the service that serves it, as
     * {@link IamEnforcementFilter} resolves it. A request that maps no action keeps the service it was signed for;
     * one with no SigV4 scope, the Signature Version 2 that only a service accepting it (S3) reads, the service of
     * the resource it reached.
     */
    private String serviceNamespace(ContainerRequestContext ctx, Class<?> resource) {
        String auth = IamEnforcementFilter.requestAuthorization(ctx.getHeaderString("Authorization"),
                ctx.getUriInfo().getQueryParameters());
        String signedScope = auth == null ? null : SigV4CredentialScope.serviceName(auth).orElse(null);
        if (signedScope == null) {
            return resource == null ? null : catalog.byResourceClass(resource)
                    .map(ServiceDescriptor::externalKey).orElse(null);
        }
        String claimedScope = catalog.canonicalCredentialScope(signedScope);
        try {
            RequestOperationResolver.ResolvedOperation resolved =
                    operationResolver.resolve(auth, claimedScope, ctx, resourceInfo);
            String action = resolved.action();
            int separator = action == null ? -1 : action.indexOf(':');
            return separator > 0 ? action.substring(0, separator) : resolved.credentialScope();
        } catch (RuntimeException unresolved) {
            // Recording a use must never fail the request it records, which the handler answers on its own terms.
            LOG.debugv(unresolved, "Recording an access key use under its signing scope {0}", claimedScope);
            return claimedScope;
        }
    }
}
