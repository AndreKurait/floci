package io.floci.aws.services.ec2.net;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler.ControlConnection;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler.ControlListener;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Linux commands for owned namespaces; no command addresses the Docker host. */
final class VpcRoutingCommands {
    private static final String NATIVE_API_TRANSLATION =
            "meta l4proto tcp ct direction original ct status dnat ct original ip daddr "
                    + EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;
    /** Where an ECS task reaches its role credentials and task metadata, port 80. */
    static final String ECS_TASK_ENDPOINT_ADDRESS = "169.254.170.2";

    private static final String ENDPOINT_CHAINS = """
            add table inet floci_vpc_routes
            add chain inet floci_vpc_routes ingress { type filter hook input priority -5; policy drop; }
            add chain inet floci_vpc_routes egress { type filter hook output priority -5; policy drop; }
            """;
    private static final String NAT_CHAINS = """
            add table inet floci_public_nat
            add chain inet floci_public_nat forwarding { type filter hook forward priority -5; policy drop; }
            add chain inet floci_public_nat incoming { type filter hook input priority -5; policy drop; }
            add chain inet floci_public_nat local_output { type filter hook output priority -5; policy drop; }
            add chain inet floci_public_nat outgoing { type nat hook postrouting priority srcnat; }
            """;
    private static final String API_CHAINS = """
            add table inet floci_public_api
            add chain inet floci_public_api ingress { type filter hook input priority -5; policy drop; }
            add chain inet floci_public_api egress { type filter hook output priority -5; policy drop; }
            """;
    /**
     * Compares the routes in {@code $wanted} with those the kernel has: {@code $changes} are the lines for
     * {@code ip -batch} that make the difference, {@code $closed} their destinations, each followed by a comma. The
     * shell splits both lists itself: BusyBox's {@code read} forgets the part of a line that it has when a child ends
     * while it waits for the rest, and what is left of an address can be another one. A list with anything but a whole
     * address or range in front of a route ends the script before it changes anything.
     *
     * <p>{@code $ranges} has a rule of its own for each range to close: nft refuses a set in which one element holds
     * another, and a namespace may give up the routes to single addresses for one to their range. That one comes before
     * the others go, and goes after they have come, so a destination that keeps its way is never without a route.
     */
    private static final String ROUTE_CHANGES = """
            line='
            '
            kept=' ' closed= ranges= changes= last=
            whole() {
              address=${destination%%/*} size=32
              case "$destination" in */*) size=${destination#*/} ;; esac
              case "$size" in [0-9]|[12][0-9]|3[0-2]) ;; *) address= ;; esac
              [ "$way" != "$route" ] || address=
              case "$address" in
                *[!0-9.]*|.*|*.|*..*|*.*.*.*.*) ;;
                *.*.*.*) return 0 ;;
              esac
              printf 'A route without a whole address: %s\\n' "$route" >&2
              exit 1
            }
            close() {
              if [ "$size" != 32 ]; then
                rule="insert rule $exit ip daddr $destination counter drop$line"
                case "$line$ranges" in *"$line$rule"*) ;; *) ranges="$ranges$rule" ;; esac
                return 0
              fi
              case " $closed" in *" $destination, "*) ;; *) closed="$closed$destination, " ;; esac
            }
            found=$(ip -4 route show table main proto 186)
            set -f
            IFS=$line
            for route in $found; do
              route=${route% }
              destination=${route%% *} way=${route#* }
              destination=${destination%/32}
              whole
              case "$wanted" in
                *"$line$destination $way$line"*) kept="$kept$destination "; continue ;;
                *"$line$destination "*) ;;
                *) if [ "$size" = 32 ]; then changes="${changes}route del $address/32 proto 186$line"
                   else last="${last}route del $destination proto 186$line"; fi ;;
              esac
              close
            done
            for route in $wanted; do
              destination=${route%% *} way=${route#* }
              whole
              case "$kept" in *" $destination "*) continue ;; esac
              if [ "$size" = 32 ]; then changes="${changes}route replace $address/32 $way proto 186$line"
              else changes="route replace $destination $way proto 186$line$changes"; fi
              close
            done
            changes="$changes$last"
            unset IFS
            set +f
            """;

    /** Linux takes at most 128 KiB as one argument of a program; a script has ASCII characters only. */
    static final int ARGUMENT_LENGTH = 64 * 1024;

    private VpcRoutingCommands() {}

    /**
     * The command that runs {@code first} and then {@code script}, which grows with the callers and routes of a
     * namespace: a long one goes in several arguments, which the shell puts together again. It then starts no other
     * program with all of it. It reads them from no child: one that a signal interrupts while it writes into a full
     * pipe loses a part of the script. What the script finds as {@code $1} and so on are the {@code arguments}.
     */
    static String[] shell(String first, String script, String... arguments) {
        List<String> parts = new ArrayList<>();
        StringBuilder whole = new StringBuilder();
        for (int start = 0; start < script.length(); start += ARGUMENT_LENGTH) {
            parts.add(script.substring(start, Math.min(script.length(), start + ARGUMENT_LENGTH)));
            whole.append("${").append(parts.size()).append('}');
        }
        String shift = arguments.length == 0 ? "" : "shift " + parts.size() + "\n";
        List<String> command = new ArrayList<>(List.of("sh", "-c", first + "eval \"" + shift + whole + "\"", "sh"));
        command.addAll(parts);
        command.addAll(List.of(arguments));
        return command.toArray(String[]::new);
    }

    record Hop(String destination, String gateway, String device, boolean replyOnly) {
        Hop {
            destination = destination.contains("/") ? VpcRouteSelection.cidr(destination).toString()
                    : VpcRouteSelection.ipv4(destination);
            gateway = VpcRouteSelection.ipv4(gateway);
            device = VpcRoutingCommands.device(device);
        }

        boolean toRange() {
            return destination.contains("/");
        }
    }

    record LocalRoute(Cidr4 destination, boolean allowed) {}

