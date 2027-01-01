package io.floci.aws.services.cloudfront;

import io.floci.aws.config.StepFunctionsProxyTlsProfile;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontS3AuthServingTest.conditionalReadPolicy;
import static io.restassured.RestAssured.given;

/** CloudFront reaches an origin that Floci serves where Floci's own TLS proxy has the public port. */
@QuarkusTest
@TestProfile(StepFunctionsProxyTlsProfile.class)
class CloudFrontFlociOriginTlsIntegrationTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @ConfigProperty(name = "floci.port")
    int publicPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anOriginThatFlociServesAnswersOnBothProtocols() {
        String bucket = "cf-tls-" + Long.toString(System.nanoTime(), 36);
        CustomOriginDistributions distributions = new CustomOriginDistributions(cloudFrontService, cleanup);
        Distribution website = distributions.website(s3Service, bucket);
        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putBucketPolicy(bucket, conditionalReadPolicy(bucket, "IpAddress", "aws:SourceIp", "127.0.0.1/32"));
        Distribution itself = distributions.create(CustomOriginDistributions.origin("localhost", "/" + bucket,
                publicPort, 443, "http-only"), ALL_VIEWER_EXCEPT_HOST_HEADER);

        for (String scheme : new String[] {"http", "https"}) {
            given().relaxedHTTPSValidation().baseUri(scheme + "://127.0.0.1").port(publicPort)
                    .header("Host", website.getDomainName()).when().get("/").then().statusCode(200);
            given().relaxedHTTPSValidation().baseUri(scheme + "://127.0.0.1").port(publicPort)
                    .header("Host", itself.getDomainName()).when().get("/index.html").then().statusCode(200);
        }
    }
}
