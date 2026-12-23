package io.floci.aws.core.common;

import io.floci.aws.core.common.PassedRoleMembers.Into;
import io.floci.aws.core.common.PassedRoleMembers.LaunchTemplate;
import io.floci.aws.core.common.PassedRoleMembers.Member;
import io.floci.aws.core.common.PassedRoleMembers.Step;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The member names the generated table of passed roles reads on its way to an operation's roles. */
public final class PassedRoleNames {

    private PassedRoleNames() {
    }

    /**
     * A member of {@code request}, one of {@code operation}, that stands where the table reads a role and whose name
     * differs from each the table reads there in case alone, such as a schedule's {@code Target.roleArn}. The keys of
     * a map a customer names, such as an input transformer's paths, are none.
     */
    public static Optional<String> misspelled(String operation, JsonNode request) {
        List<Member> members = PassedRoleMembers.of(operation);
        return members == null ? Optional.empty()
                : misspelled(members.stream().map(member -> Place.of(member, member.steps(), false)).toList(), request);
    }

    private static Optional<String> misspelled(List<Place> places, JsonNode value) {
        if (value.isArray()) {
            return value.valueStream().flatMap(element -> misspelled(places, element).stream()).findFirst();
        }
        Set<String> names = places.stream().flatMap(Place::names).collect(Collectors.toSet());
        return value.propertyNames().stream()
                .filter(name -> !names.contains(name) && names.stream().anyMatch(name::equalsIgnoreCase))
                .findFirst()
                .or(() -> value.properties().stream().flatMap(member -> misspelled(places.stream()
                        .filter(place -> place.leadsTo(member.getKey())).map(Place::next).toList(), member.getValue())
                        .stream()).findFirst());
    }

    /**
     * Where a walk along the path to {@code member} stands: before {@code steps}, or before any key of a map when
     * {@code anyKey}. A list's elements stand where the list does.
     */
    private record Place(Member member, List<Step> steps, boolean anyKey) {

        static Place of(Member member, List<Step> steps, boolean anyKey) {
            if (anyKey || steps.isEmpty() || steps.getFirst().name() != null) {
                return new Place(member, steps, anyKey);
            }
            return of(member, steps.subList(1, steps.size()), isMap(steps.getFirst()));
        }

        private static boolean isMap(Step step) {
            return step.into() == Into.MAP || step.into() == Into.KEY;
        }

        Stream<String> names() {
            if (anyKey) {
                return Stream.empty();
            }
            if (steps.isEmpty()) {
                LaunchTemplate template = member.launchTemplate();
                return template == null ? Stream.empty()
                        : Stream.of(template.id(), template.name(), template.version());
            }
            // The members beside a role that say whether it is one, such as an option setting's name.
            Stream<String> beside = steps.size() == 1 ? member.when().keySet().stream() : Stream.empty();
            return Stream.concat(Stream.of(steps.getFirst().name()), beside);
        }

        boolean leadsTo(String name) {
            return anyKey || !steps.isEmpty() && steps.getFirst().name().equals(name);
        }

        Place next() {
            return anyKey ? of(member, steps, false)
                    : of(member, steps.subList(1, steps.size()), isMap(steps.getFirst()));
        }
    }
}
