package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.ServiceWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Writes a VPC flow log's files to its S3 bucket as AWS's log delivery does: as {@code delivery.logs.amazonaws.com},
 * for the flow log's account, where the bucket's policy lets it, with the {@code bucket-owner-full-control} ACL that
 * policy asks for. With IAM enforcement off nothing is checked, and no policy is changed.
 */
@ApplicationScoped
public class FlowLogBucketAccess {

    private static final Logger LOG = Logger.getLogger(FlowLogBucketAccess.class);

    private static final String SERVICE = "delivery.logs";
    private static final String OWNER_ACL = "bucket-owner-full-control";
    private static final String GET_ACL = "s3:GetBucketAcl";
    private static final String PUT_OBJECT = "s3:PutObject";

    private final ServiceCallAuthorizer serviceCalls;
    private final IamEnforcementFilter enforcement;
    private final S3Service s3;

    @Inject
    public FlowLogBucketAccess(ServiceCallAuthorizer serviceCalls, IamEnforcementFilter enforcement, S3Service s3) {
        this.serviceCalls = Objects.requireNonNull(serviceCalls);
        this.enforcement = enforcement;
        this.s3 = s3;
    }

    /** Who creates a flow log, whose permissions decide whether the bucket's policy may be changed for it. */
    @FunctionalInterface
    public interface Creator {

        /** @throws AwsException when the creator may not perform {@code action} on {@code resourceArn} */
        void require(String action, String resourceArn);
    }

    /** A bucket does not take a flow log's files, which {@code CreateFlowLogs} answers for that flow log alone. */
    public static final class LogDestinationException extends AwsException {

        private LogDestinationException(String message) {
            super("400", message, 400);
        }
    }

    /**
     * Refuses the caller of the request being served, with EC2's code, when they may not perform {@code action} of
     * CloudWatch Logs, whose log delivery carries a flow log's files.
     */
    void requireLogDelivery(String action) {
        try {
            requireOfCaller(action, "*");
        } catch (AwsException refused) {
            if (!"AccessDenied".equals(refused.getErrorCode())) {
                throw refused;
            }
            throw new AwsException("UnauthorizedOperation",
                    "You are not authorized to perform this operation. " + refused.getMessage(), 403);
        }
    }

    /** The caller of the request being served. */
    void requireOfCaller(String action, String resourceArn) {
        // No AWS page says what aws:CalledVia names here.
        enforcement.authorizeDelegatedResource(action, resourceArn,
                IamEnforcementFilter.withUnnamedForwardedCall(Map.of()));
    }

    /**
     * Refuses {@code log} when its bucket's policy does not let log delivery read the bucket's ACL and write the flow
     * log's files. What is missing is added to the policy first where {@code creator} may do so: "If the user creating
     * the flow log owns the bucket and has PutBucketPolicy and GetBucketPolicy permissions for the bucket, we
     * automatically attach the following policy to the bucket. [...] Otherwise, the bucket owner must add this policy
     * to the bucket, [...] or flow log creation fails" (Amazon VPC user guide, "Amazon S3 bucket permissions for flow
     * logs"). The statements join those the bucket has, as "that statement is appended to the bucket's resource policy"
     * (CloudWatch Logs user guide, "Logs sent to Amazon S3").
     *
     * @throws LogDestinationException when the files could not be delivered
     */
    void requireDeliverable(FlowLog log, Creator creator) {
        if (isDeliverable(log)) {
            return;
        }
        String bucket = log.getBucketName();
        if (s3.findBucketRegion(bucket).isEmpty()) {
            throw new LogDestinationException("LogDestination: " + bucket + " does not exist");
        }
        if (!admitsDelivery(log, creator) || !isDeliverable(log)) {
            throw new LogDestinationException(
                    "Access Denied for LogDestination: " + bucket + ". Please check LogDestination permission");
        }
    }

    /**
     * Writes a file of {@code log}, which S3 refuses with {@code AccessDenied} where the bucket's policy does not allow
     * it, or that of the AWS KMS key the bucket encrypts with.
     */
    void write(FlowLog log, String key, byte[] file) {
        String bucket = log.getBucketName();
        RequestScopes.callAsService(log.getAccountId(), log.getRegion(), () -> {
            if (!mayWrite(log, key) && s3.findBucketRegion(bucket).isPresent()) {
                throw S3Service.accessDeniedException(bucket, key);
            }
            return s3.putObject(bucket, key, file, "application/octet-stream", Map.of("content-encoding", "gzip"),
                    new PutObjectOptions().withAcl(OWNER_ACL)
                            .withServiceWriter(new ServiceWriter(SERVICE, sourceArn(log), log.getAccountId())));
        });
    }