    record NativeApi(String upstreamAddress, int httpPort, int httpsPort, String publicDevice) {
        NativeApi {
            upstreamAddress = VpcRouteSelection.ipv4(upstreamAddress);
            publicDevice = device(publicDevice);
            if (EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS.equals(upstreamAddress)
                    || EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS.equals(upstreamAddress)) {
                throw new IllegalArgumentException("Native public AWS APIs require a distinct upstream address");
            }
            if (httpPort < 1 || httpPort > 65535 || httpsPort < 1 || httpsPort > 65535) {
                throw new IllegalArgumentException("Native public AWS APIs require valid upstream TCP ports");
            }
        }
    }

    /** The addresses of one or more VPC endpoints and the public API backends their ports 80 and 443 reach. */
    record GatewayApi(List<String> addresses, String httpAddress, int httpPort, String httpsAddress, int httpsPort) {
        GatewayApi {
            addresses = addresses.stream().map(VpcRouteSelection::ipv4).toList();
            httpAddress = VpcRouteSelection.ipv4(httpAddress);
            httpsAddress = VpcRouteSelection.ipv4(httpsAddress);
            if (httpPort < 1 || httpPort > 65535 || httpsPort < 1 || httpsPort > 65535) {
                throw new IllegalArgumentException("Gateway endpoint backends require valid TCP ports");
            }
        }
    }

    /**
     * Forgets the hardware addresses of next hops. {@code ip} removes an entry again as long as it finds one, at most ten
     * times, and then fails. A namespace that sends meanwhile makes its entry anew each time, from an answer that is as
     * new as this command wants it, so that failure is none. {@code -force} goes on to the next hop after it. Every other end of
     * {@code ip}, one without a message or by a signal too, ends the script.
     *
     * <p>BusyBox writes a list of more than 4 KiB from a child of the shell. A shell with one command in a substitution
     * becomes that command, which leaves the child to the container's first process as a dead one. So it has a second.
     */
    private static String forgetNeighbors(List<String> neighbors) {
        if (neighbors.isEmpty()) {
            return "";
        }
        StringBuilder script = new StringBuilder("said=$(ip -4 -force -batch - 2>&1 <<FLOCI_NEIGHBORS\n");
        neighbors.forEach(neighbor -> script.append("neigh flush to ").append(neighbor).append('\n'));
        return script.append("""
                FLOCI_NEIGHBORS
                exit $?) || {
                  failed=$? again=
                  set -f
                  IFS='
                '
                  for message in $said; do
                    case "$message" in
                      *'Flush not complete'*) again=1 ;;
                      ''|'Command failed -:'*) ;;
                      *) again=; break ;;
                    esac
                  done
                  unset IFS
                  set +f
                  [ -n "$again" ] && [ "$failed" -lt 128 ] || { printf '%s\\n' "$said" >&2; exit "$failed"; }
                }
                """).toString();
    }

    /** Closes a namespace that is registered, in one exec with {@code command}, which runs only if that succeeds. */
    static String guardedEndpoint(String command) {
        return endpointGuard() + command;
    }

    /** Closes the namespace: one that has no policy yet, is on its way out, or holds an unknown part of a policy. */
    static String endpointGuard() {
        return "set -eu\n" + nft(ENDPOINT_CHAINS + """
                flush chain inet floci_vpc_routes ingress
                flush chain inet floci_vpc_routes egress
                """);
    }

    /**
     * Brings a namespace to the given routes and rules from whatever it has, and interrupts nothing that stays the same.
     * The new rules come first and replace the old ones in one transaction, so what they withdraw is closed at once. A
     * route has no such step: the same transaction closes the destinations whose route is new, another one or gone, and
     * no others, and a second one opens them once their routes are written. An {@code ip} command waits for a lock that
     * Docker holds while it makes and removes interfaces, often a tenth of a second, and a workload whose first packet is
     * dropped meanwhile sends it again only after a second. A command that fails ends the script, with those
     * destinations still closed.
     *
     * <p>A namespace without a rule is closed, by its guard or because it is new. It has nothing to interrupt, so it gets
     * its rules only once all routes are written, and stays closed when a command fails or the script is killed. One that
     * does not say what it has is closed for that time as well, so that what a change withdraws is never left open.
     *
     * @param chains makes the table and its chains where they are missing, each dropping what no rule accepts
     * @param exit the chain that everything leaving the namespace passes
     * @param routes for each destination, the rest of its route as {@code ip route} takes and prints it
     * @param neighbors the next hops whose hardware address may have changed, each with its device
     * @param commands what else {@code ip} has to do, before the routes
     */
    private static String change(String chains, String exit, Map<String, String> routes, List<String> neighbors,
                                 List<String> commands, String rules) {
        StringBuilder script = new StringBuilder("set -eu\nwanted='\n");
        routes.forEach((destination, way) -> script.append(destination).append(' ').append(way).append('\n'));
        script.append("'\nexit='").append(exit).append("'\n").append(ROUTE_CHANGES)
                // No pipe feeds nft: a shell takes no notice when what writes into one fails, and nft accepts nothing at all.
                .append("guard='").append(chains).append("flush table ").append(exit, 0, exit.lastIndexOf(' '))
                .append("\n'\nrules='").append(chains).append(rules).append("'\n")
                // Every rule in this chain counts its packets.
                .append("shut=\ncase \"$(nft list chain ").append(exit)
                .append(" 2>/dev/null)\" in *counter*) first=$rules ;; *) first=$guard shut=1 ;; esac\n")
                // Inserted last, so ahead of every rule that accepts.
                .append("drop=\n[ -n \"$shut\" ] || [ -z \"$closed\" ] || drop=\"insert rule ").append(exit)
                .append(" ip daddr { ${closed%, } } counter drop\"\n")
                .append("[ -n \"$shut\" ] || drop=\"$ranges$drop\"\n")
                .append("nft -f - <<FLOCI_RULES\n$first$drop\nFLOCI_RULES\n")
                .append(forgetNeighbors(neighbors));
        if (commands.isEmpty()) {
            script.append("[ -z \"$changes\" ] || ");
        }
        script.append("ip -4 -batch - <<FLOCI_ROUTES\n");
        commands.forEach(command -> script.append(command).append('\n'));
        return script.append("$changes\nFLOCI_ROUTES\n")
                .append("[ -z \"$closed$ranges$shut\" ] || nft -f - <<FLOCI_RULES\n$rules\nFLOCI_RULES\n").toString();
    }

