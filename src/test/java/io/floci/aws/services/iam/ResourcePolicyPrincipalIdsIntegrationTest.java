package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.arc.Arc;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * IAM User Guide, "AWS JSON policy elements: Principal": a role's ARN in a resource-based policy "transforms to the
 * role's unique principal ID when you save the policy", so once the role is deleted "The policy no longer applies, even
 * if you recreate the role", and "the principal ID appears in resource-based policies because AWS can no longer map it
 * back to a valid ARN". The policies of SQS, SNS, KMS and S3 have cases of their own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourcePolicyPrincipalIdsIntegrationTest {

    private static final String ACCOUNT = "454545454545";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/%s";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/%s/sx";

    @TestHTTPResource("/")
    URI baseUri;

    @InjectMock
    EcrRegistryManager registry;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void nameRepositories() {
        EcrRegistryMocks.namesRepositories(registry);
    }

    /** Who makes a request: the account itself, or a role session. */
    private record Caller(int port, String accessKeyId, String sessionToken) {

        RequestSpecification signed(String service) {
            RequestSpecification request = given().port(port).header("Authorization", auth(accessKeyId, service));
            return sessionToken == null ? request : request.header("X-Amz-Security-Token", sessionToken);
        }

        /** A request of a JSON protocol, whose {@code body} is written with single quotes. */
        Response json(String service, String target, String body) {
            return json("1.1", service, target, body);
        }

        Response json(String version, String service, String target, String body) {
            return signed(service).header("X-Amz-Target", target).contentType("application/x-amz-json-" + version)
                    .body(body.replace('\'', '"')).when().post("/");
        }
    }

    /** A kind of resource that has a policy, with one request a policy grants on it. */
    private enum Guarded {
        SECRET {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(owner.json("secretsmanager", "secretsmanager.CreateSecret",
                        "{'Name':'%s','SecretString':'v'}".formatted(name))).path("ARN");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "secretsmanager:GetSecretValue", "*"));
                done(owner.json("secretsmanager", "secretsmanager.PutResourcePolicy",
                        "{'SecretId':'%s','ResourcePolicy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.json("secretsmanager", "secretsmanager.GetResourcePolicy",
                        "{'SecretId':'%s'}".formatted(arn))).path("ResourcePolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.json("secretsmanager", "secretsmanager.GetSecretValue",
                        "{'SecretId':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.json("secretsmanager", "secretsmanager.DeleteSecret",
                        "{'SecretId':'%s','ForceDeleteWithoutRecovery':true}".formatted(arn)));
            }
        },
        FUNCTION {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                String role = EnforcementFixtures.createLambdaRole(cleanup, owner.port(), owner.accessKeyId());
                return done(owner.signed("lambda").contentType("application/json").body("""
                        {"FunctionName":"%s","Runtime":"nodejs22.x","Handler":"index.handler","Role":"%s",
                         "Code":{"ZipFile":"%s"}}""".formatted(name, role,
                        LambdaCodeFixtures.nodeJsZipBase64(LambdaFunctionFixtures.OK_HANDLER)))
                        .when().post("/2015-03-31/functions")).path("FunctionArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                owner.signed("lambda").when().delete("/2015-03-31/functions/{function}/policy/read", arn);
                done(owner.signed("lambda").contentType("application/json").body("""
                        {"StatementId":"read","Action":"lambda:GetFunctionConfiguration","Principal":"%s"}"""
                        .formatted(principal)).when().post("/2015-03-31/functions/{function}/policy", arn));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.signed("lambda").when().get("/2015-03-31/functions/{function}/policy", arn))
                        .path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.signed("lambda").when()
                        .get("/2015-03-31/functions/{function}/configuration", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.signed("lambda").when().delete("/2015-03-31/functions/{function}", arn));
            }
        },
        REPOSITORY {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(ecr(owner, "CreateRepository", name, "")).path("repository.repositoryArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "ecr:ListTagsForResource", null));
                done(ecr(owner, "SetRepositoryPolicy", name(arn), ",'policyText':" + quoted(policy)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(ecr(owner, "GetRepositoryPolicy", name(arn), "")).path("policyText");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.json("ecr", "AmazonEC2ContainerRegistry_V20150921.ListTagsForResource",
                        "{'resourceArn':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(ecr(owner, "DeleteRepository", name(arn), ""));
            }

            private Response ecr(Caller owner, String operation, String repository, String more) {
                return owner.json("ecr", "AmazonEC2ContainerRegistry_V20150921." + operation,
                        "{'repositoryName':'%s'%s}".formatted(repository, more));
            }

            private String name(String arn) {
                return AwsArnUtils.parse(arn).resource().substring("repository/".length());
            }
        },
        TABLE {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(table(owner, "CreateTable", """
                        {'TableName':'%s','BillingMode':'PAY_PER_REQUEST',
                         'KeySchema':[{'AttributeName':'id','KeyType':'HASH'}],
                         'AttributeDefinitions':[{'AttributeName':'id','AttributeType':'S'}]}""".formatted(name)))
                        .path("TableDescription.TableArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "dynamodb:DescribeTable", arn));
                done(table(owner, "PutResourcePolicy",
                        "{'ResourceArn':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(table(owner, "GetResourcePolicy", "{'ResourceArn':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return table(caller, "DescribeTable", "{'TableName':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(table(owner, "DeleteTable", "{'TableName':'%s'}".formatted(arn)));
            }

            private Response table(Caller caller, String operation, String body) {
                return caller.json("1.0", "dynamodb", "DynamoDB_20120810." + operation, body);
            }
        },
        FILE_SYSTEM {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(owner.signed("elasticfilesystem").contentType("application/json")
                        .body("{\"CreationToken\":\"%s\"}".formatted(name)).when().post("/2015-02-01/file-systems"))
                        .path("FileSystemArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "elasticfilesystem:DescribeLifecycleConfiguration", arn));
                done(owner.signed("elasticfilesystem").contentType("application/json")
                        .body("{\"Policy\":%s}".formatted(quoted(policy))).when().put(path(arn) + "/policy"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.signed("elasticfilesystem").when().get(path(arn) + "/policy")).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.signed("elasticfilesystem").when().get(path(arn) + "/lifecycle-configuration");
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.signed("elasticfilesystem").when().delete(path(arn)));
            }

            private String path(String arn) {
                return "/2015-02-01/file-systems/" + AwsArnUtils.parse(arn).resourceId();
            }
        },
        VAULT {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(owner.signed("backup").contentType("application/json").body("{}").when()
                        .put("/backup-vaults/" + name)).path("BackupVaultArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "backup:DescribeBackupVault", arn));
                done(owner.signed("backup").contentType("application/json")
                        .body("{\"Policy\":%s}".formatted(quoted(policy))).when().put(path(arn) + "/access-policy"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(owner.signed("backup").when().get(path(arn) + "/access-policy")).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return caller.signed("backup").when().get(path(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(owner.signed("backup").when().delete(path(arn)));
            }

            private String path(String arn) {
                return "/backup-vaults/" + AwsArnUtils.parse(arn).resourceId();
            }
        },
        STREAM {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                done(stream(owner, "CreateStream", "{'StreamName':'%s','ShardCount':1}".formatted(name)));
                return done(stream(owner, "DescribeStreamSummary", "{'StreamName':'%s'}".formatted(name)))
                        .path("StreamDescriptionSummary.StreamARN");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "kinesis:DescribeStreamSummary", arn));
                done(stream(owner, "PutResourcePolicy",
                        "{'ResourceARN':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(stream(owner, "GetResourcePolicy", "{'ResourceARN':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return stream(caller, "DescribeStreamSummary", "{'StreamARN':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(stream(owner, "DeleteStream", "{'StreamARN':'%s'}".formatted(arn)));
            }

            private Response stream(Caller caller, String operation, String body) {
                return caller.json("kinesis", "Kinesis_20131202." + operation, body);
            }
        },
        RULE_GROUP {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(waf(owner, "CreateRuleGroup", """
                        {'Name':'%s','Scope':'REGIONAL','Capacity':1,'Rules':[],'VisibilityConfig':{
                         'SampledRequestsEnabled':false,'CloudWatchMetricsEnabled':false,'MetricName':'rules'}}"""
                        .formatted(name))).path("Summary.ARN");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "wafv2:GetRuleGroup", arn));
                done(waf(owner, "PutPermissionPolicy",
                        "{'ResourceArn':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(waf(owner, "GetPermissionPolicy", "{'ResourceArn':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                String[] resource = AwsArnUtils.parse(arn).resource().split("/");
                return waf(caller, "GetRuleGroup", "{'Name':'%s','Scope':'REGIONAL','Id':'%s'}"
                        .formatted(resource[2], resource[3]));
            }

            @Override
            void delete(Caller owner, String arn) {
                JsonPath group = done(use(owner, arn)).jsonPath();
                done(waf(owner, "DeleteRuleGroup", "{'Name':'%s','Scope':'REGIONAL','Id':'%s','LockToken':'%s'}"
                        .formatted(group.getString("RuleGroup.Name"), group.getString("RuleGroup.Id"),
                                group.getString("LockToken"))));
            }

            private Response waf(Caller caller, String operation, String body) {
                return caller.json("wafv2", "AWSWAF_20190729." + operation, body);
            }
        },
        IDENTITY {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                done(ses(owner).body("{\"EmailIdentity\":\"%s@example.com\"}".formatted(name)).when()
                        .post("/v2/email/identities"));
                return "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/" + name + "@example.com";
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "ses:SendEmail", arn));
                ses(owner).when().delete(path(arn) + "/policies/send");
                done(ses(owner).body("{\"Policy\":%s}".formatted(quoted(policy))).when()
                        .post(path(arn) + "/policies/send"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(ses(owner).when().get(path(arn) + "/policies")).path("Policies.send");
            }

            @Override
            Response use(Caller caller, String arn) {
                return ses(caller).body("""
                        {"FromEmailAddress":"%s","FromEmailAddressIdentityArn":"%s",
                         "Destination":{"ToAddresses":["to@example.com"]},
                         "Content":{"Simple":{"Subject":{"Data":"s"},"Body":{"Text":{"Data":"t"}}}}}"""
                        .formatted(AwsArnUtils.parse(arn).resourceId(), arn))
                        .when().post("/v2/email/outbound-emails");
            }

            @Override
            void delete(Caller owner, String arn) {
                done(ses(owner).when().delete(path(arn)));
            }

            private RequestSpecification ses(Caller caller) {
                return caller.signed("ses").contentType("application/json");
            }

            private String path(String arn) {
                return "/v2/email/identities/" + AwsArnUtils.parse(arn).resourceId();
            }
        },
        AGENT_RUNTIME {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":runtime/" + name;
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "bedrock-agentcore:GetResourcePolicy", arn));
                done(policies(owner).body("{\"policy\":%s}".formatted(quoted(policy))).when()
                        .put("/resourcepolicy/{arn}", arn));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(use(owner, arn)).path("policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return policies(caller).when().get("/resourcepolicy/{arn}", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(policies(owner).when().delete("/resourcepolicy/{arn}", arn));
            }

            private RequestSpecification policies(Caller caller) {
                return caller.signed("bedrock-agentcore").contentType("application/json");
            }
        },
        PARAMETER {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                done(ssm(owner, "PutParameter", "{'Name':'%s','Value':'v','Type':'String','Tier':'Advanced'}"
                        .formatted(name)));
                return "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter/" + name;
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "ssm:GetParameter", arn));
                JsonPath held = held(owner, arn);
                String id = held.getString("Policies[0].PolicyId");
                String current = id == null ? "" : ",'PolicyId':'%s','PolicyHash':'%s'"
                        .formatted(id, held.getString("Policies[0].PolicyHash"));
                done(ssm(owner, "PutResourcePolicy",
                        "{'ResourceArn':'%s','Policy':%s%s}".formatted(arn, quoted(policy), current)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return held(owner, arn).getString("Policies[0].Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return ssm(caller, "GetParameter", "{'Name':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(ssm(owner, "DeleteParameter", "{'Name':'%s'}".formatted(AwsArnUtils.parse(arn).resourceId())));
            }

            private JsonPath held(Caller owner, String arn) {
                return done(ssm(owner, "GetResourcePolicies", "{'ResourceArn':'%s'}".formatted(arn))).jsonPath();
            }

            private Response ssm(Caller caller, String operation, String body) {
                return caller.json("ssm", "AmazonSSM." + operation, body);
            }
        },
        REPORT_GROUP {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(codeBuild(owner, "CreateReportGroup",
                        "{'name':'%s','type':'TEST','exportConfig':{'exportConfigType':'NO_EXPORT'}}".formatted(name)))
                        .path("reportGroup.arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf("""
                        {"Effect":"Allow","Principal":{"AWS":"%s"},"Resource":"%s","Action":[
                         "codebuild:BatchGetReportGroups","codebuild:BatchGetReports",
                         "codebuild:ListReportsForReportGroup","codebuild:DescribeTestCases"]}"""
                        .formatted(principal, arn));
                done(codeBuild(owner, "PutResourcePolicy",
                        "{'resourceArn':'%s','policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(codeBuild(owner, "GetResourcePolicy", "{'resourceArn':'%s'}".formatted(arn)))
                        .path("policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return codeBuild(caller, "BatchGetReportGroups", "{'reportGroupArns':['%s']}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(codeBuild(owner, "DeleteReportGroup", "{'arn':'%s'}".formatted(arn)));
            }

            private Response codeBuild(Caller caller, String operation, String body) {
                return caller.json("codebuild", "CodeBuild_20161006." + operation, body);
            }
        },
        VECTOR_BUCKET {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(vectors(owner, "CreateVectorBucket", "{'vectorBucketName':'%s'}".formatted(name)))
                        .path("vectorBucketArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "s3vectors:GetVectorBucket", arn));
                done(vectors(owner, "PutVectorBucketPolicy",
                        "{'vectorBucketArn':'%s','policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(vectors(owner, "GetVectorBucketPolicy", named(arn))).path("policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return vectors(caller, "GetVectorBucket", named(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(vectors(owner, "DeleteVectorBucket", named(arn)));
            }

            private String named(String arn) {
                return "{'vectorBucketArn':'%s'}".formatted(arn);
            }

            private Response vectors(Caller caller, String operation, String body) {
                return caller.signed("s3vectors").contentType("application/json").body(body.replace('\'', '"'))
                        .when().post("/" + operation);
            }
        },
        HSM_BACKUP {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                String cluster = done(hsm(owner, "CreateCluster",
                        "{'HsmType':'hsm1.medium','SubnetIds':['subnet-abcdef01']}")).path("Cluster.ClusterId");
                cleanup.register(() -> done(hsm(owner, "DeleteCluster", "{'ClusterId':'%s'}".formatted(cluster))));
                return done(hsm(owner, "DescribeBackups", "{'Filters':{'clusterIds':['%s']}}".formatted(cluster)))
                        .path("Backups[0].BackupArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "cloudhsm:ListTags", arn));
                done(hsm(owner, "PutResourcePolicy",
                        "{'ResourceArn':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(hsm(owner, "GetResourcePolicy", "{'ResourceArn':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return hsm(caller, "ListTags", "{'ResourceId':'%s'}".formatted(AwsArnUtils.parse(arn).resourceId()));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(hsm(owner, "DeleteBackup", "{'BackupId':'%s'}".formatted(AwsArnUtils.parse(arn).resourceId())));
            }

            private Response hsm(Caller caller, String operation, String body) {
                return caller.json("cloudhsm", "BaldrApiService." + operation, body);
            }
        },
        PAYMENT_KEY {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(payment(owner, "CreateKey", """
                        {'Exportable':true,'KeyAttributes':{'KeyAlgorithm':'AES_256','KeyClass':'SYMMETRIC_KEY',
                         'KeyUsage':'TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY',
                         'KeyModesOfUse':{'Encrypt':true,'Decrypt':true}}}""")).path("Key.KeyArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "payment-cryptography:GetKey", arn));
                done(payment(owner, "PutResourcePolicy",
                        "{'ResourceArn':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(payment(owner, "GetResourcePolicy", "{'ResourceArn':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return payment(caller, "GetKey", named(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(payment(owner, "DeleteKey", named(arn)));
            }

            private String named(String arn) {
                return "{'KeyIdentifier':'%s'}".formatted(arn);
            }

            private Response payment(Caller caller, String operation, String body) {
                return caller.json("1.0", "payment-cryptography", "PaymentCryptographyControlPlane." + operation, body);
            }
        },
        SINK {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(oam(owner, "CreateSink", "{'Name':'%s'}".formatted(name))).path("Arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "oam:GetSink", arn));
                done(oam(owner, "PutSinkPolicy",
                        "{'SinkIdentifier':'%s','Policy':%s}".formatted(arn, quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(oam(owner, "GetSinkPolicy", "{'SinkIdentifier':'%s'}".formatted(arn))).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return oam(caller, "GetSink", named(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(oam(owner, "DeleteSink", named(arn)));
            }

            private String named(String arn) {
                return "{'Identifier':'%s'}".formatted(arn);
            }

            private Response oam(Caller caller, String operation, String body) {
                return caller.signed("oam").contentType("application/json").body(body.replace('\'', '"'))
                        .when().post("/" + operation);
            }
        },
        DATA_CATALOG {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return "arn:aws:glue:us-east-1:" + ACCOUNT + ":catalog";
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "glue:GetDatabases", "arn:aws:glue:us-east-1:" + ACCOUNT + ":*"));
                done(glue(owner, "PutResourcePolicy", "{'PolicyInJson':%s}".formatted(quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                String one = done(glue(owner, "GetResourcePolicy", "{}")).path("PolicyInJson");
                assertEquals(one, done(glue(owner, "GetResourcePolicies", "{}"))
                        .path("GetResourcePoliciesResponseList[0].PolicyInJson"));
                return one;
            }

            @Override
            Response use(Caller caller, String arn) {
                return glue(caller, "GetDatabases", "{}");
            }

            @Override
            void delete(Caller owner, String arn) {
                done(glue(owner, "DeleteResourcePolicy", "{}"));
            }

            private Response glue(Caller caller, String operation, String body) {
                return caller.json("glue", "AWSGlue." + operation, body);
            }
        },
        TABLE_BUCKET {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(tables(owner).body("{\"name\":\"%s\"}".formatted(name)).when().put("/buckets")).path("arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "s3tables:GetTableBucket", arn));
                done(tables(owner).body("{\"resourcePolicy\":%s}".formatted(quoted(policy))).when()
                        .put("/buckets/{arn}/policy", arn));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(tables(owner).when().get("/buckets/{arn}/policy", arn)).path("resourcePolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return tables(caller).when().get("/buckets/{arn}", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(tables(owner).when().delete("/buckets/{arn}", arn));
            }
        },
        /** The table {@code events} of the namespace {@code raw}. */
        BUCKET_TABLE {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                String bucket = TABLE_BUCKET.create(owner, name, cleanup);
                cleanup.register(() -> TABLE_BUCKET.delete(owner, bucket));
                done(tables(owner).body("{\"namespace\":[\"raw\"]}").when().put("/namespaces/{arn}", bucket));
                cleanup.register(() -> done(tables(owner).when().delete("/namespaces/{arn}/raw", bucket)));
                return done(tables(owner).body("{\"name\":\"events\",\"format\":\"ICEBERG\"}").when()
                        .put("/tables/{arn}/raw", bucket)).path("tableARN");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "s3tables:GetTable", arn));
                done(tables(owner).body("{\"resourcePolicy\":%s}".formatted(quoted(policy))).when()
                        .put("/tables/{arn}/raw/events/policy", bucket(arn)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(tables(owner).when().get("/tables/{arn}/raw/events/policy", bucket(arn)))
                        .path("resourcePolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return tables(caller).when().get("/get-table?tableArn={arn}", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(tables(owner).when().delete("/tables/{arn}/raw/events", bucket(arn)));
            }

            private String bucket(String arn) {
                return arn.substring(0, arn.indexOf("/table/"));
            }
        },
        MARKETPLACE_ENTITY {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                String changeSet = done(marketplace(owner).body("""
                        {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                         "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}]}""")
                        .when().post("/StartChangeSet")).path("ChangeSetId");
                return done(marketplace(owner).when()
                        .get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId={id}", changeSet))
                        .path("ChangeSet[0].EntityArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "aws-marketplace:DescribeEntity", arn));
                done(marketplace(owner).body("{\"ResourceArn\":\"%s\",\"Policy\":%s}".formatted(arn, quoted(policy)))
                        .when().post("/PutResourcePolicy"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(marketplace(owner).when().get("/GetResourcePolicy?resourceArn={arn}", arn))
                        .path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return marketplace(caller).when().get("/DescribeEntity?catalog=AWSMarketplace&entityId={id}",
                        AwsArnUtils.afterLastSlash(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(marketplace(owner).when().delete("/DeleteResourcePolicy?resourceArn={arn}", arn));
            }

            private RequestSpecification marketplace(Caller caller) {
                return caller.signed("aws-marketplace").contentType("application/json");
            }
        },
        KAFKA_CLUSTER {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(kafka(owner).body("{\"clusterName\":\"%s\",\"kafkaVersion\":\"3.6.0\"}".formatted(name))
                        .when().post("/v1/clusters")).path("clusterArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "kafka:DescribeCluster", arn));
                Response current = kafka(owner).when().get("/v1/clusters/{arn}/policy", arn);
                String version = current.statusCode() == 200
                        ? ",\"currentVersion\":\"%s\"".formatted(current.<String>path("currentVersion")) : "";
                done(kafka(owner).body("{\"policy\":%s%s}".formatted(quoted(policy), version)).when()
                        .put("/v1/clusters/{arn}/policy", arn));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(kafka(owner).when().get("/v1/clusters/{arn}/policy", arn)).path("policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return kafka(caller).when().get("/v1/clusters/{arn}", arn);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(kafka(owner).when().delete("/v1/clusters/{arn}", arn));
            }

            private RequestSpecification kafka(Caller caller) {
                return caller.signed("kafka").contentType("application/json");
            }
        },
        ORGANIZATION {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(organizations(owner, "CreateOrganization", "{'FeatureSet':'ALL'}"))
                        .path("Organization.Arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "organizations:DescribeAccount", "*"));
                done(organizations(owner, "PutResourcePolicy", "{'Content':%s}".formatted(quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(organizations(owner, "DescribeResourcePolicy", "{}")).path("ResourcePolicy.Content");
            }

            @Override
            Response use(Caller caller, String arn) {
                return organizations(caller, "DescribeAccount", "{'AccountId':'%s'}".formatted(ACCOUNT));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(organizations(owner, "DeleteOrganization", "{}"));
            }

            private Response organizations(Caller caller, String operation, String body) {
                return caller.json("organizations", "AWSOrganizationsV20161128." + operation, body);
            }
        },
        MODEL_PACKAGE_GROUP {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(sageMaker(owner, "CreateModelPackageGroup", named(name))).path("ModelPackageGroupArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "sagemaker:DescribeModelPackageGroup", arn));
                done(sageMaker(owner, "PutModelPackageGroupPolicy",
                        "{'ModelPackageGroupName':'%s','ResourcePolicy':%s}".formatted(name(arn), quoted(policy))));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(sageMaker(owner, "GetModelPackageGroupPolicy", named(name(arn)))).path("ResourcePolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return sageMaker(caller, "DescribeModelPackageGroup", named(name(arn)));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(sageMaker(owner, "DeleteModelPackageGroup", named(name(arn))));
            }

            private String name(String arn) {
                return AwsArnUtils.parse(arn).resourceId();
            }

            private String named(String name) {
                return "{'ModelPackageGroupName':'%s'}".formatted(name);
            }

            private Response sageMaker(Caller caller, String operation, String body) {
                return caller.json("sagemaker", "SageMaker." + operation, body);
            }
        },
        DSQL_CLUSTER {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(dsql(owner).body("{\"deletionProtectionEnabled\":false}").when().post("/cluster"))
                        .path("arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "dsql:GetCluster", arn));
                done(dsql(owner).body("{\"policy\":%s}".formatted(quoted(policy))).when()
                        .post(path(arn) + "/policy"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(dsql(owner).when().get(path(arn) + "/policy")).path("policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return dsql(caller).when().get(path(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(dsql(owner).when().delete(path(arn)));
            }

            private String path(String arn) {
                return "/cluster/" + AwsArnUtils.parse(arn).resourceId();
            }

            private RequestSpecification dsql(Caller caller) {
                return caller.signed("dsql").contentType("application/json");
            }
        },
        /**
         * Its records go to the stream {@code name} as the role {@code name-logs}. Its policy is one that Floci took
         * before it asked for the ID of an account there.
         */
        LOG_DESTINATION {
            @Override
            boolean takesARole() {
                return false;
            }

            @Override
            void prepare(Caller owner, String name, PartitionCleanup cleanup) {
                String stream = STREAM.create(owner, name, cleanup);
                cleanup.register(() -> STREAM.delete(owner, stream));
                EnforcementFixtures.createRole(cleanup, owner.port(), ACCOUNT, "/", name + "-logs",
                        EnforcementFixtures.serviceTrust("logs.amazonaws.com"),
                        EnforcementFixtures.policyOf(
                                EnforcementFixtures.statement("Allow", "kinesis:PutRecord", stream)));
            }

            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                prepare(owner, name, cleanup);
                return done(logs(owner, "PutDestination", """
                        {'destinationName':'%1$s','targetArn':'arn:aws:kinesis:us-east-1:%2$s:stream/%1$s',
                         'roleArn':'arn:aws:iam::%2$s:role/%1$s-logs'}""".formatted(name, ACCOUNT)))
                        .path("destination.arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "logs:ListTagsForResource", arn));
                CloudWatchLogsCrossAccountService destinations =
                        Arc.container().instance(CloudWatchLogsCrossAccountService.class).get();
                RequestScopes.runAs(ACCOUNT, () -> {
                    LogDestination held = destinations.resolveDestination(arn, "us-east-1");
                    destinations.putDestinationWithPolicy(held.getDestinationName(), held.getTargetArn(),
                            held.getRoleArn(), policy, null, "us-east-1");
                });
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(logs(owner, "DescribeDestinations",
                        "{'DestinationNamePrefix':'%s'}".formatted(name(arn)))).path("destinations[0].accessPolicy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return logs(caller, "ListTagsForResource", "{'resourceArn':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(logs(owner, "DeleteDestination", "{'destinationName':'%s'}".formatted(name(arn))));
            }

            private String name(String arn) {
                return arn.substring(arn.lastIndexOf(':') + 1);
            }

            private Response logs(Caller caller, String operation, String body) {
                return caller.json("logs", "Logs_20140328." + operation, body);
            }
        },
        CODE_DOMAIN {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(codeArtifact(owner).body("{}").when().post("/v1/domain?domain={name}", name))
                        .path("domain.arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "codeartifact:DescribeDomain", arn));
                done(codeArtifact(owner).body("{\"domain\":\"%s\",\"policyDocument\":%s}"
                        .formatted(name(arn), quoted(policy))).when().put("/v1/domain/permissions/policy"));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(codeArtifact(owner).when().get("/v1/domain/permissions/policy?domain={name}", name(arn)))
                        .path("policy.document");
            }

            @Override
            Response use(Caller caller, String arn) {
                return codeArtifact(caller).when().get("/v1/domain?domain={name}", name(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(codeArtifact(owner).when().delete("/v1/domain?domain={name}", name(arn)));
            }

            private String name(String arn) {
                return AwsArnUtils.parse(arn).resourceId();
            }
        },
        /** The repository {@code app} of the domain {@code name}. */
        CODE_REPOSITORY {
            @Override
            void prepare(Caller owner, String name, PartitionCleanup cleanup) {
                String domain = CODE_DOMAIN.create(owner, name, cleanup);
                cleanup.register(() -> CODE_DOMAIN.delete(owner, domain));
            }

            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                prepare(owner, name, cleanup);
                return done(codeArtifact(owner).body("{}").when()
                        .post("/v1/repository?domain={name}&repository=app", name)).path("repository.arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(
                        granting(principal, "codeartifact:DescribeRepository", arn));
                done(codeArtifact(owner).body("{\"policyDocument\":%s}".formatted(quoted(policy))).when()
                        .put("/v1/repository/permissions/policy?domain={name}&repository=app", domain(arn)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(codeArtifact(owner).when()
                        .get("/v1/repository/permissions/policy?domain={name}&repository=app", domain(arn)))
                        .path("policy.document");
            }

            @Override
            Response use(Caller caller, String arn) {
                return codeArtifact(caller).when()
                        .get("/v1/repository?domain={name}&repository=app", domain(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(codeArtifact(owner).when().delete("/v1/repository?domain={name}&repository=app", domain(arn)));
            }

            private String domain(String arn) {
                return arn.split("/")[1];
            }
        },
        BUS_V2 {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return member(events(owner, "CreateEventBus", Map.of("Name", name)), "EventBusArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "events:DescribeEventBus", arn));
                done(events(owner, "PutResourcePolicy", Map.of("ResourceArn", arn, "PolicyDocument", policy)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return member(events(owner, "GetResourcePolicy", Map.of("ResourceArn", arn)), "PolicyDocument");
            }

            @Override
            Response use(Caller caller, String arn) {
                return events(caller, "DescribeEventBus", Map.of("EventBusArn", arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(events(owner, "DeleteEventBus", Map.of("EventBusArn", arn)));
            }

            private String member(Response response, String name) {
                return JacksonConfig.cborMapper().readTree(done(response).asByteArray()).path(name).asString();
            }

            private Response events(Caller caller, String operation, Map<String, String> body) {
                return caller.signed("events").header("smithy-protocol", "rpc-v2-cbor")
                        .contentType("application/cbor").accept("application/cbor")
                        .body(JacksonConfig.cborMapper().writeValueAsBytes(body))
                        .when().post("/service/AWSEventsV2/operation/" + operation);
            }
        },
        BUS {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(events(owner, "CreateEventBus", "{'Name':'%s'}".formatted(name))).path("EventBusArn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String name = AwsArnUtils.afterLastSlash(arn);
                String policy = EnforcementFixtures.policyOf(granting(principal, "events:DescribeEventBus", arn));
                done(events(owner, "PutPermission",
                        "{'EventBusName':'%s','Policy':%s}".formatted(name, quoted(policy))));
                done(events(owner, "PutPermission", """
                        {'EventBusName':'%s','StatementId':'other','Principal':'111122223333',
                         'Action':'events:PutEvents'}""".formatted(name)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(use(owner, arn)).path("Policy");
            }

            @Override
            Response use(Caller caller, String arn) {
                return events(caller, "DescribeEventBus", "{'Name':'%s'}".formatted(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(events(owner, "DeleteEventBus", "{'Name':'%s'}".formatted(AwsArnUtils.afterLastSlash(arn))));
            }

            private Response events(Caller caller, String operation, String body) {
                return caller.json("events", "AWSEvents." + operation, body);
            }
        },
        APP_MONITOR {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                done(rum(owner).body("{\"Name\":\"%s\",\"Domain\":\"example.com\"}".formatted(name)).when()
                        .post("/appmonitor"));
                return madeArn(name, null);
            }

            @Override
            String madeArn(String name, String attribute) {
                return "arn:aws:rum:us-east-1:" + ACCOUNT + ":appmonitor/" + name;
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                String policy = EnforcementFixtures.policyOf(granting(principal, "rum:PutRumEvents", arn));
                done(rum(owner).body("{\"PolicyDocument\":%s}".formatted(quoted(policy))).when()
                        .put("/appmonitor/{name}/policy", name(arn)));
            }

            @Override
            String policy(Caller owner, String arn) {
                return done(rum(owner).when().get("/appmonitor/{name}/policy", name(arn))).path("PolicyDocument");
            }

            @Override
            Response use(Caller caller, String arn) {
                String id = done(rum(new Caller(caller.port(), ACCOUNT, null)).when()
                        .get("/appmonitor/{name}", name(arn))).path("AppMonitor.Id");
                return rum(caller).body("""
                        {"BatchId":"%1$s","AppMonitorDetails":{},"UserDetails":{},"RumEvents":[]}"""
                        .formatted(UUID.randomUUID())).when().post("/appmonitors/{id}/", id);
            }

            @Override
            void delete(Caller owner, String arn) {
                done(rum(owner).when().delete("/appmonitor/{name}", name(arn)));
            }

            private String name(String arn) {
                return AwsArnUtils.afterLastSlash(arn);
            }

            private RequestSpecification rum(Caller caller) {
                return caller.signed("rum").contentType("application/json");
            }
        },
        /** Each of its permissions names one principal; {@link #policy} writes the first as a policy's statement. */
        SIGNING_PROFILE {
            @Override
            String create(Caller owner, String name, PartitionCleanup cleanup) {
                return done(signer(owner).body("{\"platformId\":\"AWSLambda-SHA384-ECDSA\"}").when()
                        .put("/signing-profiles/{name}", name.replace('-', '_'))).path("arn");
            }

            @Override
            void grant(Caller owner, String arn, String principal) {
                done(signer(owner).body("""
                        {"action":"signer:GetSigningProfile","principal":"%s","statementId":"%s"}"""
                        .formatted(principal, EnforcementFixtures.uniqueName("to-"))).when()
                        .post("/signing-profiles/{name}/permissions", name(arn)));
            }

            @Override
            String policy(Caller owner, String arn) {
                String principal = done(signer(owner).when().get("/signing-profiles/{name}/permissions", name(arn)))
                        .path("permissions[0].principal");
                return EnforcementFixtures.policyOf(granting(principal, "signer:GetSigningProfile", null));
            }

            @Override
            Response use(Caller caller, String arn) {
                return signer(caller).when().get("/signing-profiles/{name}", name(arn));
            }

            @Override
            void delete(Caller owner, String arn) {
                done(signer(owner).when().delete("/signing-profiles/{name}", name(arn)));
            }

            private String name(String arn) {
                return AwsArnUtils.afterLastSlash(arn);
            }

            private RequestSpecification signer(Caller caller) {
                return caller.signed("signer").contentType("application/json");
            }
        };

        /** Makes what the resource {@code name} needs beside itself, where it needs something. */
        void prepare(Caller owner, String name, PartitionCleanup cleanup) {
        }

        /**
         * Creates the resource, with no policy of its own, and returns its ARN. {@code cleanup} takes what the resource
         * needs beside itself.
         */
        abstract String create(Caller owner, String name, PartitionCleanup cleanup);

        /** The ARN of the resource {@code name} a stack made, whose {@code attribute} is its ARN where it has one. */
        String madeArn(String name, String attribute) {
            return attribute;
        }

        /** Whether a request can give the resource a policy that names a role. */
        boolean takesARole() {
            return true;
        }

        /** Gives the resource a policy whose one statement allows {@code principal} the request {@link #use} makes. */
        abstract void grant(Caller owner, String arn, String principal);

        abstract String policy(Caller owner, String arn);

        abstract Response use(Caller caller, String arn);

        abstract void delete(Caller owner, String arn);

        private static RequestSpecification tables(Caller caller) {
            return caller.signed("s3tables").contentType("application/json");
        }

        private static RequestSpecification codeArtifact(Caller caller) {
            return caller.signed("codeartifact").contentType("application/json");
        }

        private static Response done(Response response) {
            assertEquals(2, response.statusCode() / 100, response.asString());
            return response;
        }

        /** The statement that grants {@code action}; {@code resource} is null where the policy takes none. */
        private static String granting(String principal, String action, String resource) {
            return """
                    {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s"%s}"""
                    .formatted(principal, action, resource == null ? "" : ",\"Resource\":\"" + resource + "\"");
        }

        /** A policy as a JSON text, for a body that {@link Caller#json} writes. */
        private static String quoted(String policy) {
            return JacksonConfig.jsonMapper().writeValueAsString(policy);
        }
    }

    @ParameterizedTest
    @EnumSource(Guarded.class)
    void aRoleMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore(Guarded guarded) {
        assertBoundToTheRoleOfBefore(guarded, ROLE, "");
    }

    @ParameterizedTest
    @EnumSource(Guarded.class)
    void aSessionOfARoleMadeAgainIsNotGrantedWhatThePolicyGrantedTheOneBefore(Guarded guarded) {
        assertBoundToTheRoleOfBefore(guarded, SESSION, ":sx");
    }

    private void assertBoundToTheRoleOfBefore(Guarded guarded, String principalForm, String session) {
        Caller owner = owner();
        String name = EnforcementFixtures.uniqueName("kept-");
        String principal = principalForm.formatted(name);
        String arn = guarded.create(owner, name, cleanup);
        cleanup.register(() -> guarded.delete(owner, arn));
        Caller before = roleSession(name);
        String id = roleId(name);
        guarded.grant(owner, arn, principal);
        Guarded.done(guarded.use(before, arn));
        assertEquals(principal, principal(guarded, owner, arn));

        EnforcementFixtures.removeRole(baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        assertEquals(id + session, principal(guarded, owner, arn));
        Caller again = roleSession(name);

        assertNotEquals(200, guarded.use(again, arn).statusCode());
        assertEquals(id + session, principal(guarded, owner, arn));
        guarded.grant(owner, arn, principal);
        Guarded.done(guarded.use(again, arn));
    }

    /**
     * The policy a stack's rollback puts back is the one that was shown, which names the role of before. The
     * {@code properties} take the resource's name, its ARN and its policy, as an object and as a text; the ARN is the
     * attribute {@code made} of a resource the stack itself makes, or made of it ({@link Guarded#madeArn}).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SECRET | SecretsManager::ResourcePolicy | "
                    + "'SecretId':'%2$s','ResourcePolicy':%3$s | secretsmanager:GetSecretValue |",
            "REPOSITORY | ECR::Repository | "
                    + "'RepositoryName':'%1$s','RepositoryPolicyText':%3$s | ecr:ListTagsForResource | Arn",
            "TABLE | DynamoDB::Table | 'TableName':'%1$s','BillingMode':'PAY_PER_REQUEST',"
                    + "'KeySchema':[{'AttributeName':'id','KeyType':'HASH'}],"
                    + "'AttributeDefinitions':[{'AttributeName':'id','AttributeType':'S'}],"
                    + "'ResourcePolicy':{'PolicyDocument':%3$s} | dynamodb:DescribeTable | Arn",
            "FILE_SYSTEM | EFS::FileSystem | "
                    + "'FileSystemPolicy':%3$s | elasticfilesystem:DescribeLifecycleConfiguration | Arn",
            "VAULT | Backup::BackupVault | "
                    + "'BackupVaultName':'%1$s','AccessPolicy':%3$s | backup:DescribeBackupVault | BackupVaultArn",
            "STREAM | Kinesis::ResourcePolicy | "
                    + "'ResourceArn':'%2$s','ResourcePolicy':%3$s | kinesis:DescribeStreamSummary |",
            "AGENT_RUNTIME | BedrockAgentCore::ResourcePolicy | "
                    + "'ResourceArn':'%2$s','Policy':%3$s | bedrock-agentcore:GetResourcePolicy |",
            "PARAMETER | SSM::ResourcePolicy | 'ResourceArn':'%2$s','Policy':%3$s | ssm:GetParameter |",
            "VECTOR_BUCKET | S3Vectors::VectorBucketPolicy | "
                    + "'VectorBucketArn':'%2$s','Policy':%3$s | s3vectors:GetVectorBucket |",
            "SINK | Oam::Sink | 'Name':'%1$s','Policy':%3$s | oam:GetSink | Arn",
            "TABLE_BUCKET | S3Tables::TableBucketPolicy | "
                    + "'TableBucketARN':'%2$s','ResourcePolicy':%3$s | s3tables:GetTableBucket |",
            "BUCKET_TABLE | S3Tables::TablePolicy | 'TableARN':'%2$s','ResourcePolicy':%3$s | s3tables:GetTable |",
            "KAFKA_CLUSTER | MSK::ClusterPolicy | 'ClusterArn':'%2$s','Policy':%3$s | kafka:DescribeCluster |",
            "ORGANIZATION | Organizations::ResourcePolicy | 'Content':%3$s | organizations:DescribeAccount |",
            "MODEL_PACKAGE_GROUP | SageMaker::ModelPackageGroup | "
                    + "'ModelPackageGroupName':'%1$s','ModelPackageGroupPolicy':%3$s"
                    + " | sagemaker:DescribeModelPackageGroup | ModelPackageGroupArn",
            "DSQL_CLUSTER | DSQL::Cluster | "
                    + "'DeletionProtectionEnabled':false,'PolicyDocument':%4$s | dsql:GetCluster | ResourceArn",
            "LOG_DESTINATION | Logs::Destination | 'DestinationName':'%1$s',"
                    + "'TargetArn':'arn:aws:kinesis:us-east-1:454545454545:stream/%1$s',"
                    + "'RoleArn':'arn:aws:iam::454545454545:role/%1$s-logs','DestinationPolicy':%4$s"
                    + " | logs:ListTagsForResource | Arn",
            "CODE_DOMAIN | CodeArtifact::Domain | "
                    + "'DomainName':'%1$s','PermissionsPolicyDocument':%3$s | codeartifact:DescribeDomain | Arn",
            "CODE_REPOSITORY | CodeArtifact::Repository | 'DomainName':'%1$s','RepositoryName':'app',"
                    + "'PermissionsPolicyDocument':%3$s | codeartifact:DescribeRepository | Arn",
            "APP_MONITOR | RUM::AppMonitor | 'Name':'%1$s','Domain':'example.com',"
                    + "'ResourcePolicy':{'PolicyDocument':%4$s} | rum:PutRumEvents | Id",
            "BUS | Events::EventBus | 'Name':'%1$s','Policy':%3$s | events:DescribeEventBus | Arn",
            "BUS_V2 | EventsV2::ResourcePolicy | "
                    + "'EventBusArn':'%2$s','PolicyDocument':%3$s | events:DescribeEventBus |"})
    void aStacksRollbackPutsBackAPolicyThatNamesTheRoleOfBefore(Guarded guarded, String type, String properties,
                                                                String action, String made) {
        Caller owner = owner();
        String name = EnforcementFixtures.uniqueName("kept-");
        String existing = made == null ? guarded.create(owner, name, cleanup) : null;
        if (existing != null) {
            cleanup.register(() -> guarded.delete(owner, existing));
        } else {
            guarded.prepare(owner, name, cleanup);
        }
        String resource = guarded == Guarded.REPOSITORY ? null : properties.contains("%2$s") ? existing : "*";
        String outputs = made == null ? ""
                : ",'Outputs':{'Arn':{'Value':{'Fn::GetAtt':['Held','%s']}}}".formatted(made);
        UnaryOperator<String> held = principal -> {
            String policy = EnforcementFixtures.policyOf(Guarded.granting(principal, action, resource));
            return "'Held':{'Type':'AWS::%s','Properties':{%s}}".formatted(type, properties).replace('\'', '"')
                    .formatted(name, existing, policy, Guarded.quoted(policy));
        };
        roleSession(name);
        String id = roleId(name);
        String authorization = auth(ACCOUNT, "cloudformation");
        String role = ROLE.formatted(name);
        CfnRequests.deploy("CreateStack", name, stack(held.apply(guarded.takesARole() ? role : "111122223333"),
                outputs), authorization, "CREATE_COMPLETE");
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), authorization, "DeleteStack",
                "StackName", name).statusCode(200));
        String arn = existing != null ? existing
                : guarded.madeArn(name, CfnRequests.output(CfnRequests.describe(name, authorization), "Arn"));
        if (!guarded.takesARole()) {
            guarded.grant(owner, arn, role);
        }
        EnforcementFixtures.removeRole(baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        Caller again = roleSession(name);

        CfnRequests.deploy("UpdateStack", name, stack(held.apply(ACCOUNT) + """
                ,"Fails":{"Type":"AWS::SecretsManager::Secret","DependsOn":"Held","Properties":{
                  "SecretString":"x","GenerateSecretString":{"PasswordLength":8}}}""", outputs), authorization,
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(id, principal(guarded, owner, arn));
        assertNotEquals(200, guarded.use(again, arn).statusCode());
    }

    private static String stack(String resources, String outputs) {
        return "{\"Resources\":{" + resources + "}" + outputs.replace('\'', '"') + "}";
    }

    private Caller owner() {
        return new Caller(baseUri.getPort(), ACCOUNT, null);
    }

    /** A session named {@code sx} of a new role {@code name}, whose own policy allows none of the requests. */
    private Caller roleSession(String name) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name,
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:GetCallerIdentity", "*")));
        Session session = EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, roleArn);
        return new Caller(baseUri.getPort(), session.accessKeyId(), session.sessionToken());
    }

    private String roleId(String name) {
        return EnforcementFixtures.roleId(baseUri.getPort(), auth(ACCOUNT, "iam"), name);
    }

    private static String principal(Guarded guarded, Caller owner, String arn) {
        return JsonPath.from(guarded.policy(owner, arn)).getString("Statement[0].Principal.AWS");
    }
}
