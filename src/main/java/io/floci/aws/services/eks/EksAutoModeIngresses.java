package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.MissingNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * EKS Auto Mode's load balancing capability for Ingresses: while a cluster has it on, an Ingress whose IngressClass
 * names the {@code eks.amazonaws.com/alb} controller gets an Application Load Balancer, as on AWS (measured):
 *
 * <ul>
 *   <li>named {@code k8s-<namespace>-<name>-<hash>}, with the scheme and subnets of the class's
 *   {@code IngressClassParams}, else the {@code alb.ingress.kubernetes.io/scheme} annotation and one cluster subnet
 *   per Availability Zone with the scheme's load balancer role tag, and {@code internal} by default;</li>
 *   <li>an HTTP listener on port 80 whose default answers a fixed 404 ({@code text/plain}), or forwards to the
 *   Ingress's default backend;</li>
 *   <li>a rule per host and path, in order, forwarding to a target group of the backend Service: {@code Prefix /} is
 *   the path pattern {@code /*}, as AWS makes it, another {@code Prefix} path {@code /p} is {@code /p} and
 *   {@code /p/*}, and an {@code Exact} one is itself;</li>
 *   <li>target groups of the target type of the class's {@code IngressClassParams}, else the
 *   {@code alb.ingress.kubernetes.io/target-type} annotation, {@code ip} by default as on Auto Mode: an {@code ip}
 *   group registers the Service's ready endpoints at their pod addresses and ports, an {@code instance} group sits
 *   on the Service's NodePort with the cluster's node registered; each with an HTTP health check on the traffic
 *   port at the {@code alb.ingress.kubernetes.io/healthcheck-path} annotation's path, {@code /} by default, every
 *   15 seconds with a 5 second timeout;</li>
 *   <li>the tags Auto Mode sets, {@code eks:eks-cluster-name}, {@code ingress.eks.amazonaws.com/stack} and
 *   {@code ingress.eks.amazonaws.com/resource};</li>
 *   <li>its DNS name in the Ingress's {@code status.loadBalancer} once it can serve.</li>
 * </ul>
 *
 * <p>Floci's load balancers reach pods only on the VPC pod network, where pods hold addresses of the node's VPC
 * prefixes. A node on k3s's own network serves an {@code ip} Ingress as {@code instance}, through its Services'
 * NodePorts. A route that can't be served, to a Service that isn't there or has no NodePort say, answers a fixed 503,
 * with a warning, so a wider route doesn't take its requests. A new listener answers 503 until its rules are there, and
 * an existing one gets a new default only after its new rules. Only port 80 is served: HTTPS listeners and certificates
 * aren't. Nor are the settings that limit who gets through a load balancer, a login or a list of CIDR blocks say, so
 * an Ingress that has one gets no load balancer, with a warning, and loses the one it had.
 */
final class EksAutoModeIngresses {

    private static final Logger LOG = Logger.getLogger(EksAutoModeIngresses.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Refuses a document with more after it. */
    private static final ObjectReader WHOLE_DOCUMENT =
            MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static final String ALB_CONTROLLER = "eks.amazonaws.com/alb"; // partition-literal: a Kubernetes controller name
    static final String STACK_TAG = "ingress.eks.amazonaws.com/stack"; // partition-literal: a tag key, not a host
    static final String RESOURCE_TAG = "ingress.eks.amazonaws.com/resource"; // partition-literal: a tag key
    static final String SCHEME_ANNOTATION = "alb.ingress.kubernetes.io/scheme";
    static final String TARGET_TYPE_ANNOTATION = "alb.ingress.kubernetes.io/target-type";
    static final String HEALTH_CHECK_PATH_ANNOTATION = "alb.ingress.kubernetes.io/healthcheck-path";
    static final String AUTH_TYPE_ANNOTATION = "alb.ingress.kubernetes.io/auth-type";
    private static final String JWT_VALIDATION_ANNOTATION = "alb.ingress.kubernetes.io/jwt-validation";
    private static final String CONDITIONS_ANNOTATION = "alb.ingress.kubernetes.io/conditions.";
    private static final String ACTIONS_ANNOTATION = "alb.ingress.kubernetes.io/actions.";
    private static final String INBOUND_CIDRS_ANNOTATION = "alb.ingress.kubernetes.io/inbound-cidrs";
    private static final String MUTUAL_AUTHENTICATION_ANNOTATION = "alb.ingress.kubernetes.io/mutual-authentication";
    /**
     * The annotations that limit who gets through a whole load balancer, that of the Ingress's group included,
     * besides {@link #INBOUND_CIDRS_ANNOTATION} and {@link #MUTUAL_AUTHENTICATION_ANNOTATION}, which may let everybody
     * through.
     */
    private static final List<String> LOAD_BALANCER_LIMITS = List.of(
            "alb.ingress.kubernetes.io/security-group-prefix-lists", "alb.ingress.kubernetes.io/security-groups",
            "alb.ingress.kubernetes.io/wafv2-acl-arn", "alb.ingress.kubernetes.io/wafv2-acl-name",
            "alb.ingress.kubernetes.io/waf-acl-id", "alb.ingress.kubernetes.io/web-acl-id");
    private static final String INBOUND_CIDRS_FIELD = "inboundCIDRs";
    /** The other IngressClassParams fields that do, as the Load Balancer Controller or Auto Mode spells them. */
    private static final List<String> CLASS_LIMITS = List.of("prefixListsIDs", "PrefixListsIDs", "wafv2AclArn",
            "wafv2AclName");
    /** The port name of a backend that is no Service but the custom action of an annotation. */
    private static final String USE_ANNOTATION = "use-annotation";
    /** The longest host or path pattern a rule takes. */
    private static final int LONGEST_CONDITION = 128;
    /** The most wildcards a rule takes in its host and paths together. */
    private static final int MOST_WILDCARDS = 6;
    private static final String PARAMS_GROUP = "eks.amazonaws.com"; // partition-literal: a Kubernetes API group
    private static final String DEFAULT_CLASS_ANNOTATION = "ingressclass.kubernetes.io/is-default-class";
    /** What Ingress names hash besides the Ingress, so a Service of the same name gets another name. */
    static final String KIND = "ingress/";
    /**
     * What an {@code ip} target group's name hashes instead of {@link #KIND}, so turning an Ingress from one target
     * type to the other makes a new group, as a group's target type can't change, while the old one still serves.
     */
    static final String IP_KIND = "ingress-ip/";
    static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";

    private final Ec2Service ec2;
    private final ElbV2Service elb;
    private final EksAutoModeElb resources;
    private final EksAutoModeKubectl kubectl;
    /** The warnings logged once per Ingress, by its stack and UID and the warning, so a pass every 10 s repeats none. */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    EksAutoModeIngresses(Ec2Service ec2, ElbV2Service elb, EksAutoModeElb resources, EksAutoModeKubectl kubectl) {
        this.ec2 = ec2;
        this.elb = elb;
        this.resources = resources;
        this.kubectl = kubectl;
    }

    /**
     * A Service port an Ingress forwards to: its number and name, which its EndpointSlices' ports carry, the pod port
     * it forwards to when that is a number (0 when it names a container port), and the NodePort the node serves it
     * on (0 without one). One that can't be served whatever the pod network is {@link #missing}.
     */
    record Backend(String service, int port, int nodePort, String portName, int targetPort) {

        Backend(String service, int port, int nodePort) {
            this(service, port, nodePort, "", port);
        }

        /** A backend that isn't there, or isn't a Service: {@code what} it is and why it can't be served. */
        static Backend missing(String what) {
            return new Backend(what, 0, 0);
        }

        boolean isMissing() {
            return port == 0;
        }

        String resource(AlbIngress ingress) {
            return ingress.stack() + "-" + service + ":" + port;
        }
    }

    /** A pod address and port an {@code ip} target group registers. */
    record Endpoint(String address, int port) { }

    /** A rule: the host it matches, if any, its path patterns, and the backend it forwards to, null for none. */
    record Route(String host, List<String> paths, Backend backend) { }

    /**
     * An Ingress that gets an Application Load Balancer, as its class and annotations configure it. A held one's
     * class names IngressClassParams that aren't there, so its load balancer is left as it is. One with
     * {@code limits}, the settings that limit who gets through its load balancer and that Floci doesn't apply, gets none.
     */
    record AlbIngress(String namespace, String name, String uid, String scheme, List<String> subnets,
                      String healthCheckPath, String targetType, List<Route> routes, Backend defaultBackend,
                      boolean held, List<String> limits) {

        AlbIngress(String namespace, String name, String uid, String scheme, List<String> subnets,
                   String healthCheckPath, String targetType, List<Route> routes, Backend defaultBackend) {
            this(namespace, name, uid, scheme, subnets, healthCheckPath, targetType, routes, defaultBackend, false,
                    List.of());
        }

        static AlbIngress held(String namespace, String name, String uid) {
            return new AlbIngress(namespace, name, uid, null, List.of(), null, null, List.of(), null, true, List.of());
        }

        static AlbIngress limited(String namespace, String name, String uid, List<String> limits) {
            return new AlbIngress(namespace, name, uid, null, List.of(), null, null, List.of(), null, false, limits);
        }

        String stack() {
            return namespace + "/" + name;
        }

        /** Each backend once, the default one included. */
        List<Backend> backends() {
            Set<Backend> all = new LinkedHashSet<>();
            routes.forEach(route -> all.add(route.backend()));
            if (defaultBackend != null) {
                all.add(defaultBackend);
            }
            return List.copyOf(all);
        }
    }

    /**
     * Makes and updates the load balancers of the cluster's ALB Ingresses, and deletes those of gone ones.
     * {@code podPrefixes} are the VPC prefixes the running node hands its pods, none when it runs another pod
     * network: only then are pods reached, so only then is an Ingress served as {@code ip}. Null when the node's pod
     * network can't be read: the Ingresses that want {@code ip} are then left as they are for the pass.
     */
    void reconcile(Cluster cluster, String region, Instance node, List<String> podPrefixes) {
        JsonNode classes = kubectl.list(cluster, "ingressclasses");
        boolean anyAlbClass = false;
        for (JsonNode item : classes.path("items")) {
            anyAlbClass |= ALB_CONTROLLER.equals(JsonNodes.asText(item.path("spec").path("controller")));
        }
        // Without an ALB class no Ingress gets a load balancer, so the other lists aren't read.
        List<AlbIngress> ingresses = !anyAlbClass ? List.of() : albIngresses(kubectl.list(cluster, "ingresses"),
                classes, ingressClassParams(cluster), kubectl.list(cluster, "services"));
        boolean networkKnown = podPrefixes != null;
        if (!networkKnown && ingresses.stream().anyMatch(ingress -> !ingress.held() && "ip".equals(ingress.targetType()))) {
            LOG.warnv("EKS cluster {0}''s ip Ingresses are left as they are this pass: its node''s pod network "
                    + "can''t be read", cluster.getName());
        }
        boolean podsReachable = networkKnown && !podPrefixes.isEmpty();
        // Only an Ingress served as ip needs the Services' endpoints.
        boolean anyIp = podsReachable
                && ingresses.stream().anyMatch(ingress -> !ingress.held() && "ip".equals(ingress.targetType()));
        Map<String, List<Endpoint>> endpoints = Map.of();
        if (anyIp) {
            try {
                endpoints = readyEndpoints(kubectl.list(cluster, "endpointslices"), podPrefixes, node);
            } catch (IllegalStateException e) {
                // The ip Ingresses keep the targets they have; the others don't need the endpoints.
                LOG.warnv("EKS cluster {0}''s ip Ingresses keep their targets this pass: {1}", cluster.getName(),
                        e.getMessage());
                endpoints = null;
            }
        }
        Set<String> current = new HashSet<>();
        ingresses.forEach(ingress -> current.add(warningPrefix(cluster, ingress)));
        // A gone Ingress's warnings are forgotten, so one made again under its name warns again.
        warned.removeIf(key -> key.startsWith(cluster.getArn() + "\n")
                && !current.contains(key.substring(0, key.lastIndexOf('\n') + 1)));
        Map<String, LoadBalancer> existing = resources.loadBalancersOf(cluster, region, STACK_TAG, KIND, "application");
        for (AlbIngress ingress : ingresses) {
            LoadBalancer lb = existing.remove(ingress.stack());
            if (!ingress.limits().isEmpty()) {
                leaveUnserved(cluster, region, ingress, lb);
                continue;
            }
            // Without the node's pod network, an ip Ingress can't be told apart from one served as instance.
            if (ingress.held() || (!networkKnown && "ip".equals(ingress.targetType()))) {
                continue;
            }
            // One Ingress ELBv2 refuses, for its subnets say, leaves the others served.
            try {
                List<String> replacement = null;
                if (lb != null && !ingress.scheme().equals(lb.getScheme())) {
                    replacement = subnets(cluster, region, ingress);
                    if (replacement.size() < minimumAlbSubnets(region)) {
                        LOG.warnv("Ingress {0} of EKS cluster {1} keeps its load balancer: too few eligible subnets "
                                + "for scheme {2}", ingress.stack(), cluster.getName(), ingress.scheme());
                        continue;
                    }
                    try {
                        elb.validateAlbSubnets(region, replacement);
                    } catch (RuntimeException e) {
                        LOG.warnv("Ingress {0} of EKS cluster {1} keeps its load balancer: replacement subnets "
                                + "are invalid for scheme {2}: {3}", ingress.stack(), cluster.getName(),
                                ingress.scheme(), e.getMessage());
                        continue;
                    }
                    // A load balancer's scheme can't change, so another scheme takes another load balancer.
                    delete(cluster, region, ingress.stack(), lb);
                    lb = null;
                }
                if (lb == null) {
                    lb = createLoadBalancer(cluster, region, ingress, replacement);
                } else {
                    keepSubnets(cluster, region, ingress, lb);
                }
                if (ensureRouting(cluster, region, ingress, lb, node, podsReachable, endpoints)) {
                    kubectl.writeHostname(cluster, "ingress", ingress.namespace(), ingress.name(), ingress.uid(),
                            lb.getDnsName());
                }
            } catch (RuntimeException e) {
                LOG.warnv("Ingress {0} of EKS cluster {1} gets no load balancer: {2}", ingress.stack(),
                        cluster.getName(), e.getMessage());
            }
        }
        existing.forEach((stack, lb) -> delete(cluster, region, stack, lb));
    }

    /** Deletes the load balancer of an Ingress whose limits Floci doesn't apply, if it has one, and names them. */
    private void leaveUnserved(Cluster cluster, String region, AlbIngress ingress, LoadBalancer lb) {
        String limits = String.join(", ", ingress.limits());
        if (warnOnce(cluster, ingress, "limits " + limits) || lb != null) {
            LOG.warnv("Ingress {0} of EKS cluster {1} is not served: it limits who gets through its load balancer, "
                    + "which Floci doesn''t apply: {2}", ingress.stack(), cluster.getName(), limits);
        }
        if (lb != null) {
            try {
                delete(cluster, region, ingress.stack(), lb);
            } catch (RuntimeException e) {
                LOG.warnv("The load balancer of Ingress {0} of EKS cluster {1} was not deleted, which is tried again: {2}",
                        ingress.stack(), cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * The cluster's IngressClassParams; none on a node started before Floci installed the kind. Any other failed read
     * stops the pass, so no load balancer is made without the settings a class gives it.
     */
    private JsonNode ingressClassParams(Cluster cluster) {
        try {
            return kubectl.list(cluster, "ingressclassparams");
        } catch (IllegalStateException e) {
            if (e.getMessage() != null && e.getMessage().contains("doesn't have a resource type")) {
                return MissingNode.getInstance();
            }
            throw e;
        }
    }

    /** Deletes every load balancer made for the cluster's Ingresses, with their listeners and target groups. */
    void deleteLoadBalancers(Cluster cluster, String region) {
        resources.loadBalancersOf(cluster, region, STACK_TAG, KIND, "application")
                .forEach((stack, lb) -> delete(cluster, region, stack, lb));
    }

    /**
     * The Ingresses of these {@code kubectl get ... -o json} lists that get an Application Load Balancer: those of
     * an IngressClass naming the ALB controller, or of no class while such a class is the default, with a target type
     * other than {@code ip}.
     */
    static List<AlbIngress> albIngresses(JsonNode ingresses, JsonNode classes, JsonNode params, JsonNode services) {
        Map<String, JsonNode> albClasses = new HashMap<>();
        String defaultClass = null;
        for (JsonNode item : classes.path("items")) {
            if (ALB_CONTROLLER.equals(JsonNodes.asText(item.path("spec").path("controller")))) {
                String name = JsonNodes.asText(item.path("metadata").path("name"));
                albClasses.put(name, item);
                if ("true".equals(JsonNodes.asText(item.path("metadata").path("annotations").path(DEFAULT_CLASS_ANNOTATION)))) {
                    defaultClass = name;
                }
            }
        }
        Map<String, JsonNode> paramsByName = new HashMap<>();
        params.path("items").forEach(item -> paramsByName.put(JsonNodes.asText(item.path("metadata").path("name")), item));
        Map<String, JsonNode> servicesByStack = new HashMap<>();
        services.path("items").forEach(item -> servicesByStack.put(stackOf(item), item));

        String classless = defaultClass == null ? "" : defaultClass;
        // On AWS the Ingresses of a group share one load balancer, so what limits it for one limits it for all.
        Map<String, List<String>> groupLimits = new HashMap<>();
        for (JsonNode item : ingresses.path("items")) {
            JsonNode ingressClass = albClasses.get(JsonNodes.asText(item.path("spec").path("ingressClassName"), classless));
            JsonNode classParams = ingressClass == null ? null : paramsOf(ingressClass, paramsByName);
            List<String> limits = loadBalancerLimits(item.path("metadata").path("annotations"), classParams);
            if (classParams != null && isSet(classParams.path("group").path("name")) && !limits.isEmpty()) {
                groupLimits.putIfAbsent(JsonNodes.asText(classParams.path("group").path("name")), limits.stream()
                        .map(limit -> limit + " of Ingress " + stackOf(item) + " in its group").toList());
            }
        }

        List<AlbIngress> found = new ArrayList<>();
        for (JsonNode item : ingresses.path("items")) {
            JsonNode metadata = item.path("metadata");
            JsonNode spec = item.path("spec");
            String className = JsonNodes.asText(spec.path("ingressClassName"), classless);
            JsonNode ingressClass = albClasses.get(className);
            if (ingressClass == null) {
                continue;
            }
            JsonNode classParams = paramsOf(ingressClass, paramsByName);
            List<String> limits = limits(item, classParams, servicesByStack);
            if (limits.isEmpty() && classParams != null) {
                limits = groupLimits.getOrDefault(JsonNodes.asText(classParams.path("group").path("name")), List.of());
            }
            if (!limits.isEmpty()) {
                found.add(AlbIngress.limited(JsonNodes.asText(metadata.path("namespace")), JsonNodes.asText(metadata.path("name")),
                        JsonNodes.asText(metadata.path("uid"), ""), limits));
                continue;
            }
            if (classParams == null) {
                // As the Load Balancer Controller fails such an Ingress: the annotations don't stand in for the
                // class's settings, so its load balancer keeps the ones it has.
                LOG.warnv("Ingress {0}/{1} is left as it is: its IngressClass {2} names IngressClassParams {3}, "
                        + "which aren''t there", JsonNodes.asText(metadata.path("namespace")), JsonNodes.asText(metadata.path("name")),
                        className, JsonNodes.asText(ingressClass.path("spec").path("parameters").path("name")));
                found.add(AlbIngress.held(JsonNodes.asText(metadata.path("namespace")), JsonNodes.asText(metadata.path("name")),
                        JsonNodes.asText(metadata.path("uid"), "")));
                continue;
            }
            JsonNode annotations = metadata.path("annotations");
            // Auto Mode's default target type is ip, not instance (EKS user guide, Auto Mode load balancing).
            String targetType = JsonNodes.asText(classParams.path("targetType"),
                    JsonNodes.asText(annotations.path(TARGET_TYPE_ANNOTATION), "ip"));
            String namespace = JsonNodes.asText(metadata.path("namespace"));
            List<String> subnets = new ArrayList<>();
            classParams.path("subnets").path("ids").forEach(id -> subnets.add(JsonNodes.asText(id)));
            List<Route> routes = new ArrayList<>();
            // As the Load Balancer Controller builds them: the rules in the order the Ingress lists them, and each
            // rule's paths in their precedence.
            for (JsonNode rule : spec.path("rules")) {
                List<JsonNode> paths = new ArrayList<>();
                rule.path("http").path("paths").forEach(paths::add);
                for (int i : precedence(paths)) {
                    routes.add(new Route(JsonNodes.asText(rule.path("host"), null), pathPatterns(paths.get(i)),
                            backend(paths.get(i).path("backend"), namespace, servicesByStack)));
                }
            }
            found.add(new AlbIngress(namespace, JsonNodes.asText(metadata.path("name")), JsonNodes.asText(metadata.path("uid"), ""),
                    JsonNodes.asText(classParams.path("scheme"), JsonNodes.asText(annotations.path(SCHEME_ANNOTATION), "internal")),
                    List.copyOf(subnets), JsonNodes.asText(annotations.path(HEALTH_CHECK_PATH_ANNOTATION), "/"),
                    targetType, List.copyOf(routes), isSet(spec.path("defaultBackend"))
                            ? backend(spec.path("defaultBackend"), namespace, servicesByStack) : null));
        }
        return found;
    }

    /**
     * What limits who gets through this Ingress's load balancer on AWS and isn't applied here, by its annotations,
     * its class's IngressClassParams (null when they aren't there) and the login its Services ask for: none when
     * every caller is let through.
     */
    private static List<String> limits(JsonNode ingress, JsonNode classParams, Map<String, JsonNode> servicesByStack) {
        JsonNode annotations = ingress.path("metadata").path("annotations");
        List<String> limits = new ArrayList<>(loadBalancerLimits(annotations, classParams));
        if (asksForLogin(annotations)) {
            limits.add("annotation " + AUTH_TYPE_ANNOTATION);
        }
        annotations.properties().forEach(annotation -> {
            String name = annotation.getKey();
            // A condition, a source address or a header say, narrows a route; without it the route takes every request.
            if (name.equals(JWT_VALIDATION_ANNOTATION) || name.startsWith(CONDITIONS_ANNOTATION)
                    // A route that answers by itself keeps its requests from the backend of a wider one.
                    || name.startsWith(ACTIONS_ANNOTATION) && !sendsOn(JsonNodes.asText(annotation.getValue()))) {
                limits.add("annotation " + name);
            }
        });
        if (classParams != null && isSet(classParams.path("namespaceSelector"))) {
            limits.add("IngressClassParams field namespaceSelector");
        }
        // The controller takes the login from a backend's Service too.
        List<JsonNode> backends = new ArrayList<>(List.of(ingress.path("spec").path("defaultBackend")));
        ingress.path("spec").path("rules").forEach(rule ->
                rule.path("http").path("paths").forEach(path -> backends.add(path.path("backend"))));
        String namespace = JsonNodes.asText(ingress.path("metadata").path("namespace"));
        backends.stream().map(backend -> namespace + "/" + JsonNodes.asText(backend.path("service").path("name"))).distinct()
                .filter(servicesByStack::containsKey)
                .filter(service -> asksForLogin(servicesByStack.get(service).path("metadata").path("annotations")))
                .forEach(service -> limits.add("annotation " + AUTH_TYPE_ANNOTATION + " of Service " + service));
        return List.copyOf(limits);
    }

    /** The {@link #limits} that hold for the whole load balancer. */
    private static List<String> loadBalancerLimits(JsonNode annotations, JsonNode classParams) {
        List<String> limits = new ArrayList<>();
        if (annotations.has(INBOUND_CIDRS_ANNOTATION) && !EksAutoModeLoadBalancers.takeEverybody(
                Stream.of(JsonNodes.asText(annotations.path(INBOUND_CIDRS_ANNOTATION)).split(",")))) {
            limits.add("annotation " + INBOUND_CIDRS_ANNOTATION);
        }
        if (annotations.has(MUTUAL_AUTHENTICATION_ANNOTATION)
                && !asksForNoCertificate(JsonNodes.asText(annotations.path(MUTUAL_AUTHENTICATION_ANNOTATION)))) {
            limits.add("annotation " + MUTUAL_AUTHENTICATION_ANNOTATION);
        }
        LOAD_BALANCER_LIMITS.stream().filter(annotations::has).forEach(name -> limits.add("annotation " + name));
        if (classParams != null) {
            JsonNode inbound = classParams.path(INBOUND_CIDRS_FIELD);
            if (isSet(inbound)
                    && !EksAutoModeLoadBalancers.takeEverybody(inbound.valueStream().map(JsonNodes::asText))) {
                limits.add("IngressClassParams field " + INBOUND_CIDRS_FIELD);
            }
            CLASS_LIMITS.stream().filter(field -> isSet(classParams.path(field)))
                    .forEach(field -> limits.add("IngressClassParams field " + field));
        }
        return limits;
    }

    private static boolean asksForLogin(JsonNode annotations) {
        return annotations.has(AUTH_TYPE_ANNOTATION) && !"none".equals(JsonNodes.asText(annotations.path(AUTH_TYPE_ANNOTATION)));
    }

    /** Whether a custom action passes its requests on, to targets or another URL; one that can't be read doesn't. */
    private static boolean sendsOn(String action) {
        try {
            return says(MAPPER.readTree(action), "type", Set.of("forward", "redirect"));
        } catch (JacksonException e) {
            return false;
        }
    }

    /** Whether mutual authentication is off for every listener it names; one that can't be read isn't. */
    private static boolean asksForNoCertificate(String mutualAuthentication) {
        try {
            JsonNode listeners = WHOLE_DOCUMENT.readTree(mutualAuthentication);
            return listeners.isArray() && !listeners.isEmpty()
                    && listeners.valueStream().allMatch(listener -> says(listener, "mode", Set.of("off")));
        } catch (JacksonException e) {
            return false;
        }
    }

    /** Whether each field of {@code settings} of that name, letter case aside, has one of the values, and there is one. */
    private static boolean says(JsonNode settings, String name, Set<String> values) {
        List<String> given = settings.properties().stream().filter(field -> name.equalsIgnoreCase(field.getKey()))
                .map(field -> JsonNodes.asText(field.getValue())).toList();
        return !given.isEmpty() && values.containsAll(given);
    }

    /** Whether an IngressClassParams field says something: an empty list or selector is as good as none. */
    private static boolean isSet(JsonNode field) {
        return !field.isMissingNode() && !field.isNull() && !(field.isContainer() && field.isEmpty());
    }

    private static String stackOf(JsonNode item) {
        return JsonNodes.asText(item.path("metadata").path("namespace")) + "/" + JsonNodes.asText(item.path("metadata").path("name"));
    }

    /**
     * One Ingress rule's paths' indexes in the order they are matched, as the AWS Load Balancer Controller orders
     * them: {@code Exact} paths first, then {@code Prefix} paths longest first, then {@code ImplementationSpecific}
     * ones, each in the order the rule lists them otherwise.
     */
    static List<Integer> precedence(List<JsonNode> paths) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt((Integer i) -> pathRank(paths.get(i)))
                .thenComparingInt(i -> "Prefix".equals(pathType(paths.get(i)))
                        ? -JsonNodes.asText(paths.get(i).path("path"), "/").length() : 0));
        return order;
    }

    private static int pathRank(JsonNode path) {
        return switch (pathType(path)) {
            case "Exact" -> 0;
            case "Prefix" -> 1;
            default -> 2;
        };
    }

    private static String pathType(JsonNode path) {
        return JsonNodes.asText(path.path("pathType"), "ImplementationSpecific");
    }

    /**
     * The spec of the IngressClassParams a class names, missing when it names none, and null when it names ones that
     * aren't there.
     */
    private static JsonNode paramsOf(JsonNode ingressClass, Map<String, JsonNode> paramsByName) {
        JsonNode reference = ingressClass.path("spec").path("parameters");
        if (!"IngressClassParams".equals(JsonNodes.asText(reference.path("kind")))
                || !PARAMS_GROUP.equals(JsonNodes.asText(reference.path("apiGroup")))) {
            return MissingNode.getInstance();
        }
        JsonNode found = paramsByName.get(JsonNodes.asText(reference.path("name")));
        return found == null ? null : found.path("spec");
    }

    /**
     * The TCP Service port a backend names, by number or name, with its NodePort when it has one; a
     * {@link Backend#missing} one when the Service or the port isn't there, or the backend is no Service.
     */
    private static Backend backend(JsonNode backend, String namespace, Map<String, JsonNode> servicesByStack) {
        JsonNode service = backend.path("service");
        String name = JsonNodes.asText(service.path("name"), null);
        if (name == null) {
            return Backend.missing("a resource, which Floci doesn't serve");
        }
        JsonNode wanted = service.path("port");
        if (USE_ANNOTATION.equals(JsonNodes.asText(wanted.path("name")))) {
            return Backend.missing("the custom action of annotation " + ACTIONS_ANNOTATION + name
                    + ", which Floci doesn't apply");
        }
        JsonNode found = servicesByStack.getOrDefault(namespace + "/" + name, MissingNode.getInstance());
        for (JsonNode port : found.path("spec").path("ports")) {
            boolean matches = (wanted.has("number") ? JsonNodes.asInt(wanted.path("number"), 0) == JsonNodes.asInt(port.path("port"), 0)
                    : JsonNodes.asText(wanted.path("name")).equals(JsonNodes.asText(port.path("name"))))
                    // A port number a Service also serves over UDP takes its TCP NodePort.
                    && "TCP".equals(JsonNodes.asText(port.path("protocol"), "TCP"));
            if (matches) {
                int number = JsonNodes.asInt(port.path("port"), 0);
                JsonNode targetPort = port.path("targetPort");
                // A Service port without a targetPort forwards to its own number; a named one, to a container port.
                int target = targetPort.isMissingNode() || targetPort.isNull() ? number
                        : targetPort.isNumber() ? targetPort.asInt() : 0;
                return new Backend(name, number, Math.max(JsonNodes.asInt(port.path("nodePort"), 0), 0),
                        JsonNodes.asText(port.path("name"), ""), target);
            }
        }
        return Backend.missing("Service " + name + " port " + JsonNodes.asText(wanted.path("number"),
                JsonNodes.asText(wanted.path("name"))) + ", which isn't there");
    }

    /**
     * The ready endpoints of each Service port, by {@code namespace/service:portName}, from these EndpointSlices:
     * the addresses Floci's load balancers reach, those of the node's VPC prefixes and the node's own, which a
     * {@code hostNetwork} pod holds. An endpoint whose {@code ready} condition is missing counts as ready, as the
     * EndpointSlice API says.
     */
    static Map<String, List<Endpoint>> readyEndpoints(JsonNode slices, List<String> podPrefixes, Instance node) {
        String nodeAddress = node == null ? null : node.getPrivateIpAddress();
        Map<String, List<Endpoint>> found = new HashMap<>();
        for (JsonNode slice : slices.path("items")) {
            JsonNode metadata = slice.path("metadata");
            String service = JsonNodes.asText(metadata.path("labels").path(SERVICE_NAME_LABEL), null);
            if (service == null || !"IPv4".equals(JsonNodes.asText(slice.path("addressType"), "IPv4"))) {
                continue;
            }
            for (JsonNode port : slice.path("ports")) {
                if (!"TCP".equals(JsonNodes.asText(port.path("protocol"), "TCP")) || JsonNodes.asInt(port.path("port"), 0) <= 0) {
                    continue;
                }
                List<Endpoint> ready = found.computeIfAbsent(endpointKey(JsonNodes.asText(metadata.path("namespace")),
                        service, JsonNodes.asText(port.path("name"), "")), k -> new ArrayList<>());
                for (JsonNode endpoint : slice.path("endpoints")) {
                    if (endpoint.path("conditions").path("ready").isBoolean()
                            && !endpoint.path("conditions").path("ready").asBoolean()) {
                        continue;
                    }
                    for (JsonNode address : endpoint.path("addresses")) {
                        String ip = JsonNodes.asText(address, "");
                        if (ip.equals(nodeAddress) || podPrefixes.stream().anyMatch(p -> CidrCanonicalizer.contains(p, ip))) {
                            Endpoint reachable = new Endpoint(ip, JsonNodes.asInt(port.path("port"), 0));
                            if (!ready.contains(reachable)) {
                                ready.add(reachable);
                            }
                        }
                    }
                }
            }
        }
        return found;
    }

    /** The ALB path patterns of an Ingress path: {@code Prefix /} is {@code /*}, as AWS makes it (measured). */
    static List<String> pathPatterns(JsonNode path) {
        String value = JsonNodes.asText(path.path("path"), "/");
        String type = JsonNodes.asText(path.path("pathType"), "ImplementationSpecific");
        if (!"Prefix".equals(type)) {
            return List.of(value);
        }
        if ("/".equals(value)) {
            return List.of("/*");
        }
        String trimmed = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        return List.of(trimmed, trimmed + "/*");
    }

    private LoadBalancer createLoadBalancer(Cluster cluster, String region, AlbIngress ingress,
                                            List<String> replacement) {
        List<String> subnets = replacement == null ? subnets(cluster, region, ingress) : replacement;
        LoadBalancer lb = elb.createLoadBalancer(region, EksAutoModeElb.resourceName(cluster, KIND, ingress.stack(), ""),
                ingress.scheme(), "application", "ipv4", subnets, List.of(),
                tags(cluster, ingress, "LoadBalancer"));
        LOG.infov("Created Application Load Balancer {0} for Ingress {1} of EKS cluster {2}",
                lb.getLoadBalancerName(), ingress.stack(), cluster.getName());
        return lb;
    }

    /** The load balancer moves to the subnets the Ingress's class names now, when they differ. */
    private void keepSubnets(Cluster cluster, String region, AlbIngress ingress, LoadBalancer lb) {
        List<String> wanted = subnets(cluster, region, ingress);
        List<String> have = lb.getAvailabilityZones() == null ? List.of()
                : lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList();
        if (ingress.subnets().isEmpty() && wanted.size() < minimumAlbSubnets(region)) {
            LOG.warnv("Ingress {0} of EKS cluster {1} keeps its current subnets: too few eligible subnets",
                    ingress.stack(), cluster.getName());
            return;
        }
        if (!wanted.isEmpty() && !Set.copyOf(wanted).equals(Set.copyOf(have))) {
            elb.setSubnets(region, lb.getLoadBalancerArn(), wanted);
        }
    }

    private int minimumAlbSubnets(String region) {
        return elb.requiresTwoAlbZones(region) ? 2 : 1;
    }

    private List<String> subnets(Cluster cluster, String region, AlbIngress ingress) {
        if (!ingress.subnets().isEmpty()) {
            return ingress.subnets();
        }
        return EksAutoModeSubnets.forScheme(ec2, cluster, region, ingress.scheme());
    }

    /**
     * Makes the Ingress's target groups, the node's registration and the listener where missing, sets its rules to
     * the Ingress's routes when they differ, and removes the target groups no route forwards to any more. Answers
     * whether the load balancer can serve: the node is registered.
     */
    private boolean ensureRouting(Cluster cluster, String region, AlbIngress ingress, LoadBalancer lb, Instance node,
                                  boolean podsReachable, Map<String, List<Endpoint>> endpoints) {
        boolean fellBack = "ip".equals(ingress.targetType()) && !podsReachable;
        boolean ip = "ip".equals(ingress.targetType()) && podsReachable;
        if (fellBack && warnOnce(cluster, ingress, "instance")) {
            LOG.infov("Ingress {0} of EKS cluster {1} is served as target type instance, through its Services'' "
                    + "NodePorts: Floci''s load balancers reach pods only on the VPC pod network "
                    + "(FLOCI_SERVICES_EKS_VPC_POD_NETWORK)", ingress.stack(), cluster.getName());
        }
        Map<String, TargetGroup> groups = targetGroupsOf(cluster, region, ingress.stack());
        Map<Backend, String> groupArns = new HashMap<>();
        Set<String> wanted = new LinkedHashSet<>();
        for (Backend backend : ingress.backends()) {
            if (backend.isMissing()) {
                if (warnOnce(cluster, ingress, "missing " + backend.service())) {
                    LOG.warnv("Ingress {0} of EKS cluster {1} answers 503 on its routes to {2}", ingress.stack(),
                            cluster.getName(), backend.service());
                }
                continue;
            }
            if (!ip && backend.nodePort() == 0) {
                if (!warnOnce(cluster, ingress, "no-node-port " + backend.service() + ":" + backend.port())) {
                    continue;
                }
                if (fellBack) {
                    LOG.warnv("Ingress {0} of EKS cluster {1} answers 503 on its routes to Service {2} port {3}: it has no "
                            + "NodePort, and without the VPC pod network (FLOCI_SERVICES_EKS_VPC_POD_NETWORK) Floci''s "
                            + "load balancers reach the node, not its pods", ingress.stack(), cluster.getName(),
                            backend.service(), String.valueOf(backend.port()));
                } else {
                    LOG.warnv("Ingress {0} of EKS cluster {1} answers 503 on its routes to Service {2} port {3}: target "
                            + "type instance needs a NodePort, which it has none of", ingress.stack(), cluster.getName(),
                            backend.service(), String.valueOf(backend.port()));
                }
                continue;
            }
            // A failed endpoints read leaves an ip group's targets as they are.
            List<Endpoint> ready = endpoints == null ? null
                    : endpoints.getOrDefault(endpointKey(ingress.namespace(), backend.service(), backend.portName()), List.of());
            String name = ip ? ipGroupName(cluster, ingress.stack(), backend)
                    : EksAutoModeElb.resourceName(cluster, KIND, ingress.stack(), "-" + backend.nodePort());
            wanted.add(name);
            TargetGroup group = groups.get(name);
            if (group == null) {
                String vpcId = cluster.getResourcesVpcConfig() == null ? null : cluster.getResourcesVpcConfig().getVpcId();
                group = elb.createTargetGroup(region, name, "HTTP", null,
                        ip ? ipGroupPort(backend, ready == null ? List.of() : ready) : backend.nodePort(),
                        vpcId, ip ? "ip" : "instance", "HTTP", "traffic-port", true, ingress.healthCheckPath(), 15, 5,
                        null, null, null, "ipv4", tags(cluster, ingress, backend.resource(ingress)));
            } else if (!ingress.healthCheckPath().equals(group.getHealthCheckPath())) {
                elb.modifyTargetGroup(region, group.getTargetGroupArn(), null, null, null, ingress.healthCheckPath(),
                        null, null, null, null, null);
            }
            if (ip) {
                if (ready != null) {
                    setTargets(region, group, ready);
                }
            } else {
                resources.registerNode(region, group, node);
            }
            groupArns.put(backend, group.getTargetGroupArn());
        }
        // Without a default backend the listener's default is a fixed 404, as AWS makes it (measured).
        Action defaultAction = ingress.defaultBackend() == null ? fixedResponse("404")
                : actionOf(ingress.defaultBackend(), groupArns);
        // A new listener answers 503 until setRules has made its rules, so the default backend gets no request of theirs.
        List<Listener> listeners = elb.describeListeners(region, lb.getLoadBalancerArn(), null);
        Listener listener = listeners.stream().filter(l -> Integer.valueOf(80).equals(l.getPort())).findFirst()
                .orElseGet(() -> elb.createListener(region, lb.getLoadBalancerArn(), "HTTP", 80, null, null,
                        List.of(fixedResponse("503")), null, tags(cluster, ingress, "LoadBalancer")));
        setRules(cluster, region, listener, ingress, groupArns, defaultAction);
        groups.forEach((name, group) -> {
            if (!wanted.contains(name)) {
                elb.deleteTargetGroup(region, group.getTargetGroupArn());
            }
        });
        return ip || node != null;
    }

    /**
     * An {@code ip} target group's name: the Service port's number, with the Service hashed in, as two Services of one
     * Ingress may serve one port number.
     */
    static String ipGroupName(Cluster cluster, String stack, Backend backend) {
        return EksAutoModeElb.resourceName(cluster, IP_KIND + backend.service() + ":", stack, "-" + backend.port());
    }

    /**
     * The target groups made for the Ingress {@code stack}, both types, in one inventory pass: an {@code instance}
     * group's name hashes {@link #KIND}, an {@code ip} group's the Service its resource tag names.
     */
    private Map<String, TargetGroup> targetGroupsOf(Cluster cluster, String region, String stack) {
        return resources.targetGroupsOf(cluster, region, STACK_TAG, tags -> {
            String resource = tags == null ? null : tags.get(RESOURCE_TAG);
            if (resource == null || !resource.startsWith(stack + "-") || resource.lastIndexOf(':') <= stack.length() + 1) {
                return List.of(KIND);
            }
            return List.of(KIND, IP_KIND + resource.substring(stack.length() + 1, resource.lastIndexOf(':')) + ":");
        }, stack);
    }

    /** The key {@link #readyEndpoints} files a Service port's endpoints under. */
    static String endpointKey(String namespace, String service, String portName) {
        return namespace + "/" + service + ":" + portName;
    }

    /**
     * An {@code ip} target group's port: the Service's numeric target port, else, for a named one, the port its
     * first ready endpoint serves, else the Service port. Each target is registered with its own pod port.
     */
    private static int ipGroupPort(Backend backend, List<Endpoint> ready) {
        if (backend.targetPort() > 0) {
            return backend.targetPort();
        }
        return ready.isEmpty() ? backend.port() : ready.getFirst().port();
    }

    /** The group's targets become the Service's ready endpoints: new ones registered, gone ones deregistered. */
    private void setTargets(String region, TargetGroup group, List<Endpoint> ready) {
        Set<Endpoint> missing = new LinkedHashSet<>(ready);
        List<TargetDescription> gone = new ArrayList<>();
        List<TargetDescription> have = group.getTargets() == null ? List.of() : List.copyOf(group.getTargets());
        for (TargetDescription target : have) {
            Integer port = target.getPort() == null ? group.getPort() : target.getPort();
            if (port == null || !missing.remove(new Endpoint(target.getId(), port))) {
                gone.add(target);
            }
        }
        // New pods are registered before gone ones leave, so a rollout that replaces every pod never empties the group.
        if (!missing.isEmpty()) {
            List<TargetDescription> added = new ArrayList<>();
            for (Endpoint endpoint : missing) {
                TargetDescription target = new TargetDescription();
                target.setId(endpoint.address());
                target.setPort(endpoint.port());
                added.add(target);
            }
            elb.registerTargets(region, group.getTargetGroupArn(), added);
        }
        if (!gone.isEmpty()) {
            elb.deregisterTargets(region, group.getTargetGroupArn(), gone);
        }
    }

    private static String warningPrefix(Cluster cluster, AlbIngress ingress) {
        return cluster.getArn() + "\n" + ingress.stack() + " " + ingress.uid() + "\n";
    }

    /** Whether this is the first time the Ingress meets {@code what}, so its warning is logged once. */
    private boolean warnOnce(Cluster cluster, AlbIngress ingress, String what) {
        return warned.add(warningPrefix(cluster, ingress) + what);
    }

    /**
     * The listener's rules become the Ingress's routes, in order, when they differ, and its default action
     * {@code defaultAction}. The old rules go once ELBv2 has taken all the new ones, which get priorities below or above
     * theirs, and the new default, which so never takes the requests of a new rule or of an old one. Rules go last
     * first, so a wider one never takes the requests of a narrower one that went before it.
     */
    private void setRules(Cluster cluster, String region, Listener listener, AlbIngress ingress,
                          Map<Backend, String> groupArns, Action defaultAction) {
        List<Rule> current = elb.describeRules(region, listener.getListenerArn(), null).stream()
                .filter(rule -> !"default".equals(rule.getPriority())).toList();
        List<String> desired = new ArrayList<>();
        List<Route> routes = ingress.routes().stream().map(route -> taken(cluster, ingress, route))
                .filter(Objects::nonNull).toList();
        for (Route route : routes) {
            desired.add(route.host() + " " + route.paths() + " " + groupArns.get(route.backend()));
        }
        List<String> have = current.stream().map(EksAutoModeIngresses::describe).toList();
        if (have.equals(desired)) {
            setDefault(region, listener, defaultAction);
            return;
        }
        boolean roomBelow = current.stream().allMatch(rule -> Integer.parseInt(rule.getPriority()) > routes.size());
        int priority = roomBelow ? 1 : Integer.parseInt(current.getLast().getPriority()) + 1;
        List<Rule> made = new ArrayList<>();
        try {
            for (Route route : routes) {
                made.add(elb.createRule(region, listener.getListenerArn(), conditions(route), priority++,
                        List.of(actionOf(route.backend(), groupArns)), Map.of()));
            }
            setDefault(region, listener, defaultAction);
        } catch (RuntimeException e) {
            made.reversed().forEach(rule -> elb.deleteRule(region, rule.getRuleArn()));
            throw e;
        }
        current.reversed().forEach(rule -> elb.deleteRule(region, rule.getRuleArn()));
    }

    /** The listener's default action becomes {@code wanted}: a new listener's, or a changed default backend's. */
    private void setDefault(String region, Listener listener, Action wanted) {
        if (!sameAction(listener.getDefaultActions(), wanted)) {
            elb.modifyListener(region, listener.getListenerArn(), null, null, null, null, List.of(wanted), null);
        }
    }

    /**
     * The route as a rule ELBv2 takes. One whose host or path is too long for a rule, or has too many wildcards,
     * becomes one of no backend for all that begins as it does, so a wider route doesn't take its requests. Null, and
     * left out, when ELBv2 refuses that too: a host without a dot fits no rule.
     */
    private Route taken(Cluster cluster, AlbIngress ingress, Route route) {
        String refusal = refusalOf(route);
        if (refusal == null) {
            return route;
        }
        // An Ingress host has one wildcard at most, and gets a second one where it is cut.
        String host = shortened(route.host(), 2);
        int wildcards = Math.max(1, (MOST_WILDCARDS - (host == null ? 0 : wildcards(host))) / route.paths().size());
        Route shortened = new Route(host, route.paths().stream().map(path -> shortened(path, wildcards)).distinct()
                .toList(), null);
        if (refusalOf(shortened) == null) {
            if (warnOnce(cluster, ingress, "refused " + route.host() + " " + route.paths())) {
                LOG.warnv("Ingress {0} of EKS cluster {1} answers 503 for host {2} on {3}: {4}", ingress.stack(),
                        cluster.getName(), Objects.toString(shortened.host(), "*"),
                        String.join(", ", shortened.paths()), refusal);
            }
            return shortened;
        }
        if (warnOnce(cluster, ingress, "refused-host " + route.host())) {
            LOG.warnv("Ingress {0} of EKS cluster {1} leaves out a route for host {2}: {3}", ingress.stack(),
                    cluster.getName(), Objects.toString(route.host(), "*"), refusal);
        }
        return null;
    }

    /** Why ELBv2 refuses the route's conditions, null when it takes them. */
    private static String refusalOf(Route route) {
        try {
            ElbV2Service.requireConditions(conditions(route));
            return null;
        } catch (AwsException e) {
            return e.getMessage();
        }
    }

    /**
     * A pattern a rule takes for every value {@code pattern} matches: itself, or its beginning when it is too long or
     * has more than {@code most} wildcards.
     */
    private static String shortened(String pattern, int most) {
        if (pattern == null) {
            return null;
        }
        String fitting = pattern.length() <= LONGEST_CONDITION ? pattern
                : pattern.substring(0, LONGEST_CONDITION - 1) + "*";
        while (wildcards(fitting) > most) {
            int last = Math.max(fitting.lastIndexOf('*'), fitting.lastIndexOf('?'));
            String before = fitting.substring(0, last);
            fitting = before.substring(0, Math.max(before.lastIndexOf('*'), before.lastIndexOf('?'))) + "*";
        }
        return fitting;
    }

    private static int wildcards(String pattern) {
        return (int) pattern.chars().filter(character -> character == '*' || character == '?').count();
    }

    private static List<RuleCondition> conditions(Route route) {
        List<RuleCondition> conditions = new ArrayList<>();
        if (route.host() != null) {
            conditions.add(condition("host-header", List.of(route.host())));
        }
        conditions.add(condition("path-pattern", route.paths()));
        return conditions;
    }

    /**
     * A rule as {@link #setRules} compares it: its host, its path patterns and the target group it forwards to, null
     * when it answers 503.
     */
    private static String describe(Rule rule) {
        String host = null;
        List<String> paths = List.of();
        for (RuleCondition condition : rule.getConditions()) {
            if ("host-header".equals(condition.getField())) {
                host = condition.getValues().isEmpty() ? null : condition.getValues().getFirst();
            } else if ("path-pattern".equals(condition.getField())) {
                paths = condition.getValues();
            }
        }
        String target = rule.getActions().isEmpty() ? null : rule.getActions().getFirst().getTargetGroupArn();
        return host + " " + paths + " " + target;
    }

    private static RuleCondition condition(String field, List<String> values) {
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        condition.setValues(new ArrayList<>(values));
        if ("host-header".equals(field)) {
            condition.setHostHeaderValues(new ArrayList<>(values));
        } else {
            condition.setPathPatternValues(new ArrayList<>(values));
        }
        return condition;
    }

    private static boolean sameAction(List<Action> actions, Action wanted) {
        if (actions == null || actions.size() != 1) {
            return false;
        }
        Action have = actions.getFirst();
        return Objects.equals(have.getType(), wanted.getType())
                && Objects.equals(have.getTargetGroupArn(), wanted.getTargetGroupArn())
                && Objects.equals(have.getFixedResponseStatusCode(), wanted.getFixedResponseStatusCode());
    }

    private static Action forward(String targetGroupArn) {
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(Objects.requireNonNull(targetGroupArn));
        return action;
    }

    /**
     * Forwards to the backend's target group. One without a group can't be served and answers a fixed 503, as the AWS
     * Load Balancer Controller does by default for a Service or an action that isn't there.
     */
    private static Action actionOf(Backend backend, Map<Backend, String> groupArns) {
        String group = groupArns.get(backend);
        return group == null ? fixedResponse("503") : forward(group);
    }

    private static Action fixedResponse(String statusCode) {
        Action action = new Action();
        action.setType("fixed-response");
        action.setFixedResponseStatusCode(statusCode);
        action.setFixedResponseContentType("text/plain");
        return action;
    }

    private static Map<String, String> tags(Cluster cluster, AlbIngress ingress, String resource) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put(EksAutoModeElb.CLUSTER_TAG, cluster.getName());
        tags.put(STACK_TAG, ingress.stack());
        tags.put(RESOURCE_TAG, resource);
        return tags;
    }

    private void delete(Cluster cluster, String region, String stack, LoadBalancer lb) {
        resources.delete(cluster, region, STACK_TAG, KIND, stack, lb);
        targetGroupsOf(cluster, region, stack).values()
                .forEach(group -> elb.deleteTargetGroup(region, group.getTargetGroupArn()));
        LOG.infov("Deleted Application Load Balancer {0} of Ingress {1} of EKS cluster {2}",
                lb.getLoadBalancerName(), stack, cluster.getName());
    }
}