    private static void appendResolverEgress(StringBuilder rules, List<String> resolvers) {
        for (String resolver : resolvers) {
            if (!resolver.contains(":")) {
                String address = VpcRouteSelection.ipv4(resolver);
                rules.append("add rule inet floci_vpc_routes egress ip daddr ").append(address)
                        .append(" udp dport 53 counter accept\n")
                        .append("add rule inet floci_vpc_routes egress ip daddr ").append(address)
                        .append(" tcp dport 53 counter accept\n");
            }
        }
    }

    static String endpoint(String privateAddress, String privateDevice, List<LocalRoute> localRoutes, List<Hop> hops,
                           List<String> deniedDestinations, List<String> resolvers, List<ControlConnection> controls,
                           boolean instanceMetadataAllowed, String publicDevice, List<String> inboundPublicSources) {
        return endpoint(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, List.of());
    }

    static String endpoint(String privateAddress, String privateDevice, List<LocalRoute> localRoutes, List<Hop> hops,
                           List<String> deniedDestinations, List<String> resolvers, List<ControlConnection> controls,
                           boolean instanceMetadataAllowed, String publicDevice, List<String> inboundPublicSources,
                           List<ControlListener> listeners) {
        return endpoint(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, null, null);
    }

    static String endpoint(String privateAddress, String privateDevice, List<LocalRoute> localRoutes, List<Hop> hops,
                           List<String> deniedDestinations, List<String> resolvers, List<ControlConnection> controls,
                           boolean instanceMetadataAllowed, String publicDevice, List<String> inboundPublicSources,
                           List<ControlListener> listeners, NativeApi nativeApi) {
        return endpoint(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi, null);
    }

    static String endpoint(String privateAddress, String privateDevice, List<LocalRoute> localRoutes, List<Hop> hops,
                           List<String> deniedDestinations, List<String> resolvers, List<ControlConnection> controls,
                           boolean instanceMetadataAllowed, String publicDevice, List<String> inboundPublicSources,
                           List<ControlListener> listeners, VpcFrontendIngress frontend) {
        return endpoint(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, null, frontend);
    }

    static String endpoint(String privateAddress, String privateDevice, List<LocalRoute> localRoutes, List<Hop> hops,
                           List<String> deniedDestinations, List<String> resolvers, List<ControlConnection> controls,
                           boolean instanceMetadataAllowed, String publicDevice, List<String> inboundPublicSources,
                           List<ControlListener> listeners, NativeApi nativeApi, VpcFrontendIngress frontend) {
        return endpointWithFrontends(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi,
                frontend == null ? List.of() : List.of(frontend));
    }

    static String endpointWithFrontends(String privateAddress, String privateDevice, List<LocalRoute> localRoutes,
                                        List<Hop> hops, List<String> deniedDestinations, List<String> resolvers,
                                        List<ControlConnection> controls, boolean instanceMetadataAllowed,
                                        String publicDevice, List<String> inboundPublicSources,
                                        List<ControlListener> listeners, NativeApi nativeApi,
                                        List<VpcFrontendIngress> frontends) {
        return endpointWithFrontends(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi,
                frontends, null);
    }

    static String endpointWithFrontends(String privateAddress, String privateDevice, List<LocalRoute> localRoutes,
                                        List<Hop> hops, List<String> deniedDestinations, List<String> resolvers,
                                        List<ControlConnection> controls, boolean instanceMetadataAllowed,
                                        String publicDevice, List<String> inboundPublicSources,
                                        List<ControlListener> listeners, NativeApi nativeApi,
                                        List<VpcFrontendIngress> frontends, VpcPublicInstanceIngress instanceIngress) {
        return endpointWithFrontends(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi,
                frontends, instanceIngress, List.of());
    }

    /**
     * As above, with the VPC's IPv6 blocks. A VPC's local route covers its IPv6 CIDR blocks as well as its IPv4
     * ones, so a guest carrying its ENI IPv6 (guest IPv6) reaches another member of its VPC directly on its VPC
     * interface, after resolving it by neighbor discovery there.
     */
    static String endpointWithFrontends(String privateAddress, String privateDevice, List<LocalRoute> localRoutes,
                                        List<Hop> hops, List<String> deniedDestinations, List<String> resolvers,
                                        List<ControlConnection> controls, boolean instanceMetadataAllowed,
                                        String publicDevice, List<String> inboundPublicSources,
                                        List<ControlListener> listeners, NativeApi nativeApi,
                                        List<VpcFrontendIngress> frontends, VpcPublicInstanceIngress instanceIngress,
                                        List<String> localIpv6Routes) {
        return endpointWithFrontends(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi,
                frontends, instanceIngress, localIpv6Routes, List.of(), ClosedDevices.NONE, Map.of(), "");
    }

    /**
     * The device of an interface that was attached to the running instance, and the routes of its own subnet, the most
     * specific first. They alone decide what leaves by it: a destination that none allows is dropped.
     */
    record AttachedInterface(String device, List<LocalRoute> routes) {}

