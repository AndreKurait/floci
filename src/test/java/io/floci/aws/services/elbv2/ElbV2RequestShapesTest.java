package io.floci.aws.services.elbv2;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The requests and AWS's answers are those recorded in
 * https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6/wire/elbv2
 */
class ElbV2RequestShapesTest {

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            DescribeLoadBalancerAttributes; ; null at 'loadBalancerArn'; not be null
            DescribeTargetHealth; ; null at 'targetGroupArn'; not be null
            DescribeListeners; PageSize=0; '0' at 'pageSize'; have value greater than or equal to 1
            DescribeRules; PageSize=401; '401' at 'pageSize'; have value less than or equal to 400
            ModifyListener; ListenerArn=a&Protocol=SCTP; 'SCTP' at 'protocol'; \
            satisfy enum value set: [UDP, TCP, TCP_UDP, GENEVE, HTTP, HTTPS, TLS, TCP_QUIC, QUIC]
            CreateTargetGroup; Name=a&TargetType=IP; 'IP' at 'targetType'; \
            satisfy enum value set: [lambda, ip, instance, alb]
            DescribeSSLPolicies; LoadBalancerType=classic; 'classic' at 'loadBalancerType'; \
            satisfy enum value set: [gateway, network, application]
            DescribeTargetHealth; TargetGroupArn=a&Include.member.1=all; '[all]' at 'include'; \
            satisfy constraint: [Member must satisfy enum value set: [All, AnomalyDetection]]
            ModifyTargetGroup; TargetGroupArn=a&UnhealthyThresholdCount=11; '11' at 'unhealthyThresholdCount'; \
            have value less than or equal to 10
            RegisterTargets; TargetGroupArn=a&Targets.member.1.Id=i&Targets.member.1.Port=0; \
            '0' at 'targets.1.member.port'; have value greater than or equal to 1
            RemoveTags; ResourceArns.member.1=a&TagKeys.member.1=; '[]' at 'tagKeys'; \
            satisfy constraint: [Member must have length less than or equal to 128, \
            Member must have length greater than or equal to 1, \
            Member must satisfy regular expression pattern: ^([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)$]
            """)
    void aRequestOutsideTheModelIsAnsweredWithAwssText(String operation, String request, String member, String rule) {
        ElbV2Service service = mock(ElbV2Service.class);

        Response response = new ElbV2QueryHandler(service).handle(operation, parameters(request), "us-west-2");

        assertEquals(400, response.getStatus());
        String xml = response.getEntity().toString().replace("&apos;", "'");
        assertThat(xml, containsString("<Code>ValidationError</Code>"));
        assertThat(xml, containsString("<Message>1 validation error detected: Value " + member
                + " failed to satisfy constraint: Member must " + rule + "</Message>"));
        verifyNoInteractions(service);
    }

    @Test
    void aRequestInsideTheModelIsTaken() {
        assertDoesNotThrow(() -> ElbV2RequestShapes.check("DescribeRules", parameters("ListenerArn=a&PageSize=400")));
        assertDoesNotThrow(() -> ElbV2RequestShapes.check("CreateRule", parameters("ListenerArn=a&Priority=50000"
                + "&Conditions.member.1.Field=path-pattern&Conditions.member.1.Values.member.1=/a"
                + "&Actions.member.1.Type=redirect&Actions.member.1.RedirectConfig.Protocol=#{protocol}"
                + "&Actions.member.1.RedirectConfig.StatusCode=HTTP_302")));
    }

    private static MultivaluedMap<String, String> parameters(String request) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        for (String parameter : request == null ? new String[0] : request.split("&")) {
            String[] member = parameter.split("=", 2);
            parameters.add(member[0], member[1]);
        }
        return parameters;
    }
}
