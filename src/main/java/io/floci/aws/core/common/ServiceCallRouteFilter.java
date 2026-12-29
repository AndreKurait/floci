package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamService;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

/**
 * Keeps a call a service makes itself to S3 ({@link IamService#isServiceCallSession}), as EventBridge Scheduler does for
 * an S3 action, with S3. Its path begins with a bucket name somebody else gave, and one that names another API's path,
 * such as {@code execute-api}, leads there: an API may hand the headers of a request on, and the session they name is for
 * the service's call alone. S3 answers no path-style request for such a bucket here, so the name is refused as one that
 * is not valid.
 *
 * <p>Runs once {@link AccountContextFilter} has read the caller, and before anything that answers the request.
 */
@Provider
@Priority(Priorities.AUTHENTICATION - 50)
public class ServiceCallRouteFilter implements ContainerRequestFilter {

    private static final String S3 = "s3";

    private final ResolvedServiceCatalog catalog;
    private final IamService iam;
    private final RequestContext requestContext;
    private final ResourceInfo resourceInfo;

    @Inject
    public ServiceCallRouteFilter(ResolvedServiceCatalog catalog, IamService iam, RequestContext requestContext,
                                  @Context ResourceInfo resourceInfo) {
        this.catalog = catalog;
        this.iam = iam;
        this.requestContext = requestContext;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!iam.isServiceCallSession(requestContext.getAccessKeyId(), requestContext.getSessionToken())
                || SignedServiceRoute.signingService(ctx).filter(S3::equals).isEmpty() || answeredByS3()) {
            return;
        }
        String path = ctx.getUriInfo().getPath();
        String bucket = path.substring(path.startsWith("/") ? 1 : 0).split("/", 2)[0];
        ctx.abortWith(ProtocolErrorResponses.s3Error(400, "InvalidBucketName", "The specified bucket is not valid.",
                xml -> xml.elem("BucketName", bucket)).build());
    }

    private boolean answeredByS3() {
        Class<?> resourceClass = RoutedResource.resourceClass(resourceInfo);
        return resourceClass != null && catalog.byResourceClass(resourceClass)
                .filter(descriptor -> S3.equals(descriptor.externalKey())).isPresent();
    }
}
