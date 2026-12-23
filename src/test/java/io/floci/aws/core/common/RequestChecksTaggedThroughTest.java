package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request a role sends is checked for the tagging action its tags need as the enforcement filter checks the same
 * request made directly: where that action is checked through another request's resource (API Gateway's v1 creates
 * need {@code apigateway:PUT} on the tags of what they make), there and nowhere else.
 */
class RequestChecksTaggedThroughTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The resources a request for {@code operation} is checked for {@code action} on, in order. */
    private static List<String> checkedFor(String action, String operation, JsonNode body) {
        return RequestChecks.of(operation, body, "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of())).stream()
                .filter(check -> action.equals(check.action())).map(RequestChecks.Check::resource).toList();
    }

    /** The tags resource of {@code made}, as API Gateway names it: the ARN percent-encoded as one path segment. */
    private static String tagsOf(String made) {
        return "arn:aws:apigateway:us-east-1::/tags/"
                + URLEncoder.encode(made, StandardCharsets.UTF_8).replace("*", "%2A");
    }

    /**
     * Every v1 create that takes tags, with what it makes: the name the request gives it, or any of its kind where
     * API Gateway chooses the id. With tags the request needs {@code apigateway:PUT} on that one's tags and on
     * nothing else; without tags it needs none.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            apigateway:CreateApiKey | {"name":"k"} | arn:aws:apigateway:us-east-1::/apikeys/*
            apigateway:CreateDomainName | {"domainName":"a.example.com"} \
            | arn:aws:apigateway:us-east-1::/domainnames/a.example.com
            apigateway:CreateDomainNameAccessAssociation \
            | {"domainNameArn":"arn:aws:apigateway:us-east-1:000000000000:/domainnames/a.example.com+abc123",\
            "accessAssociationSourceType":"VPCE","accessAssociationSource":"vpce-1"} \
            | arn:aws:apigateway:us-east-1:000000000000:/domainnameaccessassociations/domainname/*/VPCE/vpce-1
            apigateway:CreateRestApi | {"name":"a"} | arn:aws:apigateway:us-east-1::/restapis/*
            apigateway:CreateStage | {"restApiId":"abc123","stageName":"gamma","deploymentId":"d1"} \
            | arn:aws:apigateway:us-east-1::/restapis/abc123/stages/gamma
            apigateway:CreateUsagePlan | {"name":"p"} | arn:aws:apigateway:us-east-1::/usageplans/*
            apigateway:CreateVpcLink \
            | {"name":"l","targetArns":["arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/n/1"]} \
            | arn:aws:apigateway:us-east-1::/vpclinks/*
            apigateway:GenerateClientCertificate | {"description":"c"} \
            | arn:aws:apigateway:us-east-1::/clientcertificates
            """)
    void aV1CreateCarryingTagsNeedsPutOnTheTagsOfWhatItMakesAndOnNothingElse(String operation, String request,
                                                                             String made) throws Exception {
        ObjectNode tagged = (ObjectNode) MAPPER.readTree(request);
        tagged.putObject("tags").put("team", "a");

        assertEquals(List.of(tagsOf(made)), checkedFor("apigateway:PUT", operation, tagged));
        assertEquals(List.of(), checkedFor("apigateway:PUT", operation, MAPPER.readTree(request)));
    }

    @Test
    void aV2CreateCarryingTagsNeedsNoPut() throws Exception {
        assertEquals(List.of(), checkedFor("apigateway:PUT", "apigateway:CreateApi",
                MAPPER.readTree("{\"Name\":\"a\",\"ProtocolType\":\"HTTP\",\"Tags\":{\"team\":\"a\"}}")));
    }
}
