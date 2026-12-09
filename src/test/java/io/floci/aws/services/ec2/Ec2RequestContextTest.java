package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AuthorizedRequestSnapshot;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Ec2RequestContextTest {

    @Test
    void dispatchRetainsTheExactAuthorizedTemplate() {
        RequestContext context = new RequestContext();
        LaunchTemplate template = new LaunchTemplate();
        template.setLaunchTemplateName("authorized-template");

        Ec2RequestContext.setAuthorizedLaunchTemplate(context, template);
        assertSame(template, Ec2RequestContext.authorizedLaunchTemplate(context));
        Ec2RequestContext.setAuthorizedLaunchTemplate(context, null);
        assertNull(Ec2RequestContext.authorizedLaunchTemplate(context));
    }

    @Test
    void anotherSnapshotCannotTriggerTemplateReresolution() {
        RequestContext context = new RequestContext();
        context.setAuthorizedSnapshot(new ForeignSnapshot());

        assertThrows(IllegalStateException.class, () -> Ec2RequestContext.authorizedLaunchTemplate(context));
    }

    private static final class ForeignSnapshot implements AuthorizedRequestSnapshot {
    }
}
