package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.RequestConditionSpelling;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.function.Function;

/**
 * The version of a launch template that a group's request names without one, "The default value is $Default", so that
 * {@code autoscaling:LaunchTemplateVersionSpecified} holds of it what it holds of a request naming that. Each override of
 * a mixed instances policy may name a template of its own.
 */
@ApplicationScoped
public class AutoScalingOmittedMembers implements RequestConditionSpelling {

    private static final String VERSION = "LaunchTemplateSpecification.Version";
    private static final String OWN_VERSION = "LaunchTemplate.Version";

    @Override
    public String namespace() {
        return "autoscaling";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    @Override
    public List<String> omitted(String action, String member, Function<String, List<String>> values) {
        if (!member.endsWith(VERSION) && !member.equals(OWN_VERSION)) {
            return List.of();
        }
        String template = member.substring(0, member.lastIndexOf('.') + 1);
        long named = given(values, template + "LaunchTemplateId") + given(values, template + "LaunchTemplateName");
        return named > given(values, member)
                ? AutoScalingService.launchTemplateVersionSelector(null) : List.of();
    }

    private static long given(Function<String, List<String>> values, String member) {
        return values.apply(member).stream().filter(value -> value != null && !value.isBlank()).count();
    }
}
