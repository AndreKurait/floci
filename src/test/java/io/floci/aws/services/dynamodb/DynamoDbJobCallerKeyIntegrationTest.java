package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;

import java.io.IOException;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An import, an export and a bulk operation go on after the request that started them was answered, and ask S3 for
 * each step with the access key the request was signed with. A key that is deleted, or made inactive, while the job
 * runs is refused at its next step, as a request signed with it is.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class DynamoDbJobCallerKeyIntegrationTest extends DynamoDbS3IamTestSupport {

    private static final String FIRST = "in/a.json";
    private static final String SECOND = "in/b.json";
    private static final String LIST = statement("Allow", "s3:ListBucket", "*");
    private static final String READ = statement("Allow", "s3:GetObject", "*");

    @Inject
    DynamoDbCallerAccess access;

    @Inject
    S3Service s3Service;

    @ParameterizedTest
    @ValueSource(strings = {"DeleteAccessKey", "UpdateAccessKey"})
    void aKeyThatEndsBetweenTwoStepsOfAnImportIsRefusedAtTheNextStep(String ending) throws IOException {
        // Catches: an import that goes on reading the caller's bucket after the access key that started it was
        // deleted or deactivated
        String bucket = emptyBucket(ACCOUNT);
        s3(ACCOUNT, s3 -> {
            s3.putObject(r -> r.bucket(bucket).key(FIRST), RequestBody.fromString("{}\n"));
            return s3.putObject(r -> r.bucket(bucket).key(SECOND), RequestBody.fromString("{}\n"));
        });
        String name = "job-caller-" + suffix();
        String iam = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "p", policy(LIST, READ));
        DynamoDbCallerAccess.Caller job = RequestScopes.callAsCaller(ACCOUNT, REGION.id(), key.accessKeyId(), null,
                () -> access.callerOf(Caller.signer(auth(key.accessKeyId(), REGION.id(), "dynamodb")), REGION.id()));

        requireMayList(job, bucket);
        try (DynamoDbS3InputReader.ObjectLines first = open(job, bucket, FIRST)) {
            assertNotNull(first.object());
        }
        if ("DeleteAccessKey".equals(ending)) {
            EnforcementFixtures.query(endpoint.getPort(), iam, ending, "UserName", name, "AccessKeyId",
                    key.accessKeyId()).statusCode(200);
        } else {
            EnforcementFixtures.query(endpoint.getPort(), iam, ending, "UserName", name, "AccessKeyId",
                    key.accessKeyId(), "Status", "Inactive").statusCode(200);
        }

        AwsException refusedRead = assertThrows(AwsException.class, () -> open(job, bucket, SECOND));
        assertEquals("AccessDenied", refusedRead.getErrorCode());
        AwsException refusedList = assertThrows(AwsException.class, () -> requireMayList(job, bucket));
        assertEquals("AccessDenied", refusedList.getErrorCode());
    }

    private static void requireMayList(DynamoDbCallerAccess.Caller job, String bucket) {
        job.requireRequestAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, S3ResourceArns.bucket("aws", bucket),
                DynamoDbCallerAccess.S3Request.listing("in/"));
    }

    /** Reads an object as an import does: once the caller may, and with the caller's use of its key. */
    private DynamoDbS3InputReader.ObjectLines open(DynamoDbCallerAccess.Caller job, String bucket, String key)
            throws IOException {
        job.requireRequestAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, S3ResourceArns.object("aws", bucket, key));
        return new DynamoDbS3InputReader(s3Service, job).open(bucket, key, false);
    }
}
