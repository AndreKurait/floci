package io.floci.aws.core.common;

import io.floci.aws.core.common.RequestOperationResolver.ResolvedOperation;
import io.floci.aws.services.cloudfront.CloudFrontController;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.s3.S3ControlController;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * Refuses a request that adds or removes a tag key beginning with {@code aws:} ({@link ReservedTagKeys}), whichever
 * service it is for and with whatever credential, root's included, and whether or not IAM enforcement is on: the
 * prefix is AWS's, and a key a caller may set under it lets the caller satisfy or dodge a condition on
 * {@code aws:ResourceTag}.
 *
 * <p>Post-matching, so the operation is read from the route that will serve the request, as IAM enforcement reads
 * it, from the property it leaves where it ran and else as it does, from the signature if there is one and else from
 * the service the route belongs to. A request whose operation the table of tags a request carries does not read costs
 * one lookup.
 */
@Provider
@ApplicationScoped
@Priority(Priorities.USER + 20)
public class ReservedTagKeyFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(ReservedTagKeyFilter.class);

    private final RequestOperationResolver operationResolver;
    private final ResolvedServiceCatalog catalog;
    private final ResourceInfo resourceInfo;

    @Inject
    public ReservedTagKeyFilter(RequestOperationResolver operationResolver, ResolvedServiceCatalog catalog,
                                @Context ResourceInfo resourceInfo) {
        this.operationResolver = operationResolver;
        this.catalog = catalog;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        String method = ctx.getMethod();
        if ("HEAD".equals(method) || "OPTIONS".equals(method)) {
            return;
        }
        ResolvedOperation resolved = served(ctx, operationResolver, catalog, resourceInfo);
        String operation = resolved == null ? null : resolved.operation();
        if (!ReservedTagKeys.reads(operation)) {
            return;
        }
        String namespace = operation.substring(0, operation.indexOf(':'));
        ServiceDescriptor descriptor = catalog.byCredentialScope(namespace)
                .or(() -> catalog.byExternalKey(namespace)).orElse(null);
        if (IamActionRegistry.takenByDocumentedRoute(resolved.credentialScope(), ctx)
                || RequestResources.routedAtItsGuidesEndpoint(operation, ctx)) {
            // Another API's request carries none of the operation's members, so no tag is read from it.
            return;
        }
        ProtocolClaim claim = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim found
                ? found : null;
        WireProtocol protocol = claim == null ? null : claim.protocol();
        // The service that serves the request tells apart the services that share an operation's namespace.
        ServiceDescriptor served = claim != null && claim.service() != null ? claim.service() : descriptor;
        String service = served == null ? null : served.externalKey();
        boolean restXml = descriptor != null && descriptor.supportsProtocol(ServiceProtocol.REST_XML);
        boolean xml = restXml || protocol == WireProtocol.AWS_QUERY
                || ProtocolErrorResponses.isFormEncoded(ResteasyRequests.mediaType(ctx));
        Optional<ReservedTagKeys.Refusal> refusal;
        try {
            refusal = ReservedTagKeys.of(operation, ctx, restXml, xml, service);
        } catch (AwsException e) {
            // Tags the request carries that cannot be read cannot be shown not to be reserved: the request is refused.
            refusal = Optional.of(new ReservedTagKeys.Refusal(e.getErrorCode(), e.getHttpStatus(), e.getMessage()));
        }
        refusal.ifPresent(found -> {
            LOG.debugv("Refusing {0}: a tag key the request adds or removes is reserved", operation);
            ctx.abortWith(response(found, namespace, protocol, descriptor, service, xml, ctx));
        });
    }

    /** What the request is, or null where no service of it can be told. */
    static ResolvedOperation served(ContainerRequestContext ctx, RequestOperationResolver operationResolver,
                                    ResolvedServiceCatalog catalog, ResourceInfo resourceInfo) {
        if (ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String operation) {
            return new ResolvedOperation(null, null, operation);
        }
        String auth = IamEnforcementFilter.requestAuthorization(ctx.getHeaderString("Authorization"),
                ctx.getUriInfo().getQueryParameters());
        String signedScope = auth == null ? null : SigV4CredentialScope.serviceName(auth).orElse(null);
        String claimedScope = signedScope != null ? catalog.canonicalCredentialScope(signedScope)
                : resourceInfo == null ? null : catalog.byResourceClass(resourceInfo.getResourceClass())
                        .map(ServiceDescriptor::externalKey).map(catalog::canonicalCredentialScope).orElse(null);
        try {
            return operationResolver.resolve(auth, claimedScope, ctx, resourceInfo);
        } catch (RuntimeException e) {
            LOG.debugv(e, "No operation to read: {0}", e.getMessage());
            return null;
        }
    }

    /** The refusal in the shape the request's protocol reads. */
    private static Response response(ReservedTagKeys.Refusal refusal, String namespace, WireProtocol protocol,
                                     ServiceDescriptor descriptor, String service, boolean xml,
                                     ContainerRequestContext ctx) {
        if ("s3".equals(namespace)) {
            // S3 Control's operations are read under the s3 namespace, and answer in its own envelope, not S3's.
            if (ctx.getUriInfo().getRequestUri().getRawPath().startsWith("/v20180820/")) {
                return S3ControlController.xmlErrorResponse(refusal.toException());
            }
            return ProtocolErrorResponses.s3Xml(refusal.code(), refusal.message(), null, refusal.status());
        }
        if ("cloudfront".equals(service) && xml) {
            return CloudFrontController.xmlErrorResponse(refusal.toException());
        }
        if (ProtocolErrorResponses.isCbor(protocol)) {
            return ProtocolErrorResponses.cbor(ctx, refusal.code(), refusal.message(), refusal.status());
        }
        if (xml && "ec2".equals(service)) {
            // EC2 reads its errors in Response/Errors/Error, not the Query services' ErrorResponse.
            return Ec2ErrorResponses.of(refusal.code(), refusal.message(), refusal.status());
        }
        if (xml) {
            return AwsQueryResponse.error(refusal.code(), refusal.message(),
                    descriptor == null ? null : descriptor.xmlNamespace(), refusal.status());
        }
        return ProtocolErrorResponses.json(refusal.toException().jsonType(), refusal.message(), refusal.status());
    }
}
