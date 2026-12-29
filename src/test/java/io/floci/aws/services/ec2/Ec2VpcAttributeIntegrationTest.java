package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.VpcAttributeName;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.Ec2Requests.ec2;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ModifyVpcAttribute sets one attribute in a request, as AWS answered in
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_modify_vpc_attribute_conflicting_attrs_rejected.py">
 * several attributes</a> and
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_modify_vpc_attribute_no_attributes_specified_rejected.py">
 * no attribute</a>.
 */
@QuarkusTest
class Ec2VpcAttributeIntegrationTest {

    private static final String ACCOUNT = "555566668262";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String vpc;

    @BeforeEach
    void aVpc() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.209.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
    }

    @Test
    void severalAttributesInOneRequestAreRefusedAndNoneIsSet() {
        assertAwsError("InvalidParameterCombination", 400,
                "Fields for multiple attribute types specified: enableDnsHostnames, enableDnsSupport",
                () -> ec2.modifyVpcAttribute(request -> request.vpcId(vpc)
                        .enableDnsSupport(value -> value.value(false)).enableDnsHostnames(value -> value.value(true))));
        assertTrue(dnsSupport());
        assertFalse(dnsHostnames());

        ec2.modifyVpcAttribute(request -> request.vpcId(vpc).enableDnsHostnames(value -> value.value(true)));
        assertTrue(dnsHostnames());
        assertTrue(dnsSupport());
    }

    @Test
    void aRequestWithoutAnAttributeIsRefused() {
        assertAwsError("InvalidParameterCombination", 400, "No attributes specified.",
                () -> ec2.modifyVpcAttribute(request -> request.vpcId(vpc)));
    }

    @Test
    void aValueThatIsNotABooleanDoesNotTurnAnAttributeOff() {
        ec2("ModifyVpcAttribute", ACCOUNT, "us-east-1").formParam("VpcId", vpc)
                .formParam("EnableDnsSupport.Value", "yes").post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
        assertTrue(dnsSupport());
    }

    private boolean dnsSupport() {
        return ec2.describeVpcAttribute(request -> request.vpcId(vpc).attribute(VpcAttributeName.ENABLE_DNS_SUPPORT))
                .enableDnsSupport().value();
    }

    private boolean dnsHostnames() {
        return ec2.describeVpcAttribute(request -> request.vpcId(vpc)
                .attribute(VpcAttributeName.ENABLE_DNS_HOSTNAMES)).enableDnsHostnames().value();
    }
}
