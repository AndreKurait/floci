package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * What a build asks of S3: it reads its source and writes its artifacts as the project's service role. "CodeBuild uses
 * the service role for all operations that are performed on your behalf", and the policy the user guide gives it has
 * {@code s3:GetObject} for a source and {@code s3:PutObject} for artifacts ("Allow CodeBuild to interact with other
 * AWS services", https://docs.aws.amazon.com/codebuild/latest/userguide/setting-up-service-role.html). Each is decided
 * as the same request made directly by the role is: by the role's policies and the bucket's, from the generated
 * tables, with the use of the AWS KMS key an object is encrypted with. With IAM enforcement off nothing is checked.
 *
 * <p>Every method runs in the request scope of the project's account, which the caller sets.
 */
@ApplicationScoped
public class CodeBuildS3Access {

    private static final String ACCESS_DENIED = "AccessDenied";
    private static final String GET_OBJECT = "s3:GetObject";
    private static final String PUT_OBJECT = "s3:PutObject";

    private final EmulatorConfig config;
    private final ServiceRoleRequestAuthorizer authorizer;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamService iam;
    private final S3Service s3;

    @Inject
    public CodeBuildS3Access(EmulatorConfig config, ServiceRoleRequestAuthorizer authorizer,
                             RoleResourceAccessAuthorizer roleAccess, IamService iam, S3Service s3) {
        this.config = config;
        this.authorizer = authorizer;
        this.roleAccess = roleAccess;
        this.iam = iam;
        this.s3 = s3;
    }

    /**
     * The zip the object {@code key} of {@code bucket} holds, read as {@code serviceRole}, null when it holds nothing.
     *
     * @throws AwsException {@code AccessDenied} when the role may not read the object or use the key it is encrypted
     *         with; the S3 error when the object cannot be found
     */
    byte[] readSource(Project project, String serviceRole, String region, String bucket, String key) {
        if (!config.services().iam().enforcementEnabled()) {
            S3Object source = s3.getObject(bucket, key);
            return source == null ? null : source.getData();
        }
        ServiceRole role = CodeBuildServiceRole.of(project, serviceRole);
        require(role, GET_OBJECT, request(bucket, key), region);
        try (S3Service.ObjectRead read = s3.openObjectAs(session(role), bucket, key, null)) {
            return read.body().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the source " + bucket + "/" + key, e);
        }
    }

    /**
     * Refuses an artifact the role may not write: {@code s3:PutObject} on the object {@code key} of {@code bucket},
     * with the encryption under {@code encryptionKey}, null for none, that the request names. The use of the key is
     * asked of KMS as the role when the object is written.
     *
     * @throws AwsException {@code AccessDenied} when the role may not write the object
     */
    void requireMayWrite(Project project, String serviceRole, String region, String bucket, String key,
                         String encryptionKey) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        ObjectNode request = request(bucket, key);
        if (encryptionKey != null) {
            request.put("ServerSideEncryption", "aws:kms").put("SSEKMSKeyId", encryptionKey);
        }
        require(CodeBuildServiceRole.of(project, serviceRole), PUT_OBJECT, request, region);
    }

    /** Whether {@code error} is the role being refused, by this class or by S3 or AWS KMS as they ask for it. */
    static boolean isRefusal(AwsException error) {
        return ACCESS_DENIED.equals(error.getErrorCode()) || "AccessDeniedException".equals(error.getErrorCode());
    }

    private void require(ServiceRole role, String operation, ObjectNode request, String region) {
        authorizer.refusal(role, operation, request, role.accountId(), region).ifPresent(refusal -> {
            throw new AwsException(ACCESS_DENIED, refusal, 403);
        });
    }

    /** The role as the session S3 asks AWS KMS for the key of an object as: a role no request is signed by. */
    private Caller.Session session(ServiceRole role) {
        IamRole held = roleAccess.role(role.arn()).orElseThrow(() ->
                new AwsException(ACCESS_DENIED, "The role " + role.arn() + " does not exist.", 403));
        return new Caller.Session(iam.resolvePrincipalContext(held.getArn()), roleAccess.serviceSession(held));
    }

    private static ObjectNode request(String bucket, String key) {
        return JsonNodeFactory.instance.objectNode().put("Bucket", bucket).put("Key", key);
    }
}
