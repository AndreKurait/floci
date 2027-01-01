package io.floci.aws.core.common;

import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The roles a resource's handler passes, read among its properties, with the service each goes to. */
class PassedRolePropertiesTest {

    private static final String ROLES = "arn:aws:iam::111122223333:role/";

    /**
     * A role by name, inside a document, or held by what a property names: {@code expected} gives each role's name and
     * the service it goes to, none where AWS names none, the profiles and task definitions being those
     * {@link PassedRolesTest#LOOKUPS} holds.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "AWS::Glue::Crawler | CREATE | `{'Role':'crawl'}` | crawl>glue",
            "AWS::Glue::Crawler | UPDATE | `{'Role':'crawl'}` | crawl>glue",
            "AWS::Glue::Table | CREATE | `{'TableInput':{'ViewDefinition':{'Definer':'<role>view'}}}` | view>glue",
            "AWS::Glue::Connection | CREATE | `{'ConnectionInput':{'ConnectionProperties':{'ROLE_ARN':'<role>c'}}}` "
                    + "| c>glue",
            "AWS::Cognito::UserPool | UPDATE | `{'SmsConfiguration':{'SnsCallerArn':'<role>sms'}}` | sms>",
            "AWS::RDS::DBInstance | CREATE | `{'DomainIAMRoleName':'directory'}` | directory>rds",
            "AWS::SSM::ServiceSetting | CREATE | `{'SettingValue':'managed','SettingId':"
                    + "'/ssm/managed-instance/default-ec2-instance-management-role'}` | managed>ssm",
            "AWS::SSM::Document | CREATE | `{'DocumentType':'Automation','Content':{'assumeRole':'<role>run'}}` "
                    + "| run>ssm",
            "AWS::SSM::Document | CREATE | `{'DocumentType':'Automation','DocumentFormat':'YAML',"
                    + "'Content':'assumeRole: <role>run'}` | run>ssm",
            "AWS::Logs::AccountPolicy | UPDATE | `{'PolicyType':'SUBSCRIPTION_FILTER_POLICY',"
                    + "'PolicyDocument':'{\\\"RoleArn\\\":\\\"<role>filter\\\"}'}` | filter>logs",
            "AWS::ECS::Service | CREATE | `{'TaskDefinition':'web:3'}` | web-task>ecs-tasks web-execution>ecs-tasks",
            "AWS::ECS::TaskSet | CREATE | `{'TaskDefinition':'web:3'}` | web-task>ecs-tasks web-execution>ecs-tasks",
            "AWS::AutoScaling::AutoScalingGroup | CREATE | `{'LaunchTemplate':{'LaunchTemplateId':'lt-web'}}` "
                    + "| web-instance>ec2",
            "AWS::EC2::LaunchTemplate | CREATE | `{'LaunchTemplateData':{'IamInstanceProfile':"
                    + "{'Name':'web-profile'}}}` | web-instance>ec2",
            "AWS::CloudFormation::StackSet | CREATE | `{'PermissionModel':'SELF_MANAGED','Capabilities':['A'],"
                    + "'OperationPreferences':{}}` | AWSCloudFormationStackSetAdministrationRole>cloudformation",
            "AWS::EC2::Instance | CREATE | `{'IamInstanceProfile':'web-profile'}` | web-instance>ec2",
            "AWS::IAM::InstanceProfile | CREATE | `{'Roles':['app-role']}` | app/app-role>ec2",
            "AWS::Glue::Job | UPDATE | `{'Role':'job'}` | job>glue",
            "AWS::RDS::OptionGroup | UPDATE | `{'OptionConfigurations':[{'OptionName':'SQLSERVER_AUDIT',"
                    + "'OptionSettings':[{'Name':'S3_BUCKET_ARN','Value':'<role>no'},"
                    + "{'Name':'IAM_ROLE_ARN','Value':'<role>audit'}]}]}` | audit>rds",
            "AWS::ApiGateway::Method | CREATE | `{'Integration':{'Credentials':'<role>invoke'}}` | invoke>apigateway",
            "AWS::ApiGateway::RestApi | CREATE | `{'Body':{'openapi':'3.0.1','paths':{'/':{'get':{"
                    + "'x-amazon-apigateway-integration':{'credentials':'<role>invoke'}}}}}}` | invoke>apigateway",
            "AWS::RDS::DBInstance | CREATE | `{'DomainIAMRoleName':'directory','domainIAMRoleName':'other'}` "
                    + "| directory>rds other>rds",
            "AWS::ApiGateway::Method | CREATE | `{'Integration':{'Credentials':'<role>invoke',"
                    + "'credentials':'<role>other'}}` | invoke>apigateway other>apigateway",
            "AWS::ApiGateway::Method | CREATE | `{'Integration':{'credentials':'<role>other',"
                    + "'Credentials':'<role>invoke'}}` | other>apigateway invoke>apigateway",
            "AWS::Cognito::UserPool | CREATE | `{'SmsConfiguration':{'SnsCallerArn':'<role>sms'},"
                    + "'smsConfiguration':{'SnsCallerArn':'<role>b','snsCallerArn':'<role>c'}}` | sms> b> c>",
            "AWS::Logs::AccountPolicy | CREATE | `{'PolicyType':'DATA_PROTECTION_POLICY',"
                    + "'policyType':'SUBSCRIPTION_FILTER_POLICY',"
                    + "'PolicyDocument':'{\\\"RoleArn\\\":\\\"<role>filter\\\"}'}` "
                    + "| filter>logs",
            "AWS::ApiGatewayV2::Api | CREATE | `{'Body':{'openapi':'3.0.1','paths':{'/':{'get':{"
                    + "'x-amazon-apigateway-integration':{'credentials':'<role>invoke'}}}}}}` | invoke>apigateway",
            "AWS::EC2::Instance | CREATE | `{'IamInstanceProfile':'web-profile','iamInstanceProfile':'none'}` "
                    + "| web-instance>ec2",
            "AWS::AutoScaling::AutoScalingGroup | UPDATE | `{'LaunchTemplate':{'LaunchTemplateId':'lt-web'},"
                    + "'LifecycleHookSpecificationList':[{'LifecycleHookName':'h','RoleARN':'<role>web-instance'}]}` "
                    + "| web-instance>ec2 web-instance>autoscaling",
            "AWS::Scheduler::Schedule | CREATE | `{'Target':{'ROLEARN':'<role>a'}}` | a>scheduler",
            "AWS::Scheduler::Schedule | CREATE | `{'TARGET':{'RoleArn':'<role>a','ROLEARN':'<role>b'},"
                    + "'Target':{'roleARN':'<role>c'}}` | a>scheduler b>scheduler c>scheduler",
            "AWS::Logs::AccountPolicy | CREATE | `{'PolicyType':'A','policyType':'B','POLICYTYPE':"
                    + "'SUBSCRIPTION_FILTER_POLICY','PolicyDocument':'{\\\"RoleArn\\\":\\\"<role>filter\\\"}'}` "
                    + "| filter>logs",
            "AWS::AutoScaling::AutoScalingGroup | CREATE | `{'LaunchTemplate':{'LaunchTemplateName':'arn-template',"
                    + "'launchTemplateName':'none','version':'1','Version':'2'}}` | arn-instance>ec2",
            "AWS::AutoScaling::AutoScalingGroup | CREATE | `{'LaunchTemplate':{'launchTemplateId':'none',"
                    + "'LaunchTemplateName':'arn-template','Version':'2'}}` | arn-instance>ec2",
            "AWS::AutoScaling::AutoScalingGroup | CREATE | `{'LaunchTemplate':{'LaunchTemplateName':'none',"
                    + "'launchTemplateName':'arn-template','Version':'2','VERSION':'1'}}` | arn-instance>ec2",
            "AWS::Glue::Job | CREATE | `{'Role':'job','Tags':{'Role':'etl'}}` | job>glue",
            "AWS::Glue::Job | UPDATE | `{'Role':'job','Tags':{'Role':'etl'},'DefaultArguments':{'Role':'etl'}}` "
                    + "| job>glue",
            "AWS::Glue::Crawler | CREATE | `{'Role':'crawl','Tags':{'Role':'etl','role':'etl'}}` | crawl>glue",
            "AWS::Batch::ComputeEnvironment | CREATE | `{'ServiceRole':'<role>b','Tags':{'ServiceRole':'web'}}` "
                    + "| b>batch"})
    void aRoleIsReadWhereTheHandlersCallNamesIt(String type, Handler handler, String properties, String expected) {
        assertEquals(expected, roles(type, handler, properties));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "AWS::Glue::Crawler | DELETE | `{'Role':'crawl'}`",
            "AWS::Glue::Crawler | CREATE | `{'Name':'c'}`",
            "AWS::SQS::Queue | CREATE | `{'QueueName':'<role>q'}`",
            "AWS::SSM::Document | CREATE | `{'DocumentType':'Command','Content':{'assumeRole':'<role>run'}}`",
            "AWS::Logs::AccountPolicy | CREATE | `{'PolicyType':'DATA_PROTECTION_POLICY',"
                    + "'PolicyDocument':'{\\\"RoleArn\\\":\\\"<role>filter\\\"}'}`",
            "AWS::EC2::Instance | CREATE | `{'IamInstanceProfile':'none','Tags':[{'Key':'k','Name':'web-profile'}]}`",
            "AWS::ApiGateway::RestApi | CREATE | `{'Name':'a','Tags':[{'Key':'k','Value':'<role>t'}]}`"})
    void nothingElseIsTakenForARole(String type, Handler handler, String properties) {
        assertEquals("", roles(type, handler, properties));
    }

    /** Only the place a role was read at is left out: the same ARN stays where no call's request is read. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "AWS::Glue::Crawler | CREATE | `{'Role':'<role>a','Other':{'ExtraRole':'<role>a'},'Name':'c'}` "
                    + "| `{'Other':{'ExtraRole':'<role>a'},'Name':'c'}`",
            "AWS::ApiGateway::Method | CREATE | `{'Integration':{'Credentials':'<role>a','Uri':'<role>a'}}` "
                    + "| `{'Integration':{'Uri':'<role>a'}}`",
            "AWS::SSM::Document | CREATE | `{'DocumentType':'Automation','Content':{'assumeRole':'<role>a'}}` "
                    + "| `{'DocumentType':'Automation','Content':{}}`",
            "AWS::RedshiftServerless::Namespace | CREATE | `{'IamRoles':['<role>a','<role>b'],'NamespaceName':'n'}` "
                    + "| `{'IamRoles':[null,null],'NamespaceName':'n'}`"})
    void onlyThePlacesReadAreLeftOut(String type, Handler handler, String properties, String unread) {
        assertEquals(json(unread), read(type, handler, properties).unread());
    }

    /** Structures one inside another under a name the request is read beside are read in one pass. */
    @Test
    void aNameInsideItselfIsReadOnce() {
        String nested = "{'Parameters':".repeat(400) + "'end'" + "}".repeat(400);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertEquals("",
                roles("AWS::Config::RemediationConfiguration", Handler.CREATE, nested)));
    }

    /** The roles, as {@code name>service} one after another, a resource of {@code type} passes. */
    private static String roles(String type, Handler handler, String properties) {
        return read(type, handler, properties).roles().stream()
                .map(role -> role.roleArn().substring(ROLES.length()) + ">"
                        + Objects.toString(role.passedToService(), "").replace(".amazonaws.com", ""))
                .collect(Collectors.joining(" "));
    }

    private static PassedRoleProperties.Read read(String type, Handler handler, String properties) {
        return PassedRoleProperties.of(CfnHandlerPermissions.of(type, handler).orElse(List.of()), json(properties),
                PassedRolesTest.LOOKUPS);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text.replace('\'', '"').replace("<role>", ROLES));
    }
}