    private boolean isDeliverable(FlowLog log) {
        return mayReadAcl(log) && mayWrite(log, FlowLogService.s3Folder(log));
    }

    private boolean mayReadAcl(FlowLog log) {
        return mayUse(log, GET_ACL, bucketArn(log), Map.of());
    }

    private boolean mayWrite(FlowLog log, String key) {
        String bucket = log.getBucketName();
        return mayUse(log, PUT_OBJECT, S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key),
                Map.of("s3:x-amz-acl", List.of(OWNER_ACL)));
    }

    private boolean mayUse(FlowLog log, String action, String resourceArn, Map<String, List<String>> requestKeys) {
        return serviceCalls.authorize(SERVICE, action, resourceArn, sourceArn(log), log.getAccountId(), requestKeys)
                == Decision.ALLOW;
    }

    /**
     * Adds what {@code log} needs to the policy of its bucket, or gives false where {@code creator} may not. One at a
     * time, as flow logs made together for one bucket each add to what the policy holds.
     */
    private synchronized boolean admitsDelivery(FlowLog log, Creator creator) {
        String bucket = log.getBucketName();
        String bucketArn = bucketArn(log);
        if (!log.getAccountId().equals(s3.getBucketOwnerAccountId(bucket))) {
            return false;
        }
        try {
            creator.require("s3:GetBucketPolicy", bucketArn);
            creator.require("s3:PutBucketPolicy", bucketArn);
            ObjectNode policy = s3.findBucketPolicy(bucket)
                    .map(held -> (ObjectNode) JacksonConfig.jsonMapper().readTree(held))
                    .orElseGet(FlowLogBucketAccess::newPolicy);
            ArrayNode statements = JacksonConfig.jsonMapper().createArrayNode();
            JsonNode held = policy.path("Statement");
            statements.addAll(held.isObject() ? List.of(held) : List.copyOf(held.values()));
            // "If [...] the bucket policy contains a NotAction or NotPrincipal element, adding log delivery permissions
            // to the bucket automatically and creating a log subscription will fail" (Logs sent to Amazon S3).
            if (statements.values().stream().anyMatch(of -> of.has("NotAction") || of.has("NotPrincipal"))) {
                return false;
            }
            if (!mayReadAcl(log)) {
                addStatement(statements, "AWSLogDeliveryAclCheck", GET_ACL, bucketArn, log);
            }
            if (!mayWrite(log, FlowLogService.s3Folder(log))) {
                addStatement(statements, "AWSLogDeliveryWrite", PUT_OBJECT,
                        bucketArn + "/" + FlowLogService.s3AccountFolder(log) + "*", log)
                        .withObject("Condition").withObject("StringEquals").put("s3:x-amz-acl", OWNER_ACL);
            }
            policy.set("Statement", statements);
            s3.putBucketPolicy(bucket, policy.toString());
            return true;
        } catch (AwsException refused) {
            LOG.infov("The policy of bucket {0} is not changed for a flow log: {1}", bucket, refused.getMessage());
            return false;
        }
    }

    private static ObjectNode newPolicy() {
        return JacksonConfig.jsonMapper().createObjectNode()
                .put("Version", "2012-10-17").put("Id", "AWSLogDeliveryWrite20150319");
    }

    /** A statement of the policy AWS documents, limited to the flow logs of the account and Region of {@code log}. */
    private static ObjectNode addStatement(ArrayNode statements, String sid, String action, String resource,
                                           FlowLog log) {
        ObjectNode statement = statements.addObject().put("Sid", sid).put("Effect", "Allow");
        statement.putObject("Principal").put("Service", ServicePrincipals.of(SERVICE));
        statement.put("Action", action).put("Resource", resource);
        ObjectNode condition = statement.putObject("Condition");
        condition.putObject("StringEquals").put("aws:SourceAccount", log.getAccountId());
        condition.putObject("ArnLike").put("aws:SourceArn", sourceArn(log));
        return statement;
    }

    /** "The source ARN is the wildcard (*) ARN of the logs service" (the same page). */
    private static String sourceArn(FlowLog log) {
        return AwsArnUtils.Arn.of("logs", log.getRegion(), log.getAccountId(), "*").toString();
    }

    private String bucketArn(FlowLog log) {
        String bucket = log.getBucketName();
        return S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket);
    }
}
