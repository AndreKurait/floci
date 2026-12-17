package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * A GroupId sent blank is never read as absent, as measured on AWS (us-east-1, 2026-12-17, AWSREF-01 SG-BLANK-ID and
 * SG-REVOKE-NAME): AuthorizeSecurityGroupIngress, RevokeSecurityGroupIngress and DeleteSecurityGroup refuse it as
 * malformed, before a DryRun is answered, with or without a GroupName beside it;
 * UpdateSecurityGroupRuleDescriptionsIngress/Egress answer a DryRun first, then refuse it beside a GroupName as a
 * combination and alone as a malformed id. Nothing reaches the service.
 */
class Ec2SecurityGroupBlankGroupIdTest {

    private static final String MALFORMED = "The security-group ID '' is malformed";
    private static final String COMBINATION = "The parameter 'groupId' may not be used in combination with 'groupName'.";
    private static final String INVALID_ID = "Invalid id: \"\"";

    /**
     * A rule-description update sending a GroupId beside a GroupName, the named group's own id or another's, is the
     * pair AWS refuses, never resolved or compared, after a DryRun is answered (AWSREF-01 SG-DESC-COMBO); a blank
     * GroupId alone with a DryRun is answered as the DryRun.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "UpdateSecurityGroupRuleDescriptionsIngress|sg-0123456789abcdef0|web|false|400|InvalidParameterCombination|"
                    + COMBINATION,
            "UpdateSecurityGroupRuleDescriptionsIngress|sg-0123456789abcdef0|web|true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set.",
            "UpdateSecurityGroupRuleDescriptionsEgress|sg-0123456789abcdef0|other|false|400|"
                    + "InvalidParameterCombination|" + COMBINATION,
            "UpdateSecurityGroupRuleDescriptionsEgress|sg-0123456789abcdef0|other|true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set.",
            "UpdateSecurityGroupRuleDescriptionsIngress|''||true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set.",
            "UpdateSecurityGroupRuleDescriptionsEgress|''||true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set."})
    void aDescriptionUpdateNamingItsGroupBothWaysIsRefusedAsAwsRefusesIt(String action, String groupId,
                                                                        String groupName, boolean dryRun, int status,
                                                                        String code, String message) {
        Ec2Service service = mock(Ec2Service.class);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("GroupId", groupId);
        if (groupName != null) {
            params.putSingle("GroupName", groupName);
        }
        if (dryRun) {
            params.putSingle("DryRun", "true");
        }
        params.putSingle("IpPermissions.1.IpProtocol", "tcp");
        params.putSingle("IpPermissions.1.FromPort", "22");
        params.putSingle("IpPermissions.1.ToPort", "22");
        params.putSingle("IpPermissions.1.IpRanges.1.CidrIp", "192.0.2.0/24");

        Response response = handler(service).handle(action, params, "us-east-1");

        String body = response.getEntity().toString();
        assertEquals(status, response.getStatus(), body);
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        assertTrue(body.contains(message.replace("'", "&apos;")) || body.contains(message), body);
        verifyNoInteractions(service);
    }

    private static Ec2QueryHandler handler(Ec2Service service) {
        return new Ec2QueryHandler(service, mock(EmulatorConfig.class), mock(FlowLogService.class),
                mock(Ec2EbsEncryptionService.class), mock(Ec2BlockPublicAccessService.class),
                mock(Ec2IpamService.class), mock(RegionResolver.class));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "AuthorizeSecurityGroupIngress|true|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "AuthorizeSecurityGroupIngress|false|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "AuthorizeSecurityGroupIngress|true|true|400|InvalidGroupId.Malformed|" + MALFORMED,
            "RevokeSecurityGroupIngress|true|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "RevokeSecurityGroupIngress|false|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "RevokeSecurityGroupIngress|true|true|400|InvalidGroupId.Malformed|" + MALFORMED,
            "DeleteSecurityGroup|true|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "DeleteSecurityGroup|false|false|400|InvalidGroupId.Malformed|" + MALFORMED,
            "DeleteSecurityGroup|true|true|400|InvalidGroupId.Malformed|" + MALFORMED,
            "UpdateSecurityGroupRuleDescriptionsIngress|true|false|400|InvalidParameterCombination|" + COMBINATION,
            "UpdateSecurityGroupRuleDescriptionsIngress|false|false|400|InvalidGroupId.Malformed|" + INVALID_ID,
            "UpdateSecurityGroupRuleDescriptionsIngress|true|true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set.",
            "UpdateSecurityGroupRuleDescriptionsEgress|true|false|400|InvalidParameterCombination|" + COMBINATION,
            "UpdateSecurityGroupRuleDescriptionsEgress|false|false|400|InvalidGroupId.Malformed|" + INVALID_ID,
            "UpdateSecurityGroupRuleDescriptionsEgress|true|true|412|DryRunOperation|"
                    + "Request would have succeeded, but DryRun flag is set."})
    void aBlankGroupIdIsRefusedAsAwsRefusesIt(String action, boolean withName, boolean dryRun, int status,
                                              String code, String message) {
        Ec2Service service = mock(Ec2Service.class);
        Ec2QueryHandler handler = new Ec2QueryHandler(service, mock(EmulatorConfig.class),
                mock(FlowLogService.class), mock(Ec2EbsEncryptionService.class),
                mock(Ec2BlockPublicAccessService.class), mock(Ec2IpamService.class),
                mock(RegionResolver.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("GroupId", "");
        if (withName) {
            params.putSingle("GroupName", "web");
        }
        if (dryRun) {
            params.putSingle("DryRun", "true");
        }
        if (!"DeleteSecurityGroup".equals(action)) {
            params.putSingle("IpPermissions.1.IpProtocol", "tcp");
            params.putSingle("IpPermissions.1.FromPort", "22");
            params.putSingle("IpPermissions.1.ToPort", "22");
            params.putSingle("IpPermissions.1.IpRanges.1.CidrIp", "192.0.2.0/24");
        }

        Response response = handler.handle(action, params, "us-east-1");

        String body = response.getEntity().toString();
        assertEquals(status, response.getStatus(), body);
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        assertTrue(body.contains(message.replace("'", "&apos;").replace("\"", "&quot;"))
                || body.contains(message), body);
        verifyNoInteractions(service);
    }
}
