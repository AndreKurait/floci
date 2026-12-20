package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AuthorizedRequestSnapshot;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.LaunchTemplate;

/** Retains the exact launch-template snapshot that passed this request's authorization. */
public final class Ec2RequestContext {

    private Ec2RequestContext() {
    }

    public static void setAuthorizedLaunchTemplate(RequestContext context, LaunchTemplate template) {
        context.setAuthorizedSnapshot(template);
    }

    public static LaunchTemplate authorizedLaunchTemplate(RequestContext context) {
        AuthorizedRequestSnapshot snapshot = context.getAuthorizedSnapshot();
        if (snapshot == null) {
            return null;
        }
        if (snapshot instanceof LaunchTemplate template) {
            return template;
        }
        throw new IllegalStateException("Unexpected authorized launch snapshot");
    }
}
