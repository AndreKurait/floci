package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.equalTo;

/**
 * Who reads a service last accessed report: "The {@code JobId} returned by {@code GenerateServiceLastAccessedDetail}
 * must be used by the same role within a session, or by the same user". To another principal of the account the job
 * does not exist, as AWS's evaluation suite records it for a user and a role session.
 */
@QuarkusTest
class ServiceLastAccessedReaderIntegrationTest {

    private static final String ACCOUNT = "868799000004";
    private static final String ROOT = auth(ACCOUNT, "iam");

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String subject;

    @BeforeEach
    void nameTheSubject() {
        String name = uniqueName("reported");
        EnforcementFixtures.createUser(cleanup, baseUri.getPort(), ROOT, name);
        subject = "arn:aws:iam::" + ACCOUNT + ":user/" + name;
    }

    @Test
    void aReportIsReadByWhoGeneratedItAndNobodyElse() {
        Map<String, String> callers = new LinkedHashMap<>();
        callers.put("root", ROOT);
        callers.put("user", user());
        callers.put("other user", user());
        callers.put("role", session(role()));
        callers.put("other role", session(role()));
        Map<String, String> jobs = new LinkedHashMap<>();
        callers.forEach((name, caller) -> jobs.put(name, generate(caller)));

        callers.forEach((name, caller) -> jobs.forEach((owner, job) -> {
            if (!owner.equals(name)) {
                assertGone(caller, job, "GetServiceLastAccessedDetails", "JobId", job);
                assertGone(caller, job, "GetServiceLastAccessedDetailsWithEntities", "JobId", job,
                        "ServiceNamespace", "iam");
            }
        }));
        callers.forEach((name, caller) -> assertRead(caller, jobs.get(name)));
    }

    @Test
    void anotherSessionOfTheRoleReadsIt() {
        String role = role();
        String job = generate(session(role));

        assertRead(session(role), job);
    }

    /** A role of the same name is another one, as its unique ID is. */
    @Test
    void aRoleMadeAnewUnderTheNameDoesNotReadIt() {
        String role = role();
        String name = role.substring(role.lastIndexOf('/') + 1);
        String job = generate(session(role));
        EnforcementFixtures.removeRole(baseUri.getPort(), ROOT, name);

        String again = session(role(name));

        assertGone(again, job, "GetServiceLastAccessedDetails", "JobId", job);
    }

    /** A key IAM does not hold acts as the account's root user, and so does the account ID given for one. */
    @Test
    void aKeyIamDoesNotHoldReadsWhatTheRootUserGenerated() {
        String root = auth("000000000000", "iam");
        String job = generated(iam(root, "GenerateServiceLastAccessedDetails", "Arn",
                "arn:aws:iam::aws:policy/ReadOnlyAccess"));

        assertRead(auth("test", "iam"), job);
    }

    private void assertRead(String caller, String job) {
        iam(caller, "GetServiceLastAccessedDetails", "JobId", job).statusCode(200);
        iam(caller, "GetServiceLastAccessedDetailsWithEntities", "JobId", job, "ServiceNamespace", "iam")
                .statusCode(200);
    }

    private void assertGone(String caller, String job, String operation, String... params) {
        iam(caller, operation, params).statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"))
                .body("ErrorResponse.Error.Message", equalTo("Job " + job + " does not exist."));
    }

    private String generate(String caller) {
        return generated(iam(caller, "GenerateServiceLastAccessedDetails", "Arn", subject));
    }

    private static String generated(ValidatableResponse answer) {
        return answer.statusCode(200).extract().path(
                "GenerateServiceLastAccessedDetailsResponse.GenerateServiceLastAccessedDetailsResult.JobId");
    }

    private String user() {
        String name = uniqueName("reader");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), ROOT, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), ROOT, name, "inline", reports());
        return auth(key, "iam");
    }

    private String role() {
        return role(uniqueName("reader"));
    }

    private String role(String name) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + ACCOUNT + "\"}"), reports());
    }

    private String session(String role) {
        return auth(EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, role).accessKeyId(), "iam");
    }

    private static String reports() {
        return policyOf(statement("Allow", "iam:*", "*"));
    }

    private ValidatableResponse iam(String caller, String action, String... parameters) {
        return EnforcementFixtures.query(baseUri.getPort(), caller, action, parameters);
    }
}
