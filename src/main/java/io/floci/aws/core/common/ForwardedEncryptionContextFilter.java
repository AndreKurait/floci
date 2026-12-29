package io.floci.aws.core.common;

import io.floci.aws.core.common.RequestOperationResolver.ResolvedOperation;
import io.floci.aws.services.iam.ForwardedEncryptionContexts;
import io.floci.aws.services.iam.ForwardedEncryptionContexts.Given;
import io.floci.aws.services.iam.RequestBodyReader;
import io.floci.aws.services.iam.ResourceArnBuilder;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Reads the encryption context a JSON request gives for its service's requests to AWS KMS
 * ({@link ForwardedEncryptionContexts}), whichever service it is for. Once a request has succeeded, what it encrypted
 * with is kept, and what was kept for a resource it deleted is dropped. Post-matching, so the operation is the one that
 * serves the request, as {@link ReservedTagKeyFilter} reads it. Without the setting it does nothing.
 */
@Provider
@ApplicationScoped
@Priority(Priorities.USER + 30)
public class ForwardedEncryptionContextFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(ForwardedEncryptionContextFilter.class);
    private static final String DELETED = ForwardedEncryptionContextFilter.class.getName() + ".deleted";

    private final ForwardedEncryptionContexts contexts;
    private final RequestOperationResolver operationResolver;
    private final ResolvedServiceCatalog catalog;
    private final ResourceArnBuilder arns;
    private final RegionResolver regions;
    private final RequestContext request;
    private final ResourceInfo resourceInfo;

    @Inject
    public ForwardedEncryptionContextFilter(ForwardedEncryptionContexts contexts,
                                            RequestOperationResolver operationResolver, ResolvedServiceCatalog catalog,
                                            ResourceArnBuilder arns, RegionResolver regions, RequestContext request,
                                            @Context ResourceInfo resourceInfo) {
        this.contexts = contexts;
        this.operationResolver = operationResolver;
        this.catalog = catalog;
        this.arns = arns;
        this.regions = regions;
        this.request = request;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (contexts.isEmpty()) {
            return;
        }
        request.setGivenEncryptionContext(Given.nothing());
        ResolvedOperation resolved = ReservedTagKeyFilter.served(ctx, operationResolver, catalog, resourceInfo);
        String operation = resolved == null ? null : resolved.operation();
        if (operation == null) {
            return;
        }
        try {
            if (contexts.reads(operation)) {
                request.setGivenEncryptionContext(contexts.read(operation, RequestBodyReader.document(ctx,
                        RequestBodyReader.buffer(ctx), JacksonConfig.jsonMapper())));
            } else if (contexts.deletes(operation)) {
                ctx.setProperty(DELETED, arns.buildResources(operation.substring(0, operation.indexOf(':')), operation,
                        ctx, regions.getRegion(), regions.getAccountId(), regions.getPartition()));
            }
        } catch (AwsException e) {
            LOG.debugv("{0} gives no encryption context, as its body is not read: {1}", operation, e.getMessage());
        }
    }

    @Override
    public void filter(ContainerRequestContext ctx, ContainerResponseContext response) {
        Given given = contexts.isEmpty() ? null : request.getGivenEncryptionContext();
        if (given == null) {
            return;
        }
        // What the request leaves running has no answer to wait for.
        request.setGivenEncryptionContext(null);
        if (response.getStatus() / 100 != 2) {
            return;
        }
        contexts.answered(given);
        if (ctx.getProperty(DELETED) instanceof List<?> deleted) {
            deleted.forEach(arn -> contexts.forget(arn.toString()));
        }
    }
}
