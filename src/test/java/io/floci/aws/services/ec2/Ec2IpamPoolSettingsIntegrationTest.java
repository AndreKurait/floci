package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2IpamPoolSettingsIntegrationTest {

    @Test
    void aPoolKeepsTheSettingsItIsCreatedWith() {
        String pool = createPool("AllocationMinNetmaskLength", "20", "AllocationMaxNetmaskLength", "28",
                "AllocationDefaultNetmaskLength", "24", "AutoImport", "true", "PublicIpSource", "byoip",
                "AwsService", "ec2", "PubliclyAdvertisable", "false",
                "AllocationResourceTag.1.Key", "team", "AllocationResourceTag.1.Value", "red",
                "AllocationResourceTag.2.Key", "env", "AllocationResourceTag.2.Value", "dev");
        XmlPath described = ec2("DescribeIpamPools", "IpamPoolId.1", pool);
        String at = "DescribeIpamPoolsResponse.ipamPoolSet.item.";
        assertEquals("20", described.getString(at + "allocationMinNetmaskLength"));
        assertEquals("28", described.getString(at + "allocationMaxNetmaskLength"));
        assertEquals("24", described.getString(at + "allocationDefaultNetmaskLength"));
        assertEquals("true", described.getString(at + "autoImport"));
        assertEquals("byoip", described.getString(at + "publicIpSource"));
        assertEquals("ec2", described.getString(at + "awsService"));
        assertEquals("false", described.getString(at + "publiclyAdvertisable"));
        assertEquals("1", described.getString(at + "poolDepth"));
        assertEquals(List.of("team", "env"), described.getList(at + "allocationResourceTagSet.item.key"));

        XmlPath modified = ec2("ModifyIpamPool", "IpamPoolId", pool,
                "RemoveAllocationResourceTag.1.Key", "env", "RemoveAllocationResourceTag.1.Value", "dev",
                "AddAllocationResourceTag.1.Key", "team", "AddAllocationResourceTag.1.Value", "blue");
        at = "ModifyIpamPoolResponse.ipamPool.allocationResourceTagSet.item.";
        assertEquals(List.of("team"), modified.getList(at + "key"));
        assertEquals("blue", modified.getString(at + "value"));
    }

    @Test
    void aCidrIsDeprovisionedFromItsPool() {
        String pool = createPool();
        String id = ec2("ProvisionIpamPoolCidr", "IpamPoolId", pool, "Cidr", "10.0.0.0/16")
                .getString("ProvisionIpamPoolCidrResponse.ipamPoolCidr.ipamPoolCidrId");
        assertTrue(id.startsWith("ipam-pool-cidr-"), id);
        XmlPath gone = ec2("DeprovisionIpamPoolCidr", "IpamPoolId", pool, "Cidr", "10.0.0.0/16");
        assertEquals(id, gone.getString("DeprovisionIpamPoolCidrResponse.ipamPoolCidr.ipamPoolCidrId"));
        assertEquals("deprovisioned", gone.getString("DeprovisionIpamPoolCidrResponse.ipamPoolCidr.state"));
        assertEquals("", ec2("GetIpamPoolCidrs", "IpamPoolId", pool)
                .getString("GetIpamPoolCidrsResponse.ipamPoolCidrSet"));
    }

    @Test
    void createTagsReachesAnIpam() {
        String ipam = ec2("CreateIpam").getString("CreateIpamResponse.ipam.ipamId");
        ec2("CreateTags", "ResourceId.1", ipam, "Tag.1.Key", "team", "Tag.1.Value", "red");
        assertEquals("red", ec2("DescribeIpams", "IpamId.1", ipam)
                .getString("DescribeIpamsResponse.ipamSet.item.tagSet.item.value"));
        assertEquals("ipam", ec2("DescribeTags", "Filter.1.Name", "resource-id", "Filter.1.Value.1", ipam)
                .getString("DescribeTagsResponse.tagSet.item.resourceType"));
    }

    private static String createPool(String... settings) {
        String scope = ec2("CreateIpam").getString("CreateIpamResponse.ipam.privateDefaultScopeId");
        String[] parameters = new String[settings.length + 4];
        System.arraycopy(settings, 0, parameters, 4, settings.length);
        parameters[0] = "IpamScopeId";
        parameters[1] = scope;
        parameters[2] = "AddressFamily";
        parameters[3] = "ipv4";
        return ec2("CreateIpamPool", parameters).getString("CreateIpamPoolResponse.ipamPool.ipamPoolId");
    }

    private static XmlPath ec2(String action, String... parameters) {
        RequestSpecification request = given()
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/ec2/aws4_request")
                .formParam("Action", action);
        for (int i = 0; i < parameters.length; i += 2) {
            request.formParam(parameters[i], parameters[i + 1]);
        }
        return request.when().post("/").then().statusCode(200).extract().xmlPath();
    }
}