    /**
     * As above, with the interfaces that were attached to the running instance, the devices that carry none, and what the
     * namespace's address translation adds to the routes and, in the same transaction, to the rules.
     */
    static String endpointWithFrontends(String privateAddress, String privateDevice, List<LocalRoute> localRoutes,
                                        List<Hop> hops, List<String> deniedDestinations, List<String> resolvers,
                                        List<ControlConnection> controls, boolean instanceMetadataAllowed,
                                        String publicDevice, List<String> inboundPublicSources,
                                        List<ControlListener> listeners, NativeApi nativeApi,
                                        List<VpcFrontendIngress> frontends, VpcPublicInstanceIngress instanceIngress,
                                        List<String> localIpv6Routes, List<AttachedInterface> attached,
                                        ClosedDevices closed, Map<String, String> translatedRoutes,
                                        String translations) {
        return endpointWithFrontends(privateAddress, privateDevice, localRoutes, hops, deniedDestinations, resolvers,
                controls, instanceMetadataAllowed, publicDevice, inboundPublicSources, listeners, nativeApi,
                frontends, instanceIngress, localIpv6Routes, attached, closed, translatedRoutes, translations, null);
    }

    /** As above, with the way of a guest's IPv6 beyond {@code localIpv6Routes}, null without IPv6. */
    static String endpointWithFrontends(String privateAddress, String privateDevice, List<LocalRoute> localRoutes,
                                        List<Hop> hops, List<String> deniedDestinations, List<String> resolvers,
                                        List<ControlConnection> controls, boolean instanceMetadataAllowed,
                                        String publicDevice, List<String> inboundPublicSources,
                                        List<ControlListener> listeners, NativeApi nativeApi,
                                        List<VpcFrontendIngress> frontends, VpcPublicInstanceIngress instanceIngress,
                                        List<String> localIpv6Routes, List<AttachedInterface> attached,
                                        ClosedDevices closed, Map<String, String> translatedRoutes,
                                        String translations, VpcGuestIpv6Routes guestIpv6) {
        String source = VpcRouteSelection.ipv4(privateAddress);
        // A retained namespace can cache the retired MAC of a recreated next hop.
        List<String> refresh = hops.stream()
                .map(hop -> hop.gateway() + "/32 dev " + hop.device()).distinct().toList();
        Map<String, String> routes = new LinkedHashMap<>();
        for (Hop hop : hops) {
            routes.put(hop.destination(), "via " + hop.gateway() + " dev " + hop.device() + " src " + source);
        }
        // A route lookup must reach OUTPUT for its drop policy to model a packet timeout.
        for (String destination : deniedDestinations) {
            routes.put(VpcRouteSelection.ipv4(destination), direct(privateDevice, source));
        }
        routes.putAll(translatedRoutes);
        StringBuilder rules = new StringBuilder("flush chain inet floci_vpc_routes ingress\n")
                .append("flush chain inet floci_vpc_routes egress\n")
                .append("add rule inet floci_vpc_routes egress oifname lo counter accept\n");
        // Before the primary interface's rules, most of which hold for any device: the two VPCs' ranges may overlap.
        for (AttachedInterface each : attached) {
            String leaving = "add rule inet floci_vpc_routes egress oifname \"" + device(each.device()) + "\" ";
            for (LocalRoute route : each.routes()) {
                rules.append(leaving).append("ip daddr ").append(route.destination())
                        .append(route.allowed() ? " counter accept\n" : " counter drop\n");
            }
            rules.append(leaving).append("counter drop\n");
        }
        for (String match : closed.matches("oifname", attached.stream().map(AttachedInterface::device).toList())) {
            rules.append("add rule inet floci_vpc_routes egress ").append(match).append(" counter drop\n");
        }
        if (frontends.size() > 1) {
            appendFrontendControls(rules, resolvers, controls, listeners);
        } else if (instanceIngress != null) {
            // Floci reaches them at the address that is an instance's public one to the rules below.
            appendListeners(rules, listeners);
        }
        for (VpcFrontendIngress frontend : frontends) {
            frontend.appendIngress(rules);
            frontend.appendReply(rules);
        }
        if (instanceIngress != null) {
            instanceIngress.append(rules);
        }
        if (publicDevice != null) {
            String device = device(publicDevice);
            for (String address : inboundPublicSources) {
                rules.append("add rule inet floci_vpc_routes ingress iifname \"").append(device)
                        .append("\" ip saddr ").append(VpcRouteSelection.ipv4(address)).append(" counter accept\n");
            }
            rules.append("add rule inet floci_vpc_routes ingress iifname \"").append(device)
                    .append("\" counter drop\n");
        }
        if (guestIpv6 != null) {
            guestIpv6.appendIngress(rules);
        }
        rules.append("add rule inet floci_vpc_routes ingress counter accept\n");
        if (instanceMetadataAllowed) {
            // OUTPUT DNAT has already selected the metadata server. Keep the original
            // link-local destination check so its direct backend listener is not exempt.
            rules.append("add rule inet floci_vpc_routes egress meta l4proto tcp"
                    + " ct original ip daddr 169.254.169.254 ct original proto-dst 80 counter accept\n");
        }
        // The ECS credentials and task metadata endpoint. AWS route tables never carry it, and the
        // security-group ruleset admits it for the same reason; a namespace without a link-local
        // address on the endpoint's network has no route to it anyway.
        rules.append("add rule inet floci_vpc_routes egress ip daddr ").append(ECS_TASK_ENDPOINT_ADDRESS)
                .append(" tcp dport 80 counter accept\n");
        // The same endpoint after the namespace's output hook rewrote it to the credentials proxy's address.
        rules.append("add rule inet floci_vpc_routes egress meta l4proto tcp ct direction original ct status dnat"
                + " ct original ip daddr ").append(ECS_TASK_ENDPOINT_ADDRESS)
                .append(" ct original proto-dst 80 counter accept\n");
        appendNativeApiRoute(rules, nativeApi);
        appendResolverEgress(rules, resolvers);
        for (ControlConnection control : controls) {
            if (!control.address().contains(":")) {
                rules.append("add rule inet floci_vpc_routes egress ip daddr ")
                        .append(VpcRouteSelection.ipv4(control.address())).append(" tcp dport ")
                        .append(control.port()).append(" counter accept\n");
            }
        }
        for (ControlListener listener : listeners) {
            String family = listener.controllerAddress().contains(":") ? "ip6" : "ip";
            rules.append("add rule inet floci_vpc_routes egress ").append(family).append(" daddr ")
                    .append(listener.controllerAddress()).append(" tcp sport ").append(listener.port())
                    .append(" ct direction reply ct original ").append(family).append(" saddr ")
                    .append(listener.controllerAddress()).append(" ct original proto-dst ")
                    .append(listener.port()).append(" counter accept\n");
        }
        hops.stream().filter(hop -> !hop.toRange()).forEach(hop -> appendHop(rules, hop));
        for (String destination : deniedDestinations) {
            rules.append("add rule inet floci_vpc_routes egress ip daddr ")
                    .append(VpcRouteSelection.ipv4(destination)).append(" counter drop\n");
        }
        // Behind the denied addresses, which may lie in the range.
        hops.stream().filter(Hop::toRange).forEach(hop -> appendHop(rules, hop));
        for (LocalRoute route : localRoutes) {
            rules.append("add rule inet floci_vpc_routes egress ip daddr ").append(route.destination())
                    .append(route.allowed() ? " counter accept\n" : " counter drop\n");
        }
        if (!localIpv6Routes.isEmpty()) {
            rules.append("add rule inet floci_vpc_routes egress oifname \"").append(device(privateDevice))
                    .append("\" ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } counter accept\n");
            for (String block : localIpv6Routes) {
                rules.append("add rule inet floci_vpc_routes egress oifname \"").append(device(privateDevice))
                        .append("\" ip6 daddr ").append(block).append(" counter accept\n");
            }
        }
        if (guestIpv6 != null) {
            guestIpv6.appendEgress(rules);
        }
        rules.append("add rule inet floci_vpc_routes egress counter drop\n");
        return change(ENDPOINT_CHAINS, "inet floci_vpc_routes egress", routes, refresh, List.of(), rules + translations);
    }

