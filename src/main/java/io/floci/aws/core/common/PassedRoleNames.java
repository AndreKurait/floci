package io.floci.aws.core.common;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** The member names the generated table of passed roles reads on its way to an operation's roles. */
public final class PassedRoleNames {

    private PassedRoleNames() {
    }

    /** The names of {@code operation}'s request, such as {@code scheduler:CreateSchedule}'s, spelled as AWS does. */
    public static Set<String> of(String operation) {
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        Set<String> names = new HashSet<>();
        for (PassedRoleMembers.Member member : members == null ? List.<PassedRoleMembers.Member>of() : members) {
            member.steps().stream().map(PassedRoleMembers.Step::name).filter(Objects::nonNull).forEach(names::add);
            names.addAll(member.when().keySet());
            PassedRoleMembers.LaunchTemplate template = member.launchTemplate();
            if (template != null) {
                names.addAll(List.of(template.id(), template.name(), template.version()));
            }
        }
        return names;
    }
}
