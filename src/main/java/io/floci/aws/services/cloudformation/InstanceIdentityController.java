package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryServiceResolver;
import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.AutoScalingService.AutoScalingInstanceDetails;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.services.ec2.model.Instance;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * The requests cfn-init, cfn-get-metadata and cfn-signal make when they are given no credentials: "if no credentials
 * are specified, CloudFormation checks for stack membership and limits the scope of the call to the stack that the
 * instance belongs to"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-helper-scripts-reference.html">CloudFormation
 * helper scripts</a>). The tools then send {@code Authorization: CFN_V1 <document>:<signature>}, the instance identity
 * document in base64 and its signature, both from the metadata service of the instance.
 *
 * <p>This is the only place that takes them for a caller, whether or not IAM is enforced, and it decides the whole
 * request. The signature has to be one the metadata service gave for that very document. Account, Region and instance
 * come from the document alone. The instance has to run and to belong to the stack ({@link StackInstances}), and
 * {@link #ACTIONS} are all it may ask. Whatever cannot be shown is refused, and a stack that does not exist is refused
 * as one that is not the instance's.
 *
 * <p>AWS documents no answer for these refusals. They are the ones its list of common errors has
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/CommonErrors.html).
 */
@Path(InstanceIdentityController.PATH)
@ApplicationScoped
public class InstanceIdentityController {

    static final String PATH = "/_cloudformation-instance";
    private static final String SCHEME = "CFN_V1";

    /** What the tools do for the instance they run on. cfn-hup's listener for commands is not among them. */
    private static final Set<String> ACTIONS = Set.of("DescribeStackResource", "SignalResource");
    private static final Set<String> RUNS = Set.of("pending", "running");
    private static final Logger LOG = Logger.getLogger(InstanceIdentityController.class);

    private final InstanceIdentitySignature signatures;
    private final Ec2Service ec2;
    private final AutoScalingService autoScaling;
    private final CloudFormationService stacks;
    private final CloudFormationQueryHandler handler;
    private final RegionResolver regionResolver;
    private final jakarta.enterprise.inject.Instance<ClosedAccountLookup> closedAccounts;
    private final ObjectMapper json;

    @Inject
    public InstanceIdentityController(InstanceIdentitySignature signatures, Ec2Service ec2,
                                      AutoScalingService autoScaling, CloudFormationService stacks,
                                      CloudFormationQueryHandler handler, RegionResolver regionResolver,
                                      jakarta.enterprise.inject.Instance<ClosedAccountLookup> closedAccounts,
                                      ObjectMapper json) {
        this.signatures = signatures;
        this.ec2 = ec2;
        this.autoScaling = autoScaling;
        this.stacks = stacks;
        this.handler = handler;
        this.regionResolver = regionResolver;
        this.closedAccounts = closedAccounts;
        this.json = json;
    }

    /** What a document says of its instance, once its signature is checked. */
    private record Identity(String accountId, String region, String instanceId) {
    }

    @GET
    @RunOnVirtualThread
    public Response answer(@HeaderParam("Authorization") String authorization, @HeaderParam("Host") String host,
                           @Context UriInfo uriInfo) {
        MultivaluedMap<String, String> request = uriInfo.getQueryParameters();
        try {
            Identity caller = verified(authorization);
            String endpointRegion = regionResolver.resolveRegionFromServiceHost(
                    RequestHost.of(host, uriInfo.getRequestUri()));
            String action = AwsQueryServiceResolver.action(request);
            return RequestScopes.callAsService(caller.accountId(), caller.region(), () -> {
                if (action == null || !ACTIONS.contains(action)
                        || endpointRegion != null && !endpointRegion.equals(caller.region())
                        || !mayName(caller, request.getFirst("StackName"))) {
                    LOG.debugv("Refusing a CloudFormation request signed with the identity of {0}", caller);
                    throw new AwsException("AccessDenied", "You don't have permission to perform this action. Verify"
                            + " that your IAM policy includes the required permissions.", 403);
                }
                return handler.handle(action, request, caller.region());
            });
        } catch (AwsException refused) {
            return handler.error(request, refused);
        }
    }

    /** Whether the header is of the tools' scheme, also in a spelling that is not theirs, which is refused. */
    public static boolean isIdentity(String authorization) {
        return authorization != null && authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length());
    }

    /** The instance whose document the request carries, with the signature Floci's metadata service gave for it. */
    private Identity verified(String authorization) {
        if (authorization != null && authorization.startsWith(SCHEME + " ")) {
            String[] credential = authorization.substring(SCHEME.length() + 1).split(":", -1);
            String document = credential.length == 2 ? decoded(credential[0]) : null;
            if (signatures.matches(document, credential[credential.length - 1])) {
                JsonNode fields = json.readTree(document);
                return new Identity(fields.path("accountId").asString(), fields.path("region").asString(),
                        fields.path("instanceId").asString());
            }
        }
        throw notSigned();
    }

    /** The refusal of an identity that is not signed, or not taken where the request goes. */
    public static AwsException notSigned() {
        return new AwsException("IncompleteSignature", "The request signature doesn't conform to AWS standards. Verify"
                + " that you're using valid AWS credentials and that your request is properly formatted. If you're"
                + " using an SDK, ensure it's up to date.", 400);
    }

    private static String decoded(String document) {
        try {
            return new String(Base64.getDecoder().decode(document), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            // No document: refused as one that nobody signed.
            return null;
        }
    }

    /** Whether the instance runs and the stack {@code stackName} names, of its own account and Region, is its own. */
    private boolean mayName(Identity caller, String stackName) {
        Instance instance = ec2.findInstanceForAccount(caller.accountId(), caller.region(), caller.instanceId())
                .filter(found -> found.getState() != null && RUNS.contains(found.getState().getName())).orElse(null);
        if (instance == null || stackName == null || stackName.isBlank()
                || closedAccounts.isResolvable() && closedAccounts.get().isClosed(caller.accountId())) {
            return false;
        }
        List<Stack> named;
        try {
            named = stacks.describeStacks(stackName, caller.region());
        } catch (AwsException _) {
            // It does not exist, which the instance is not told.
            return false;
        }
        List<String> groups = autoScaling
                .describeAutoScalingInstances(caller.region(), List.of(caller.instanceId())).stream()
                .map(AutoScalingInstanceDetails::autoScalingGroupName).toList();
        return named.stream().anyMatch(stack -> StackInstances.holds(stack, instance, groups));
    }
}