    private static void appendHop(StringBuilder rules, Hop hop) {
        rules.append("add rule inet floci_vpc_routes egress ip daddr ").append(hop.destination())
                .append(" oifname \"").append(hop.device()).append("\" ");
        if (hop.replyOnly()) {
            rules.append("ct state established,related ");
        }
        rules.append("counter accept\n");
    }

    /** The rest of a route that leaves by {@code device} without a gateway. */
    private static String direct(String device, String source) {
        return "dev " + device(device) + " scope link src " + source;
    }

    private static void appendFrontendControls(StringBuilder rules, List<String> resolvers,
                                                List<ControlConnection> controls, List<ControlListener> listeners) {
        // These are the protected service's exact control tuples, not client-supplied identities.
        // A frontend on its control interface must still receive replies to its own connections.
        for (ControlConnection control : controls) {
            if (!control.address().contains(":")) {
                rules.append("add rule inet floci_vpc_routes ingress ip saddr ").append(control.address())
                        .append(" tcp sport ").append(control.port())
                        .append(" ct direction reply ct original ip daddr ").append(control.address())
                        .append(" ct original proto-dst ").append(control.port()).append(" counter accept\n");
            }
        }
        for (String resolver : resolvers) {
            if (!resolver.contains(":")) {
                String address = VpcRouteSelection.ipv4(resolver);
                for (String protocol : List.of("udp", "tcp")) {
                    rules.append("add rule inet floci_vpc_routes ingress ip saddr ").append(address)
                            .append(' ').append(protocol).append(" sport 53 ct direction reply")
                            .append(" ct original ip daddr ").append(address)
                            .append(" ct original proto-dst 53 counter accept\n");
                }
            }
        }
        appendListeners(rules, listeners);
    }

    private static void appendListeners(StringBuilder rules, List<ControlListener> listeners) {
        for (ControlListener listener : listeners) {
            if (!listener.controllerAddress().contains(":")) {
                rules.append("add rule inet floci_vpc_routes ingress ip saddr ").append(listener.controllerAddress())
                        .append(" tcp dport ").append(listener.port()).append(" counter accept\n")
                        .append("add rule inet floci_vpc_routes egress ip daddr ").append(listener.controllerAddress())
                        .append(" tcp sport ").append(listener.port())
                        .append(" ct direction reply ct original ip saddr ").append(listener.controllerAddress())
                        .append(" ct original proto-dst ").append(listener.port()).append(" counter accept\n");
            }
        }
    }

    private static void appendNativeApiRoute(StringBuilder rules, NativeApi api) {
        if (api != null) {
            for (int port : List.of(80, 443)) {
                int upstreamPort = port == 80 ? api.httpPort() : api.httpsPort();
                rules.append("add rule inet floci_vpc_routes egress ").append(NATIVE_API_TRANSLATION)
                        .append(" ct original proto-dst ").append(port)
                        .append(" ip daddr ").append(api.upstreamAddress())
                        .append(" tcp dport ").append(upstreamPort).append(" counter accept\n");
            }
        }
        // A retired route also denies existing translations before physical-address exceptions.
        rules.append("add rule inet floci_vpc_routes egress ").append(NATIVE_API_TRANSLATION).append(" counter drop\n");
    }

    /**
     * Drops what would go on through this namespace to {@code internal}, the private address that {@code table}
     * translates its public one to. The namespace has that address, so nothing does, unless its VPC network was taken
     * away while it still runs. Then a packet for the public address would leave by another network's default route,
     * and on to the host's, with the address of the NAT gateway that sent it.
     */
    private static String keptInside(String table, String internal) {
        return "add chain ip " + table + " forwarded { type filter hook forward priority filter; }\n"
                + "flush chain ip " + table + " forwarded\n"
                + (internal == null ? ""
                        : "add rule ip " + table + " forwarded ip daddr " + internal + " counter drop\n");
    }

