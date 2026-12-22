package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.DeprecatedStatus;
import software.amazon.awssdk.services.cloudformation.model.DescribeTypeResponse;
import software.amazon.awssdk.services.cloudformation.model.ListTypesResponse;
import software.amazon.awssdk.services.cloudformation.model.ProvisioningType;
import software.amazon.awssdk.services.cloudformation.model.RegistryType;
import software.amazon.awssdk.services.cloudformation.model.TypeNotFoundException;
import software.amazon.awssdk.services.cloudformation.model.TypeSummary;
import software.amazon.awssdk.services.cloudformation.model.Visibility;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code ListTypes} and {@code DescribeType} report what this deployment can provision. */
@QuarkusTest
class CloudFormationTypesIntegrationTest {

    private CloudFormationClient cfn;

    @BeforeEach
    void client() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1);
    }

    private List<String> allTypeNames() {
        List<String> names = new ArrayList<>();
        String token = null;
        do {
            String next = token;
            ListTypesResponse page = cfn.listTypes(r -> r.visibility(Visibility.PUBLIC).type(RegistryType.RESOURCE)
                    .deprecatedStatus(DeprecatedStatus.LIVE).provisioningType(ProvisioningType.FULLY_MUTABLE)
                    .maxResults(25).nextToken(next));
            page.typeSummaries().forEach(summary -> names.add(summary.typeName()));
            token = page.nextToken();
        } while (token != null);
        return names;
    }

    @Test
    void everyTypeAProvisionerServesIsListedInNameOrderAcrossPages() {
        List<String> names = allTypeNames();

        for (String served : List.of("AWS::S3::Bucket", "AWS::DynamoDB::Table", "AWS::Lambda::Function",
                "AWS::Kinesis::Stream", "AWS::Scheduler::Schedule", "AWS::CloudFormation::CustomResource",
                "AWS::Serverless::Function")) {
            assertTrue(names.contains(served), served + " is missing from " + names.size() + " listed types");
        }
        assertEquals(names.stream().sorted().toList(), names, "types come in name order, whatever the page size");
        assertEquals(names.size(), names.stream().distinct().count(), "no type is listed twice");
        assertTrue(names.size() > 100, "the whole catalog is listed: " + names.size());
    }

    @Test
    void aSummaryNamesTheTypeItsArnAndThatItIsActivated() {
        TypeSummary bucket = cfn.listTypes(r -> r.visibility(Visibility.PUBLIC)).typeSummaries().stream()
                .filter(summary -> "AWS::S3::Bucket".equals(summary.typeName()))
                .findFirst().orElseGet(() -> cfn.listTypes(r -> r.maxResults(100).visibility(Visibility.PUBLIC))
                        .typeSummaries().stream().findFirst().orElseThrow());
        assertEquals(RegistryType.RESOURCE, bucket.type());
        assertTrue(bucket.typeArn().startsWith("arn:aws:cloudformation:us-east-1::type/resource/AWS-"), bucket.typeArn());
        assertEquals(Boolean.TRUE, bucket.isActivated());
    }

    @Test
    void aPrivateOrModuleListingHasNothingToShow() {
        assertTrue(cfn.listTypes(r -> r.visibility(Visibility.PRIVATE)).typeSummaries().isEmpty());
        assertTrue(cfn.listTypes(r -> r.type(RegistryType.MODULE)).typeSummaries().isEmpty());
        assertTrue(cfn.listTypes(r -> r.deprecatedStatus(DeprecatedStatus.DEPRECATED)).typeSummaries().isEmpty());
    }

    @Test
    void describeTypeAnswersAServedTypeAndRefusesAnUnknownOne() {
        DescribeTypeResponse bucket = cfn.describeType(r -> r.type(RegistryType.RESOURCE).typeName("AWS::S3::Bucket"));
        assertEquals("AWS::S3::Bucket", bucket.typeName());
        assertEquals(ProvisioningType.FULLY_MUTABLE, bucket.provisioningType());
        assertEquals(DeprecatedStatus.LIVE, bucket.deprecatedStatus());
        assertEquals(Visibility.PUBLIC, bucket.visibility());
        assertTrue(bucket.schema().contains("\"typeName\":\"AWS::S3::Bucket\""), bucket.schema());

        TypeNotFoundException unknown = assertThrows(TypeNotFoundException.class,
                () -> cfn.describeType(r -> r.type(RegistryType.RESOURCE).typeName("AWS::Imaginary::Thing")));
        assertEquals(404, unknown.statusCode());
        assertFalse(allTypeNames().contains("AWS::Imaginary::Thing"));
    }
}
