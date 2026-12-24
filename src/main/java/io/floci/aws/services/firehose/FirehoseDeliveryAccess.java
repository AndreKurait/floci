package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.SchemaConfiguration;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.model.PutObjectOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What Firehose's own writes need under IAM enforcement. A delivery stream writes to its S3 destination as the
 * destination's role, as on AWS: Firehose assumes the role, so its trust policy has to allow
 * {@code firehose.amazonaws.com} for this stream, with {@code aws:SourceArn} the stream, {@code aws:SourceAccount}
 * its account and {@code sts:ExternalId} the account, as the trust policy in the Firehose developer guide's
 * "Grant Firehose access to an Amazon S3 destination" conditions it; and the role's policies, its permissions boundary,
 * the account's service control policies and the bucket's policy have to allow {@code s3:PutObject} on the object.
 * floci-duck, which converts a batch in Floci's staging bucket, gets a session that reaches only that batch's staging
 * objects. A delivery stream that reads a Kinesis stream reads it as the source's role, which has to trust Firehose as
 * the destination's role does, be allowed the Kinesis actions the developer guide's source-role policy lists, and be
 * allowed to use the stream's KMS key when the stream is encrypted. A Lambda transform is invoked as the processor's
 * {@code RoleArn} and the Glue table of a converting stream is read as its schema's {@code RoleARN}, each checked the
 * same way. With IAM enforcement off nothing but a key KMS cannot use is checked.
 */
@ApplicationScoped
public class FirehoseDeliveryAccess {

    private static final Logger LOG = Logger.getLogger(FirehoseDeliveryAccess.class);

    static final String SERVICE = "firehose";
    private static final String KMS_ENCRYPTION = "aws:kms";
    /**
     * The Kinesis actions a poll of a source stream performs: the ones of the Firehose developer guide's source-role
     * policy for a Kinesis data stream that Floci's poll calls, which does not list the stream's shards.
     */
    static final List<String> SOURCE_ACTIONS = List.of("kinesis:DescribeStream", "kinesis:GetShardIterator",
            "kinesis:GetRecords");
    /** How long the session floci-duck converts one batch with lives at most. */
    static final Duration STAGING_SESSION_LIFETIME = Duration.ofMinutes(15);

    private final ServiceRoleCallAuthorizer roles;
    private final IamEnforcementFilter enforcement;
    private final KinesisKeyAuthorizer streamKeys;

    @Inject
    public FirehoseDeliveryAccess(ServiceRoleCallAuthorizer roles, IamEnforcementFilter enforcement,
                                  KinesisKeyAuthorizer streamKeys) {
        this.roles = roles;
        this.enforcement = enforcement;
        this.streamKeys = Objects.requireNonNull(streamKeys);
    }

    /** A call a role may not make, with the error code and message Firehose reports for it. */
    public record Refusal(String code, String message) {
    }