    static String publicAddress(String publicAddress, String privateAddress, String publicDevice) {
        String external = VpcRouteSelection.ipv4(publicAddress);
        String internal = VpcRouteSelection.ipv4(privateAddress);
        String device = device(publicDevice);
        return "set -eu\nip -4 route flush default dev " + device + "\n"
                + "ip -4 address replace " + external + "/32 dev lo\n"
                + nft("add table ip floci_public_address\n"
                + "add chain ip floci_public_address incoming { type nat hook prerouting priority dstnat; }\n"
                + "add chain ip floci_public_address outgoing { type nat hook postrouting priority srcnat; }\n"
                + "flush chain ip floci_public_address incoming\n"
                + "flush chain ip floci_public_address outgoing\n"
                + keptInside("floci_public_address", internal)
                + "add rule ip floci_public_address incoming iifname \"" + device + "\" ip daddr "
                + external + " dnat to " + internal + "\n"
                + "add rule ip floci_public_address outgoing oifname \"" + device + "\" ip saddr "
                + internal + " snat to " + external + "\n");
    }

    /**
     * Gives what leaves by the VPC's interface the namespace's VPC address. A connection takes its own address when it
     * begins, from the route that its destination has then. One to a public address that no route leads to yet, such as
     * that of an instance which has just started, takes {@code controlAddress}, on whose network Docker gave that
     * address out, and keeps it: by the route that comes a moment later its packets would leave with an address that
     * the VPC does not have, and no gateway would take them, however often they are sent again.
     *
     * <p>The kernel asks this chain about the first packet of each connection that it does not know. The last rule of
     * the namespace's egress chain drops what has no route yet, before the kernel keeps the connection, so the repeat
     * that goes by the new route is a first packet again. No namespace is made without {@code controlAddress}, an IPv4
     * address, and its device is never the VPC's: each Docker network has one of its own.
     */
    static String vpcSource(String privateAddress, String controlAddress, String privateDevice) {
        String internal = VpcRouteSelection.ipv4(privateAddress);
        String control = VpcRouteSelection.ipv4(controlAddress);
        return """
                add table ip floci_vpc_source
                add chain ip floci_vpc_source outgoing { type nat hook postrouting priority srcnat; }
                flush chain ip floci_vpc_source outgoing
                """ + (internal.equals(control) ? "" : "add rule ip floci_vpc_source outgoing oifname \""
                + device(privateDevice) + "\" ip saddr " + control + " snat to " + internal + "\n");
    }

