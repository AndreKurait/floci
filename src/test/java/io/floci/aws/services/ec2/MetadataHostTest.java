package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MetadataHostTest {

    private static final String ROLE = "\"arn\":\"arn:aws:iam::111122223333:role/app/web-*\"";

    private static String host(String roles) {
        return """
                {"accountId":"111122223333","region":"eu-west-1","instanceId":"i-0123456789abcdef0","roles":[%s]}
                """.formatted(roles);
    }

    private static String role(String fields) {
        return host("{" + ROLE + "," + fields + "}");
    }

    @Test
    void readsAHostWithARoleOfEc2AndOneOfAnotherService() {
        MetadataHost host = MetadataHost.parse(host("{" + ROLE + """
                ,"servicePrincipal":"ec2.amazonaws.com"},
                {"arn":"arn:aws:iam::111122223333:role/worker","servicePrincipal":"hosts.example.internal",
                 "sessionName":"worker-1","context":{"hosts.example.internal:fleet":["blue"]}}"""));

        assertEquals("111122223333", host.getOwnerId());
        assertEquals("eu-west-1", host.getRegion());
        assertEquals("eu-west-1a", host.getPlacement().getAvailabilityZone());
        assertEquals("i-0123456789abcdef0", host.getInstanceId());
        assertEquals(List.of(
                new MetadataHost.Role("arn:aws:iam::111122223333:role/app/web-*", "ec2.amazonaws.com",
                        "i-0123456789abcdef0", Map.of()),
                new MetadataHost.Role("arn:aws:iam::111122223333:role/worker", "hosts.example.internal",
                        "worker-1", Map.of("hosts.example.internal:fleet", List.of("blue")))), host.roles());
        assertEquals(List.of(true, false), host.roles().stream().map(MetadataHost.Role::ofInstance).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "true", "[]", "{", "{}",
            "{\"accountId\":\"111122223333\",\"region\":\"eu-west-1\"}",
            "{\"accountId\":\"111122223333\",\"region\":\"eu-west-1\",\"instanceId\":\"i-0123456789abcdef0\",\"roles\":{}}",
            "{\"accountId\":\"111122223333\",\"region\":\"eu-west-1\",\"instanceId\":\"i-0123456789abcdef0\",\"roles\":[\"web\"]}"
    })
    void refusesALabelThatIsNoHost(String label) {
        assertThrows(IllegalArgumentException.class, () -> MetadataHost.parse(label));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"roles\":[]"})
    void readsAHostWithoutARole(String roles) {
        MetadataHost host = MetadataHost.parse("""
                {"accountId":"111122223333","region":"eu-west-1","instanceId":"i-0123456789abcdef0"%s}
                """.formatted(roles));

        assertEquals("i-0123456789abcdef0", host.getInstanceId());
        assertEquals(List.of(), host.roles());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"111122223333\"|\"11112222333\"", "\"111122223333\"|111122223333", "\"eu-west-1\"|\"mars-1\"",
            "\"eu-west-1\"|\"\"", "\"i-0123456789abcdef0\"|\"web-1\"", "\"roles\":|\"owner\":\"me\",\"roles\":",
            "\"roles\":|\"region\":\"eu-west-1\",\"roles\":"
    })
    void refusesAHostWithAFieldThatIsWrong(String change) {
        String label = role("\"servicePrincipal\":\"ec2.amazonaws.com\"");
        MetadataHost.parse(label);
        String[] sides = change.split("\\|");
        assertThrows(IllegalArgumentException.class, () -> MetadataHost.parse(label.replace(sides[0], sides[1])));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::444455556666:role/app/web", "arn:aws-cn:iam::111122223333:role/app/web",
            "arn:aws:iam::111122223333:user/web", "arn:aws:iam::111122223333:role/*", "arn:aws:iam::111122223333:role/app/*",
            "arn:aws:iam::111122223333:role/a*b", "arn:aws:iam::111122223333:role/*/web", "web"
    })
    void refusesARoleThatIsNotOneOfTheHostsAccount(String arn) {
        assertThrows(IllegalArgumentException.class, () -> MetadataHost.parse(
                host("{\"arn\":\"" + arn + "\",\"servicePrincipal\":\"ec2.amazonaws.com\"}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"sessionName\":\"web-1\"",
            "\"servicePrincipal\":\"ec2\"",
            "\"servicePrincipal\":\"ec2.amazonaws.com\",\"sessionName\":\"web-1\"",
            "\"servicePrincipal\":\"hosts.example.internal\",\"sessionName\":\"a b\"",
            "\"servicePrincipal\":\"hosts.example.internal\",\"context\":{}",
            "\"servicePrincipal\":\"hosts.example.internal\",\"context\":{\"hosts.example.internal:fleet\":\"blue\"}",
            "\"servicePrincipal\":\"hosts.example.internal\",\"context\":{\"aws:SourceArn\":[\"arn:aws:s3:::any\"]}",
            "\"servicePrincipal\":\"hosts.example.internal\",\"policy\":\"any\""
    })
    void refusesARoleWithAFieldThatIsWrong(String fields) {
        assertThrows(IllegalArgumentException.class, () -> MetadataHost.parse(role(fields)));
    }

    @Test
    void refusesWhatFollowsTheObject() {
        assertThrows(IllegalArgumentException.class,
                () -> MetadataHost.parse(role("\"servicePrincipal\":\"ec2.amazonaws.com\"") + "{}"));
    }
}
