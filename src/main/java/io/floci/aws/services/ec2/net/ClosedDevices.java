package io.floci.aws.services.ec2.net;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The devices of a protected namespace that no interface's policy holds: one Docker is about to add for an interface
 * being attached, one an earlier Floci left there and nothing has restored yet, or one being detached. The rules of the
 * primary interface hold for any device they do not name, so nothing passes by these until a policy of their own does.
 *
 * @param devices those whose name is known
 * @param own while Docker is about to add one, whose name nobody knows before: the namespace's own devices. Every other
 *            one that no policy names is closed then. Empty at any other time.
 */
public record ClosedDevices(Set<String> devices, Set<String> own) {
    public static final ClosedDevices NONE = new ClosedDevices(Set.of(), Set.of());

    public ClosedDevices {
        devices.forEach(VpcRoutingCommands::device);
        own.forEach(VpcRoutingCommands::device);
        devices = Set.copyOf(devices);
        own = Set.copyOf(own);
    }

    /**
     * The nftables matches of a closed device.
     *
     * @param field {@code iifname} or {@code oifname}
     * @param named the devices of the attached interfaces whose policy is in the same ruleset
     */
    public List<String> matches(String field, Collection<String> named) {
        List<String> matches = new ArrayList<>();
        for (String device : new TreeSet<>(devices)) {
            matches.add(field + " \"" + device + "\"");
        }
        if (!own.isEmpty()) {
            Set<String> open = new TreeSet<>(own);
            open.addAll(named);
            open.removeAll(devices);
            matches.add(field + " \"eth*\" " + field + " != { "
                    + open.stream().map(device -> "\"" + device + "\"").collect(Collectors.joining(", ")) + " }");
        }
        return matches;
    }
}