    static String publicInstanceSource(String privateAddress, String publicAddress, String publicDevice) {
        return publicInstanceSource(privateAddress, publicAddress, publicDevice,
                List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS));
    }

    static String publicInstanceSource(String privateAddress, String publicAddress, String publicDevice,
                                       List<String> destinations) {
        return publicInstanceSources(privateAddress, publicAddress, publicAddress == null ? List.of()
                : destinations.stream().map(destination -> new Hop(destination, destination, publicDevice, false))
                        .toList());
    }

    static String publicInstanceSources(String privateAddress, String publicAddress, List<Hop> destinations) {
        return publicInstanceSources(privateAddress, publicAddress, List.of(), destinations);
    }

    static String publicInstanceSources(String privateAddress, String publicAddress, List<String> incomingDevices,
                                        List<Hop> destinations) {
        StringBuilder rules = new StringBuilder("""
                add table ip floci_instance_api
                add chain ip floci_instance_api incoming { type nat hook prerouting priority dstnat; }
                add chain ip floci_instance_api outgoing { type nat hook postrouting priority srcnat; }
                flush chain ip floci_instance_api incoming
                flush chain ip floci_instance_api outgoing
                """);
        rules.append(keptInside("floci_instance_api",
                publicAddress == null ? null : VpcRouteSelection.ipv4(privateAddress)));
        if (publicAddress != null) {
            String external = VpcRouteSelection.ipv4(publicAddress);
            String internal = VpcRouteSelection.ipv4(privateAddress);
            for (String incoming : incomingDevices.stream().map(VpcRoutingCommands::device).distinct().sorted().toList()) {
                rules.append("add rule ip floci_instance_api incoming iifname \"").append(incoming)
                        .append("\" ip daddr ").append(external).append(" dnat to ").append(internal).append('\n');
            }
            for (Hop destination : destinations.stream().filter(hop -> !hop.replyOnly()).distinct()
                    .sorted(Comparator.comparing(Hop::destination).thenComparing(Hop::device)).toList()) {
                rules.append("add rule ip floci_instance_api outgoing oifname \"").append(destination.device())
                        .append("\" ip saddr ").append(internal).append(" ip daddr ").append(destination.destination())
                        .append(" snat to ").append(external).append('\n');
            }
        }
        return rules.toString();
    }

    /** Keep both translation directions in the caller namespace; filters inspect the original API tuple. */
    static String nativePublicApi(String privateAddress, String publicAddress, NativeApi api) {
        StringBuilder rules = new StringBuilder("""
                add table ip floci_native_api
                add chain ip floci_native_api destination { type nat hook output priority dstnat; }
                add chain ip floci_native_api egress { type filter hook postrouting priority filter; }
                add chain ip floci_native_api source { type nat hook postrouting priority srcnat; }
                flush chain ip floci_native_api destination
                flush chain ip floci_native_api egress
                flush chain ip floci_native_api source
                """);
        if (api != null) {
            String original = EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;
            String logical = VpcRouteSelection.ipv4(privateAddress);
            String external = VpcRouteSelection.ipv4(publicAddress);
            for (int port : List.of(80, 443)) {
                int upstreamPort = port == 80 ? api.httpPort() : api.httpsPort();
                rules.append("add rule ip floci_native_api destination ip daddr ").append(original)
                        .append(" tcp dport ").append(port).append(" dnat to ")
                        .append(api.upstreamAddress()).append(':').append(upstreamPort).append('\n');
                // OUTPUT retains the original route's device after DNAT; POSTROUTING has the actual device.
                rules.append("add rule ip floci_native_api egress ").append(NATIVE_API_TRANSLATION)
                        .append(" ct original proto-dst ").append(port)
                        .append(" ip daddr ").append(api.upstreamAddress())
                        .append(" tcp dport ").append(upstreamPort)
                        .append(" oifname \"").append(api.publicDevice()).append("\" counter accept\n");
                rules.append("add rule ip floci_native_api source oifname \"").append(api.publicDevice())
                        .append("\" ip saddr ").append(logical).append(" ip daddr ").append(api.upstreamAddress())
                        .append(" tcp dport ").append(upstreamPort)
                        .append(" ct original ip daddr ").append(original)
                        .append(" ct original proto-dst ").append(port)
                        .append(" snat to ").append(external).append('\n');
            }
        }
        rules.append("add rule ip floci_native_api egress ").append(NATIVE_API_TRANSLATION).append(" counter drop\n");
        return rules.toString();
    }

    /** The routes of {@link #gatewayApi}'s destinations: they leave by the caller's own transport. */
    static Map<String, String> gatewayRoutes(String privateAddress, String transportDevice, List<GatewayApi> routes) {
        String way = direct(transportDevice, VpcRouteSelection.ipv4(privateAddress));
        Map<String, String> ways = new TreeMap<>();
        routes.stream().flatMap(route -> route.addresses().stream()).forEach(address -> ways.put(address, way));
        return ways;
    }

    /**
     * The rules of the VPC endpoints, behind those of {@link #endpointWithFrontends}: an admitted destination, that of
     * a Gateway endpoint or an interface of an Interface endpoint, is translated to the public API backend and leaves
     * through the caller's own Docker transport with that transport's source address, so no out-of-subnet address
     * crosses the bridge.
     * Accepts are inserted ahead of the route policy's final drop; every other destination keeps it.
     */
    static String gatewayApi(String privateAddress, String transportAddress, String transportDevice,
                             List<GatewayApi> routes) {
        StringBuilder rules = new StringBuilder("""
                add table ip floci_gateway_api
                add chain ip floci_gateway_api destination { type nat hook output priority dstnat; }
                add chain ip floci_gateway_api egress { type filter hook postrouting priority filter; }
                add chain ip floci_gateway_api source { type nat hook postrouting priority srcnat; }
                flush chain ip floci_gateway_api destination
                flush chain ip floci_gateway_api egress
                flush chain ip floci_gateway_api source
                """);
        if (!routes.isEmpty()) {
            String logical = VpcRouteSelection.ipv4(privateAddress);
            String transport = VpcRouteSelection.ipv4(transportAddress);
            String device = device(transportDevice);
            if (logical.equals(transport)) {
                throw new IllegalArgumentException("Gateway endpoints require a distinct transport address");
            }
            for (GatewayApi route : routes) {
                String destination = oneOf(route.addresses());
                for (int port : List.of(80, 443)) {
                    String backend = port == 80 ? route.httpAddress() : route.httpsAddress();
                    int backendPort = port == 80 ? route.httpPort() : route.httpsPort();
                    String original = "meta l4proto tcp ct direction original ct status dnat ct original ip daddr "
                            + destination + " ct original proto-dst " + port + " ip daddr " + backend
                            + " tcp dport " + backendPort;
                    rules.append("add rule ip floci_gateway_api destination ip daddr ").append(destination)
                            .append(" tcp dport ").append(port).append(" dnat to ").append(backend).append(':')
                            .append(backendPort).append('\n')
                            .append("add rule ip floci_gateway_api egress ").append(original)
                            .append(" oifname \"").append(device).append("\" counter accept\n")
                            .append("add rule ip floci_gateway_api source oifname \"").append(device)
                            .append("\" ip saddr ").append(logical).append(" ip daddr ").append(backend)
                            .append(" tcp dport ").append(backendPort).append(" ct original ip daddr ")
                            .append(destination).append(" ct original proto-dst ").append(port)
                            .append(" snat to ").append(transport).append('\n')
                            .append("insert rule inet floci_vpc_routes egress ").append(original)
                            .append(" counter accept\n");
                }
            }
        }
        Set<String> translated = new TreeSet<>(VpcRouteSelection.GATEWAY_SERVICES.stream()
                .map(VpcRouteSelection::gatewayAddress).toList());
        routes.forEach(route -> translated.addAll(route.addresses()));
        rules.append("add rule ip floci_gateway_api egress meta l4proto tcp ct direction original ct status dnat")
                .append(" ct original ip daddr ").append(oneOf(translated)).append(" counter drop\n");
        return rules.toString();
    }

    private static String oneOf(Collection<String> addresses) {
        return addresses.size() == 1 ? addresses.iterator().next() : "{ " + String.join(", ", addresses) + " }";
    }

    /** Closes a NAT gateway's namespace, whatever it has. */
    static String natGuard() {
        return "set -eu\n" + nft(NAT_CHAINS + """
                flush chain inet floci_public_nat forwarding
                flush chain inet floci_public_nat outgoing
                """);
    }

    static String nat(String publicAddress, Cidr4 vpc, String privateDevice, String publicDevice,
                      List<Hop> destinations) {
        String external = VpcRouteSelection.ipv4(publicAddress);
        String inside = device(privateDevice);
        String outside = device(publicDevice);
        if (inside.equals(outside)) {
            throw new IllegalArgumentException("A NAT gateway requires separate private and public interfaces");
        }
        Map<String, String> routes = new LinkedHashMap<>();
        StringBuilder rules = new StringBuilder("flush chain inet floci_public_nat forwarding\n")
                .append("flush chain inet floci_public_nat outgoing\n");
        for (Hop destination : destinations) {
            if (!outside.equals(destination.device()) || destination.replyOnly()) {
                throw new IllegalArgumentException("NAT destinations must use the public transport interface");
            }
            String address = destination.destination();
            routes.put(address, "via " + destination.gateway() + " dev " + outside);
            rules.append("add rule inet floci_public_nat forwarding iifname \"").append(inside)
                    .append("\" oifname \"").append(outside).append("\" ip saddr ").append(vpc)
                    .append(" ip daddr ").append(address)
                    .append(" meta l4proto { tcp, udp, icmp } counter accept\n")
                    .append("add rule inet floci_public_nat forwarding iifname \"").append(outside)
                    .append("\" oifname \"").append(inside).append("\" ip saddr ").append(address)
                    .append(" ip daddr ").append(vpc).append(" ct state established,related counter accept\n")
                    .append("add rule inet floci_public_nat outgoing oifname \"").append(outside)
                    .append("\" ip saddr ").append(vpc).append(" ip daddr ").append(address)
                    .append(" snat ip to ").append(external).append('\n');
        }
        return change(NAT_CHAINS, "inet floci_public_nat forwarding", routes, List.of(),
                List.of("route flush default", "address replace " + external + "/32 dev lo"), rules.toString());
    }

    static String publicApi(String publicAddress, String backendAddress, int httpPort, int httpsPort,
                            String publicDevice, List<Hop> callers) {
        return publicApi(publicAddress, backendAddress, httpPort, backendAddress, httpsPort, publicDevice, callers);
    }

    static String publicApi(String publicAddress, String httpAddress, int httpPort, String httpsAddress, int httpsPort,
                            String publicDevice, List<Hop> callers) {
        return publicApi(publicAddress, httpAddress, httpPort, httpsAddress, httpsPort, publicDevice, callers,
                null, List.of());
    }

    static String publicApi(String publicAddress, String httpAddress, int httpPort, String httpsAddress, int httpsPort,
                            String publicDevice, List<Hop> callers, String albAddress, List<Hop> albCallers) {
        String external = VpcRouteSelection.ipv4(publicAddress);
        String httpBackend = VpcRouteSelection.ipv4(httpAddress);
        String httpsBackend = VpcRouteSelection.ipv4(httpsAddress);
        String outside = device(publicDevice);
        String albBackend = albAddress == null ? null : VpcRouteSelection.ipv4(albAddress);
        String albPublic = EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS;
        if (httpPort < 1 || httpPort > 65535 || httpsPort < 1 || httpsPort > 65535) {
            throw new IllegalArgumentException("Public AWS APIs require valid upstream TCP ports");
        }
        if (albPublic.equals(external)) {
            throw new IllegalArgumentException("Public AWS API and native ALB destinations must be distinct");
        }
        for (String upstream : List.of(httpBackend, httpsBackend)) {
            if (external.equals(upstream) || albPublic.equals(upstream)) {
                throw new IllegalArgumentException("Public AWS API upstream must differ from public destinations");
            }
        }
        if (albBackend != null && (albPublic.equals(albBackend) || external.equals(albBackend))) {
            throw new IllegalArgumentException("Native ALB upstream must differ from public destinations");
        }
        if (albBackend == null && !albCallers.isEmpty()) {
            throw new IllegalArgumentException("Native ALB callers require their own upstream");
        }
        List<String> commands = new ArrayList<>(List.of("route flush default dev " + outside,
                "address replace " + external + "/32 dev lo"));
        if (albBackend != null) {
            commands.add("address replace " + albPublic + "/32 dev lo");
        }
        StringBuilder rules = new StringBuilder("""
                flush chain inet floci_public_api ingress
                flush chain inet floci_public_api egress
                add rule inet floci_public_api ingress iifname lo counter accept
                add rule inet floci_public_api egress oifname lo counter accept
                """);
        List<Backend> backends = new ArrayList<>(List.of(
                new Backend(httpBackend, httpPort), new Backend(httpsBackend, httpsPort)));
        if (albBackend != null) {
            backends.add(new Backend(albBackend, 443));
        }
        for (Backend backend : backends.stream().distinct().toList()) {
            rules.append("add rule inet floci_public_api ingress ip saddr ").append(backend.address())
                    .append(" tcp sport ").append(backend.port()).append(" ct state established,related counter accept\n")
                    .append("add rule inet floci_public_api egress ip daddr ").append(backend.address())
                    .append(" tcp dport ").append(backend.port()).append(" counter accept\n");
        }
        List<Hop> replies = new ArrayList<>(callers);
        replies.addAll(albCallers);
        Map<String, String> routes = new LinkedHashMap<>();
        for (Hop caller : replies) {
            if (!caller.replyOnly()) {
                throw new IllegalArgumentException("Public API routes must only permit replies");
            }
            routes.put(caller.destination(),
                    "via " + caller.gateway() + " dev " + caller.device() + " src " + external);
        }
        publicCallerRules(rules, callers, external, "{ 80, 443 }");
        publicCallerRules(rules, albCallers, albPublic, "{ 80, 443 }");
        return change(API_CHAINS, "inet floci_public_api egress", routes, List.of(), commands, rules.toString());
    }

    private static void publicCallerRules(StringBuilder rules, List<Hop> callers, String address, String ports) {
        for (Hop caller : callers) {
            rules.append("add rule inet floci_public_api ingress iifname \"").append(caller.device())
                    .append("\" ip saddr ").append(caller.destination()).append(" ip daddr ").append(address)
                    .append(" tcp dport ").append(ports).append(" counter accept\n")
                    .append("add rule inet floci_public_api egress oifname \"").append(caller.device())
                    .append("\" ip saddr ").append(address).append(" ip daddr ").append(caller.destination())
                    .append(" tcp sport ").append(ports).append(" ct state established,related counter accept\n");
        }
    }

    private record Backend(String address, int port) {}

    static String device(String value) {
        Objects.requireNonNull(value, "Network device");
        if (!value.matches("[a-zA-Z0-9_.-]+") || "lo".equals(value)) {
            throw new IllegalArgumentException("Expected one non-loopback network interface");
        }
        return value;
    }

    static String nft(String rules) {
        return "nft -f - <<'FLOCI_RULES'\n" + rules + "FLOCI_RULES\n";
    }
}
