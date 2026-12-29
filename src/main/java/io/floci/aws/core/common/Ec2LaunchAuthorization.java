package io.floci.aws.core.common;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.util.Map;

/** The version of a launch template that a launch is checked with, and takes. */
public final class Ec2LaunchAuthorization {

    private static final String TEMPLATE = Ec2LaunchAuthorization.class.getName() + ".template";

    private Ec2LaunchAuthorization() {
    }

    public static LaunchTemplate template(ContainerRequestContext context, Ec2Service service, String region) {
        LaunchTemplate captured = capturedTemplate(context);
        if (captured != null) {
            return captured;
        }
        Map<String, String> form = IamConditionContextResolver.formParameters(context);
        String id = form.get("LaunchTemplate.LaunchTemplateId");
        String name = form.get("LaunchTemplate.LaunchTemplateName");
        if (service == null || blank(id) && blank(name)) {
            return null;
        }
        LaunchTemplate template = service.launchTemplateForAuthorization(
                region, id, name, form.get("LaunchTemplate.Version"));
        context.setProperty(TEMPLATE, template);
        return template;
    }

    /** Resource and PassRole checks use the same resolved template version. */
    static LaunchTemplate capturedTemplate(ContainerRequestContext context) {
        return context.getProperty(TEMPLATE) instanceof LaunchTemplate template ? template : null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
