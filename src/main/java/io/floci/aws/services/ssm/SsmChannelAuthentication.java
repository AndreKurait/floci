package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SessionTokenCheck;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Clock;
import java.util.function.UnaryOperator;

/** Authenticates the control- and data-channel handshakes before they can carry a node's commands or sessions. */
@ApplicationScoped
public class SsmChannelAuthentication {
    private static final Logger LOG = Logger.getLogger(SsmChannelAuthentication.class);

    private final IamService iam;
    private final RegionResolver regions;
    private final CallerCallAuthorizer authorizer;
    private final Clock clock;
    private final Ec2Service ec2;

    @Inject
    public SsmChannelAuthentication(IamService iam, RegionResolver regions,
                                    CallerCallAuthorizer authorizer, Clock clock, Ec2Service ec2) {
        this.iam = iam;
        this.regions = regions;
        this.authorizer = authorizer;
        this.clock = clock;
        this.ec2 = ec2;
    }

    record Caller(String account, String region, String accessKey, String arn, String sourceIp,
                  boolean secureTransport) {}

    Caller authenticate(String method, URI uri, UnaryOperator<String> headers,
                        UnaryOperator<String> query, byte[] body, String action,
                        String sourceIp, boolean secureTransport) {
        Caller caller = verify(method, uri, headers, query, body, sourceIp, secureTransport);
        RequestScopes.runAs(caller.account(), caller.region(), () -> authorize(caller, action));
        return caller;
    }

    /** Verifies the SigV4 signature and returns the signing identity, without authorizing an action. */
    Caller verify(String method, URI uri, UnaryOperator<String> headers, UnaryOperator<String> query,
                  byte[] body, String sourceIp, boolean secureTransport) {
        String authorization = headers.apply("Authorization");
        SigV4SignedRequest signed = authorization == null || authorization.isBlank()
                ? SigV4SignedRequest.fromQuery(query)
                : SigV4SignedRequest.fromHeader(authorization, headers.apply("X-Amz-Date"));
        CredentialScope scope = signed == null ? null : CredentialScope.parse(signed.credential());
        if (scope == null || !"ssmmessages".equals(scope.service())
                || AwsPartitions.forRegion(scope.region()).isEmpty()
                || (signed.presigned() && !SigV4SignedRequest.ALGORITHM.equals(query.apply("X-Amz-Algorithm")))
                || !signed.amzDate().startsWith(scope.date())
                || signed.freshness(clock.instant()) != SigV4SignedRequest.Freshness.FRESH
                || !SigV4RequestValidator.containsHeader(signed.signedHeaders(), "host")) {
            throw denied("A current ssmmessages SigV4 signature is required.");
        }
        String token = signed.presigned() ? query.apply("X-Amz-Security-Token")
                : headers.apply("X-Amz-Security-Token");
        boolean localTest = "test".equals(scope.accessKeyId());
        String account = localTest ? regions.getDefaultAccountId()
                : iam.resolveAccountId(scope.accessKeyId()).orElseThrow(() -> denied("Invalid signing credential."));
        return RequestScopes.callAs(account, scope.region(), () -> {
            if (SessionTokenCheck.of(iam, scope.accessKeyId(), token) != SessionTokenCheck.VALID) {
                throw denied("Invalid session token.");
            }
            String secret = (localTest ? SigV4RequestValidator.legacySecretKey(iam) : iam.findSecretKey(scope.accessKeyId(), token))
                    .orElseThrow(() -> denied("Invalid signing credential."));
            try {
                String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                        name -> "host".equals(name) ? RequestHost.of(headers.apply(name), uri) : headers.apply(name));
                String payloadHash = SigV4Canonicalization.payloadHash(headers.apply("x-amz-content-sha256"),
                        signed.signedHeaders(), body, false);
                if (!SigV4Canonicalization.signatureMatches(method, uri.getRawPath(),
                        SigV4Canonicalization.canonicalQueryString(uri.getRawQuery(), signed.presigned()),
                        canonicalHeaders, signed.signedHeaders(), payloadHash, signed.amzDate(),
                        scope, secret, signed.signature())) {
                    throw denied("The request signature does not match.");
                }
            } catch (AwsException denied) {
                throw denied;
            } catch (Exception invalid) {
                LOG.debugv(invalid, "Could not verify an SSM control-channel signature");
                throw denied("The request signature could not be verified.");
            }
            String arn = localTest ? regions.buildGlobalArn("iam", account, IamResourceType.ROOT.prefix())
                    : iam.resolveCallerArn(scope.accessKeyId())
                            .orElseThrow(() -> denied("Invalid signing identity."));
            return new Caller(account, scope.region(), scope.accessKeyId(), arn, sourceIp, secureTransport);
        });
    }

    /** A channel stays usable only while its account is open: one closed after it opened is refused at once. */
    private void requireOpenAccount(Caller caller) {
        if (iam.accountClosed(caller.account())) {
            throw denied("The channel credential is no longer valid.");
        }
    }

    void authorize(Caller caller, String action) {
        requireOpenAccount(caller);
        if (!"test".equals(caller.accessKey())
                && !iam.resolveAccountId(caller.accessKey()).filter(caller.account()::equals).isPresent()) {
            throw denied("The channel credential is no longer valid.");
        }
        Decision decision = authorizer.authorizeUnscopedRequest(caller.accessKey(), caller.account(),
                caller.arn(), "ssmmessages:" + action, caller.region(), caller.sourceIp(), caller.secureTransport());
        if (decision != Decision.ALLOW) {
            throw denied("The caller cannot perform ssmmessages:" + action + ".");
        }
    }

    /** Authorizes an action whose AWS authorization model names a resource, such as a session. */
    void authorizeResource(Caller caller, String action, String resourceArn) {
        requireOpenAccount(caller);
        if (!"test".equals(caller.accessKey())
                && !iam.resolveAccountId(caller.accessKey()).filter(caller.account()::equals).isPresent()) {
            throw denied("The channel credential is no longer valid.");
        }
        Decision decision = RequestScopes.callAs(caller.account(), caller.region(), () ->
                authorizer.authorizeRequestWithResourceKeys(caller.accessKey(), caller.account(), caller.arn(),
                        "ssmmessages:" + action, resourceArn, AwsRegions.partitionFor(caller.region()),
                        caller.sourceIp(), caller.secureTransport()));
        if (decision != Decision.ALLOW) {
            throw denied("The caller cannot perform ssmmessages:" + action + " on " + resourceArn + ".");
        }
    }

    void authorizeNode(Caller caller, String instanceId) {
        requireOpenAccount(caller);
        RequestScopes.runAs(caller.account(), caller.region(), () ->
                iam.findEc2SessionInstanceId(caller.accessKey()).ifPresent(ownedInstance -> {
                    if (!ownedInstance.equals(instanceId)
                            || ec2.findInstanceForAccount(caller.account(), caller.region(), instanceId).isEmpty()) {
                        throw denied("The instance credential belongs to a different managed node.");
                    }
                }));
    }

    static AwsException denied(String message) {
        return new AwsException("AccessDeniedException", message, 403);
    }
}
