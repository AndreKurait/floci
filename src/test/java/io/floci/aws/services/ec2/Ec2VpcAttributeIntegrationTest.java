package io.floci.aws.services.ec2;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final Ec2Client ec2 = account.client(Ec2Client.builder());
    private String vpc;

    @BeforeEach
    void aVpc() {
        vpc = ec2.createVpc(request -> request.cidrBlock("10.209.0.0/16")).vpc().vpcId();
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
        ec2("ModifyVpcAttribute", account.id(), "us-east-1").formParam("VpcId", vpc)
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
