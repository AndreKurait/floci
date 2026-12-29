package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** What a request names is checked before it is looked up, with the texts AWS answers. */
class ElbV2RequestedResourcesTest {

    private static final String REGION = "us-west-2";
    private static final String LOAD_BALANCER = arn(REGION, "loadbalancer/app/front/0123456789abcdef");
    private static final String TARGET_GROUP = arn(REGION, "targetgroup/front/0123456789abcdef");
    private static final String LISTENER = arn(REGION, "listener/app/front/0123456789abcdef/fedcba9876543210");

    private final ElbV2Service service = mock(ElbV2Service.class);
    private final MultivaluedMap<String, String> params = new MultivaluedHashMap<>();

    @ParameterizedTest
    @CsvSource({
            "DescribeLoadBalancers, LoadBalancerArns.member.1, load balancer",
            "DescribeTargetGroups, LoadBalancerArn, load balancer",
            "DescribeTargetGroups, TargetGroupArns.member.1, target group",
            "DescribeTargetHealth, TargetGroupArn, target group",
            "ModifyListener, ListenerArn, listener",
            "ModifyListenerAttributes, ListenerArn, listener",
            "DescribeListenerAttributes, ListenerArn, listener",
            "AddListenerCertificates, ListenerArn, listener",
            "RemoveListenerCertificates, ListenerArn, listener",
            "DescribeListenerCertificates, ListenerArn, listener"})
    void anArnOfNothingTheOperationWorksOnIsRefused(String action, String parameter, String kind) {
        String own = switch (kind) {
            case "load balancer" -> LOAD_BALANCER;
            case "target group" -> TARGET_GROUP;
            default -> LISTENER;
        };
        String otherType = "listener".equals(kind) ? LOAD_BALANCER : LISTENER;
        params.putSingle("Attributes.member.1.Key", "tcp.idle_timeout.seconds");
        params.putSingle("Certificates.member.1.CertificateArn", "certificate");

        for (String value : List.of("front", otherType, own.replace(REGION, "us-east-1"),
                own.replace("elasticloadbalancing", "ec2"), own.replace("front", "f".repeat(33)))) {
            params.putSingle(parameter, value);

            assertRefused(action, "'" + value + "' is not a valid " + kind + " ARN");
        }
    }

    @ParameterizedTest
    @CsvSource({"DescribeLoadBalancerAttributes, LoadBalancerArn", "DescribeTargetGroupAttributes, TargetGroupArn"})
    void theAttributesOfNoArnOfTheRegionAreRefused(String action, String parameter) {
        for (String value : List.of("front", LOAD_BALANCER.replace(REGION, "us-east-1"))) {
            params.putSingle(parameter, value);

            assertRefused(action, "'" + value + "' must be in ARN format");
        }
    }

    @Test
    void loadBalancersAreNamedInOneWay() {
        params.putSingle("LoadBalancerArns.member.1", LOAD_BALANCER);
        params.putSingle("Names.member.1", "front");

        assertRefused("DescribeLoadBalancers",
                "Load balancer names and load balancer ARNs cannot be specified at the same time");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LoadBalancerArn,Names.member.1", "LoadBalancerArn,TargetGroupArns.member.1",
            "Names.member.1,TargetGroupArns.member.1"})
    void targetGroupsAreNamedInOneWay(String parameters) {
        // None is an ARN: the combination is refused first.
        for (String parameter : parameters.split(",")) {
            params.putSingle(parameter, "front");
        }

        assertRefused("DescribeTargetGroups", "Target group names, target group ARNs, and a load balancer ARN cannot "
                + "be specified at the same time");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "DescribeLoadBalancers | Names | Up to 20 load balancers can be described at a time, but 21 were specified",
            "DescribeTargetGroups | Names | You cannot describe more than '20' target groups at a time",
            "DescribeTags | ResourceArns | Cannot have more than 20 resources described"})
    void moreThanTwentyAreRefused(String action, String list, String message) {
        for (int member = 1; member <= 21; member++) {
            params.putSingle(list + ".member." + member, "front-" + member);
        }

        assertRefused(action, message);
    }

    @ParameterizedTest
    @CsvSource({"PageSize, 1", "Marker, abc"})
    void namedLoadBalancersAreNotPaged(String parameter, String value) {
        params.putSingle("Names.member.1", "front");
        params.putSingle(parameter, value);

        assertRefused("DescribeLoadBalancers", "Pagination is not supported when specifying load balancers");
    }

    @Test
    void aNameNoLoadBalancerCanHaveIsRefused() {
        String dnsName = "internal-front-1234567890.us-west-2.elb.amazonaws.com";
        params.putSingle("Names.member.1", dnsName);

        assertRefused("DescribeLoadBalancers",
                "The load balancer name '" + dnsName + "' cannot be longer than '32' characters");
    }

    @Test
    void listenersAndRulesAreDescribedOfSomething() {
        assertRefused("DescribeListeners", "You must specify either listener ARNs or a load balancer ARN");
        assertRefused("DescribeRules", "You must specify either listener rule ARNs or a listener ARN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeLoadBalancers", "DescribeTargetGroups"})
    void aMarkerNoAnswerGaveIsRefused(String action) {
        params.putSingle("Marker", "not-a-marker");

        Response response = new ElbV2QueryHandler(service).handle(action, params, REGION);

        assertRefusal(response, action, "Invalid Marker Id: not-a-marker");
    }

    private void assertRefused(String action, String message) {
        assertRefusal(new ElbV2QueryHandler(service).handle(action, params, REGION), action, message);
        verifyNoInteractions(service);
    }

    private static void assertRefusal(Response response, String action, String message) {
        String xml = response.getEntity().toString();
        assertEquals(message, XmlParser.extractFirst(xml, "Message", null), action);
        assertEquals("ValidationError", XmlParser.extractFirst(xml, "Code", null), action);
        assertEquals(400, response.getStatus(), action);
    }

    private static String arn(String region, String resource) {
        return AwsArnUtils.Arn.of("elasticloadbalancing", region, "000000000000", resource).toString();
    }
}
