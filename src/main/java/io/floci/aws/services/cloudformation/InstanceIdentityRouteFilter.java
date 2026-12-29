package io.floci.aws.services.cloudformation;

import jakarta.annotation.Priority;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Moves a {@code GET} that carries an instance's signed identity in place of credentials onto
 * {@link InstanceIdentityController}, which alone checks it. The request gets nothing by being moved: no other route
 * reads the header as a caller. It runs once the filters that route by host have moved what is theirs.
 */
@Provider
@PreMatching
@Priority(5500)
public class InstanceIdentityRouteFilter implements ContainerRequestFilter {

    @Override
    public void filter(ContainerRequestContext ctx) {
        String authorization = ctx.getHeaderString("Authorization");
        if (!HttpMethod.GET.equals(ctx.getMethod()) || !InstanceIdentityController.isIdentity(authorization)) {
            return;
        }
        String path = ctx.getUriInfo().getPath();
        if (path.isEmpty() || "/".equals(path)) {
            ctx.setRequestUri(ctx.getUriInfo().getRequestUriBuilder()
                    .replacePath(InstanceIdentityController.PATH).build());
        }
    }
}
