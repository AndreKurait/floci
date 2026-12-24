package io.floci.aws.services.acm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.AcmException;
import software.amazon.awssdk.services.acm.model.ResourceInUseException;
import software.amazon.awssdk.services.acm.model.Tag;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A tag under {@code floci.services.acm.in-use-by-tag-prefix} names a user of its certificate and is listed nowhere.
 * Policies see it as any other tag: its key has to be allowed to set and to remove it, and conditions on the
 * certificate's tags read it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AcmInUseByTagIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String KEY = "example:in-use-by:1";
    private static final String USER = "arn:aws:example:us-east-1:000000000000:thing/one";
    private static final Tag TEAM = Tag.builder().key("team").value("payments").build();
    private static final Tag IN_USE = Tag.builder().key(KEY).value(USER).build();

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private AcmClient owner;

    @BeforeEach
    void anOwnerWithoutAPolicy() {
        owner = AwsTestClients.create(AcmClient.builder(), "test", REGION, endpoint);
        cleanup.register(owner::close);
    }

    @Test
    void settingAndRemovingSuchATagIsAskedForAsForAnyOther() {
        String arn = certificate(TEAM);
        try (AcmClient reader = client("\"acm:DescribeCertificate\"", "{}")) {
            denied(() -> reader.addTagsToCertificate(r -> r.certificateArn(arn).tags(IN_USE)));
            assertEquals(List.of(), usersOf(reader, arn));
        }
        try (AcmClient service = client("\"acm:AddTagsToCertificate\",\"acm:RemoveTagsFromCertificate\"", """
                {"ForAllValues:StringLike":{"aws:TagKeys":"example:in-use-by:*"}}""")) {
            denied(() -> service.addTagsToCertificate(r -> r.certificateArn(arn).tags(IN_USE, TEAM)));
            service.addTagsToCertificate(r -> r.certificateArn(arn).tags(IN_USE));

            assertEquals(List.of(USER), usersOf(owner, arn));
            assertEquals(List.of(TEAM), owner.listTagsForCertificate(r -> r.certificateArn(arn)).tags());
            assertThrows(ResourceInUseException.class, () -> owner.deleteCertificate(r -> r.certificateArn(arn)));

            try (AcmClient reader = client("\"acm:DescribeCertificate\",\"acm:AddTagsToCertificate\"", "{}")) {
                denied(() -> reader.removeTagsFromCertificate(r -> r.certificateArn(arn).tags(IN_USE)));
                assertEquals(List.of(USER), usersOf(reader, arn));
            }
            service.removeTagsFromCertificate(r -> r.certificateArn(arn).tags(IN_USE));
        }
        assertEquals(List.of(), usersOf(owner, arn));
    }

    @Test
    void aConditionOnTheTagsOfTheCertificateReadsIt() {
        String used = certificate(TEAM, IN_USE);
        String unused = certificate(TEAM);
        try (AcmClient caller = client("\"acm:DescribeCertificate\"", """
                {"StringEquals":{"aws:ResourceTag/%s":"%s"}}""".formatted(KEY, USER))) {
            assertEquals(List.of(USER), usersOf(caller, used));
            denied(() -> usersOf(caller, unused));
        }
    }

    private static List<String> usersOf(AcmClient client, String arn) {
        return client.describeCertificate(r -> r.certificateArn(arn)).certificate().inUseBy();
    }

    private String certificate(Tag... tags) {
        String arn = owner.requestCertificate(r -> r.domainName("in-use-" + suffix() + ".example.test").tags(tags))
                .certificateArn();
        cleanup.register(() -> {
            owner.removeTagsFromCertificate(r -> r.certificateArn(arn).tags(IN_USE));
            owner.deleteCertificate(r -> r.certificateArn(arn));
        });
        return arn;
    }

    private AcmClient client(String actions, String condition) {
        String name = "certificates-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "own", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":[%s],"Resource":"*","Condition":%s}]}"""
                .formatted(actions, condition));
        return AwsTestClients.create(AcmClient.builder(), user.accessKeyId(), user.secretAccessKey(), REGION, endpoint);
    }

    private static void denied(Executable call) {
        assertEquals("AccessDeniedException", assertThrows(AcmException.class, call).awsErrorDetails().errorCode());
    }
}