    /** Whether IAM enforcement is on, so Firehose's writes are its roles'. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * Refuses a write of {@code key} to {@code bucket} that the role of {@code destination}, which the write serves,
     * may not make for {@code stream} with the encryption the destination asks for.
     *
     * @throws IllegalStateException naming the object and the role when it may not, so the batch stays buffered and is
     *                               retried, as Firehose retries a delivery S3 refuses
     */
    public void requirePut(DeliveryStreamDescription stream, S3Destination destination, String bucket, String key) {
        if (!enforcement.enforces()) {
            return;
        }
        String roleArn = destination.getRoleArn();
        String kmsKeyArn = destination.kmsKeyArn();
        String account = stream.getAccountId();
        String objectArn = S3ResourceArns.object(AwsArnUtils.parse(stream.getDeliveryStreamARN()).partition(),
                bucket, key);
        if (roles.authorizeWithResourceKeys(SERVICE, roleArn == null ? "" : roleArn, "s3:PutObject", objectArn,
                stream.getDeliveryStreamARN(), account, Map.of("sts:ExternalId", List.of(account)),
                kmsKeyArn == null ? Map.of() : Map.of("s3:x-amz-server-side-encryption", List.of(KMS_ENCRYPTION),
                        "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(kmsKeyArn))) != Decision.ALLOW) {
            throw new IllegalStateException("Firehose cannot write s3://" + bucket + "/" + key + ": the role "
                    + roleArn + " does not let " + ServicePrincipals.of(SERVICE) + " perform s3:PutObject on "
                    + objectArn);
        }
    }

    /**
     * Has a write for {@code destination}, null for a stream without one, encrypted with the AWS KMS key the
     * destination names, and S3 ask AWS KMS for its key, that one or the bucket's, as the destination's role.
     */
    public void writeFor(S3Destination destination, PutObjectOptions options) {
        if (destination == null) {
            return;
        }
        if (enforcement.enforces()) {
            options.withCallerRole(destination.getRoleArn());
        }
        if (destination.kmsKeyArn() != null) {
            options.withServerSideEncryption(KMS_ENCRYPTION).withSseKmsKeyId(destination.kmsKeyArn());
        }
    }

    /**
     * Refuses a read of the Kinesis stream {@code streamArn} for {@code stream} that {@code roleArn}, the role of its
     * source, may not make: Firehose assumes the role, so its trust policy has to allow {@code firehose.amazonaws.com}
     * for this stream as it does for an S3 destination's role, and the role's policies, its permissions boundary, the
     * account's service control policies and, for another account's stream, the stream's resource policy have to allow
     * each of {@link #SOURCE_ACTIONS} on the stream. A delivery stream with no role is refused.
     *
     * @throws IllegalStateException naming the stream, the role and the action, so nothing is read and the next poll
     *                               tries again, as it does for a source stream that does not exist
     */
    public void requireSourceRead(DeliveryStreamDescription stream, String roleArn, String streamArn) {
        if (!enforcement.enforces()) {
            return;
        }
        for (String action : SOURCE_ACTIONS) {
            if (!mayCall(stream, roleArn == null ? "" : roleArn, action, streamArn)) {
                throw new IllegalStateException("Firehose cannot read " + streamArn + ": the role " + roleArn
                        + " does not let " + ServicePrincipals.of(SERVICE) + " perform " + action + " on it");
            }
        }
    }

    /**
     * Refuses a read of the Kinesis stream {@code streamArn} that {@code roleArn}, the role of the delivery stream's
     * source, may not make: when the stream is encrypted the role has to be allowed {@code kms:Decrypt} on its key, as
     * the consumers of the stream are. A stream with no key, or a key the role may use, is not refused.
     *
     * @throws IllegalStateException naming the stream and the reason, so nothing is read and the next poll tries again,
     *                               as it does for a source stream that does not exist
     */
    public void requireSourceKey(String roleArn, String streamArn) {
        Optional<String> refusal = streamKeys.roleRefusal(roleArn, "GetRecords", streamArn);
        if (refusal.isPresent()) {
            throw new IllegalStateException("Firehose cannot read " + streamArn + " as the role " + roleArn + ": "
                    + refusal.get());
        }
    }

    /**
     * Why {@code roleArn}, the role of the stream's Lambda processor, may not invoke {@code functionArn} for
     * {@code stream}, or nothing when it may: Firehose assumes the role, as it does an S3 destination's, and the role's
     * policies, and the function's own policy when it is another account's, have to allow {@code lambda:InvokeFunction}
     * on the function, version or alias the processor names. A function that does not exist is refused in the same
     * words, so the answer does not tell whether it does. The codes and messages are the ones the Firehose developer
     * guide lists for Lambda invocation errors ("Monitor Amazon Data Firehose using CloudWatch Logs").
     */
    public Optional<Refusal> transformRefusal(DeliveryStreamDescription stream, String roleArn, String functionArn) {
        if (!enforcement.enforces()) {
            return Optional.empty();
        }
        String role = roleArn == null ? "" : roleArn;
        if (mayCall(stream, role, "lambda:InvokeFunction", functionArn)) {
            return Optional.empty();
        }
        LOG.warnv("Firehose stream {0} may not invoke {1} as the role {2}", stream.getDeliveryStreamName(),
                functionArn, role);
        return Optional.of(mayAssume(stream, role)
                ? new Refusal("Lambda.InvokeAccessDenied", "Access was denied. Ensure that the access policy allows "
                        + "access to the Lambda function.")
                : new Refusal("Lambda.AssumeRoleAccessDenied", "Access was denied. Ensure that the trust policy for "
                        + "the provided IAM role allows Amazon Data Firehose to assume the role."));
    }

    /**
     * Why the role of {@code schema} may not read its Glue table for {@code stream}, or nothing when it may: the role
     * has to be allowed {@code glue:GetTable} on the catalog, the database and the table, the resources of the
     * developer guide's policy for data format conversion. {@code region} is the Region the table is read in. The codes
     * and messages are the guide's for data format conversion errors.
     */
    public Optional<Refusal> tableReadRefusal(DeliveryStreamDescription stream, SchemaConfiguration schema,
                                              String region) {
        if (!enforcement.enforces()) {
            return Optional.empty();
        }
        List<String> resources = RequestResources.ofBody("glue:GetTable", JsonNodeFactory.instance.objectNode()
                        .put("DatabaseName", schema.getDatabaseName()).put("Name", schema.getTableName()),
                AwsRegions.partitionFor(region), region, stream.getAccountId(), null);
        return glueRefusal(stream, schema, "glue:GetTable", resources);
    }

    /**
     * As {@link #tableReadRefusal}, for the {@code glue:GetSchemaVersion} a table needs besides whose columns come from
     * the Schema Registry, on {@code schemaResources}, the registry and the schema it takes them from.
     */
    public Optional<Refusal> registryReadRefusal(DeliveryStreamDescription stream, SchemaConfiguration schema,
                                                 List<String> schemaResources) {
        return enforcement.enforces() ? glueRefusal(stream, schema, "glue:GetSchemaVersion", schemaResources)
                : Optional.empty();
    }

    private Optional<Refusal> glueRefusal(DeliveryStreamDescription stream, SchemaConfiguration schema, String action,
                                          List<String> resources) {
        String role = schema.getRoleArn() == null ? "" : schema.getRoleArn();
        if (!resources.isEmpty() && resources.stream().allMatch(resource -> mayCall(stream, role, action, resource))) {
            return Optional.empty();
        }
        LOG.warnv("Firehose stream {0} may not perform {1} on {2} as the role {3}", stream.getDeliveryStreamName(),
                action, resources, role);
        if (roles.roleMissing(role, stream.getAccountId())) {
            return Optional.of(new Refusal("DataFormatConversion.InvalidGlueRole", "Invalid role. Please ensure that "
                    + "the role specified in the data format conversion configuration exists."));
        }
        return Optional.of(new Refusal("DataFormatConversion.AccessDenied", mayAssume(stream, role)
                ? "Access was denied when calling Glue. Please ensure that the role specified in the data format "
                        + "conversion configuration has the necessary permissions."
                : "Access was denied when assuming role. Please ensure that the role specified in the data format "
                        + "conversion configuration has granted the Firehose service permission to assume it."));
    }

    /** Whether {@code role}, which Firehose assumes for {@code stream}, may perform {@code action} on the resource. */
    private boolean mayCall(DeliveryStreamDescription stream, String role, String action, String resource) {
        String account = stream.getAccountId();
        return roles.authorizeWithResourceKeys(SERVICE, role, action, resource, stream.getDeliveryStreamARN(), account,
                Map.of("sts:ExternalId", List.of(account))) == Decision.ALLOW;
    }

    private boolean mayAssume(DeliveryStreamDescription stream, String role) {
        String account = stream.getAccountId();
        return roles.mayAssume(SERVICE, role, stream.getDeliveryStreamARN(), account,
                Map.of("sts:ExternalId", List.of(account)));
    }

    /**
     * The session floci-duck converts one batch of {@code stream} with, reading {@code readKey} and writing
     * {@code writeKey} of {@code stagingBucket} and nothing else; null with IAM enforcement off, when floci-duck signs as
     * the account as before. The caller ends it ({@link #endStagingSession}).
     */
    public IamService.ForwardAccessCredentials stagingSession(DeliveryStreamDescription stream, String stagingBucket,
                                                              String readKey, String writeKey) {
        if (!enforcement.enforces()) {
            return null;
        }
        String account = stream.getAccountId();
        return enforcement.forwardAccessSession(account, account, ServicePrincipals.of(SERVICE),
                List.of(stagingBucket + "/" + readKey), List.of(stagingBucket + "/" + writeKey),
                STAGING_SESSION_LIFETIME);
    }

    /** Ends a session {@link #stagingSession} minted for {@code stream}. */
    public void endStagingSession(DeliveryStreamDescription stream, IamService.ForwardAccessCredentials session) {
        if (session != null) {
            enforcement.endForwardAccessSession(stream.getAccountId(), session.accessKeyId());
        }
    }
}
