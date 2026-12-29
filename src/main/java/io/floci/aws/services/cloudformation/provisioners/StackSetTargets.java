package io.floci.aws.services.cloudformation.provisioners;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a stack set has instances, or is to have them: the accounts of a self-managed one, or the root and
 * organizational units of a service-managed one with what is taken of them, each in some Regions.
 */
final class StackSetTargets {

    /** The Regions in which the same accounts of a target are taken. */
    record Part(String target, AccountSelection selection, List<String> regions) {
    }

    private final Map<String, Map<String, AccountSelection>> targets = new LinkedHashMap<>();

    static StackSetTargets of(Map<String, Map<String, AccountSelection>> targets) {
        StackSetTargets copy = new StackSetTargets();
        targets.forEach((target, regions) -> regions.forEach((region, selection) ->
                copy.add(target, List.of(region), selection)));
        return copy;
    }

    void add(String target, Collection<String> regions, AccountSelection selection) {
        Map<String, AccountSelection> held = targets.computeIfAbsent(target, ignored -> new LinkedHashMap<>());
        regions.forEach(region -> held.merge(region, selection, AccountSelection::or));
    }

    /** The selection of each Region by target. */
    Map<String, Map<String, AccountSelection>> asMap() {
        return targets;
    }

    AccountSelection in(String target, String region) {
        return targets.getOrDefault(target, Map.of()).getOrDefault(region, AccountSelection.NOTHING);
    }

    /** These with the selection {@code others} have where they have one. */
    StackSetTargets selectedAs(StackSetTargets others) {
        StackSetTargets selected = new StackSetTargets();
        targets.forEach((target, regions) -> regions.forEach((region, selection) -> {
            AccountSelection known = others.in(target, region);
            selected.add(target, List.of(region), known.takesNone() ? selection : known);
        }));
        return selected;
    }

    /** What of these {@code others} have not. */
    StackSetTargets without(StackSetTargets others) {
        StackSetTargets left = new StackSetTargets();
        targets.forEach((target, regions) -> regions.forEach((region, selection) -> {
            AccountSelection only = selection.without(others.in(target, region));
            if (!only.takesNone()) {
                left.add(target, List.of(region), only);
            }
        }));
        return left;
    }

    /** What both of them have. */
    StackSetTargets and(StackSetTargets others) {
        return without(without(others));
    }

    /** What of these another target of {@code others} has in the same Region. */
    StackSetTargets coveredBy(StackSetTargets others) {
        StackSetTargets covered = new StackSetTargets();
        targets.forEach((target, regions) -> regions.forEach((region, selection) -> {
            AccountSelection shared = others.targets.keySet().stream().filter(other -> !other.equals(target))
                    .map(other -> others.in(other, region)).reduce(AccountSelection.NOTHING, AccountSelection::or)
                    .and(selection);
            if (!shared.takesNone()) {
                covered.add(target, List.of(region), shared);
            }
        }));
        return covered;
    }

    /** The Regions of each target. */
    Map<String, Set<String>> regions() {
        Map<String, Set<String>> regions = new LinkedHashMap<>();
        targets.forEach((target, selections) -> regions.put(target, selections.keySet()));
        return regions;
    }

    /** Each set of Regions that a target, or several of them, has with the same selection. */
    Set<Set<String>> regionSets() {
        Set<Set<String>> sets = new LinkedHashSet<>();
        parts().forEach(part -> sets.add(new LinkedHashSet<>(part.regions())));
        return sets;
    }

    List<Part> parts() {
        List<Part> parts = new ArrayList<>();
        targets.forEach((target, regions) -> {
            Map<AccountSelection, List<String>> bySelection = new LinkedHashMap<>();
            regions.forEach((region, selection) ->
                    bySelection.computeIfAbsent(selection, ignored -> new ArrayList<>()).add(region));
            bySelection.forEach((selection, taken) -> parts.add(new Part(target, selection, taken)));
        });
        return parts;
    }
}
