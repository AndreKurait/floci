package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iot.model.IotAuthorizer;
import io.floci.aws.services.iot.model.IotCertificate;
import io.floci.aws.services.iot.model.IotCommand;
import io.floci.aws.services.iot.model.IotCommandExecution;
import io.floci.aws.services.iot.model.IotDomainConfiguration;
import io.floci.aws.services.iot.model.IotJob;
import io.floci.aws.services.iot.model.IotJobExecution;
import io.floci.aws.services.iot.model.IotJobTemplate;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.aws.services.iot.model.IotPackageVersion;
import io.floci.aws.services.iot.model.IotPolicy;
import io.floci.aws.services.iot.model.IotShadow;
import io.floci.aws.services.iot.model.IotThingGroup;
import io.floci.aws.services.iot.model.IotThingType;
import io.floci.aws.services.iot.model.IotTopicRule;
import io.floci.aws.services.iot.model.Thing;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.LegacyOwnerContract;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * IoT records saved before stores kept accounts apart sit under bare keys. A record goes to the account its ARN names
 * (a job execution, the thing it runs on). What carries no ARN follows the record it belongs to: a thing's principals
 * and shadows, a policy's attachments, a thing group's members. A record whose ARN names no usable account is the
 * default account's.
 */
class IotLegacyOwnerTest extends LegacyOwnerContract {

    private static final String NAME = "legacy";
    private static final String OTHER_REGION = "us-west-2";
    private static final String THINGS = "iot-things.json";
    private static final String SHADOWS = "iot-shadows.json";

    private IotService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(THINGS, "thing:" + REGION + ":" + NAME, "iot", "thing/" + NAME,
                        reference -> thing(NAME, reference)),
                Saved.byArn("iot-certificates.json", "cert:" + REGION + ":" + NAME, "iot", "cert/" + NAME,
                        reference -> {
                            IotCertificate certificate = new IotCertificate();
                            certificate.setCertificateArn(reference);
                            return certificate;
                        }),
                Saved.byArn("iot-policies.json", "policy:" + REGION + ":" + NAME, "iot", "policy/" + NAME,
                        reference -> {
                            IotPolicy policy = new IotPolicy();
                            policy.setPolicyArn(reference);
                            return policy;
                        }),
                Saved.byArn("iot-topic-rules.json", "topic-rule:" + REGION + ":" + NAME, "iot", "rule/" + NAME,
                        reference -> {
                            IotTopicRule rule = new IotTopicRule();
                            rule.setRuleArn(reference);
                            return rule;
                        }),
                Saved.byArn("iot-jobs.json", "job:" + REGION + ":" + NAME, "iot", "job/" + NAME, reference -> {
                    IotJob job = new IotJob();
                    job.setJobArn(reference);
                    return job;
                }),
                Saved.byArn("iot-job-executions.json", "job-execution:" + REGION + ":" + NAME + ":" + NAME, "iot",
                        "thing/" + NAME, reference -> {
                            IotJobExecution execution = new IotJobExecution();
                            execution.setThingArn(reference);
                            return execution;
                        }),
                Saved.byArn("iot-thing-types.json", "thing-type:" + REGION + ":" + NAME, "iot", "thingtype/" + NAME,
                        reference -> {
                            IotThingType type = new IotThingType();
                            type.setThingTypeArn(reference);
                            return type;
                        }),
                Saved.byArn("iot-thing-groups.json", "thing-group:" + REGION + ":" + NAME, "iot",
                        "thinggroup/" + NAME, reference -> {
                            IotThingGroup group = new IotThingGroup();
                            group.setThingGroupArn(reference);
                            return group;
                        }),
                Saved.byArn("iot-authorizers.json", "authorizer:" + REGION + ":" + NAME, "iot", "authorizer/" + NAME,
                        reference -> {
                            IotAuthorizer authorizer = new IotAuthorizer();
                            authorizer.setAuthorizerArn(reference);
                            return authorizer;
                        }),
                Saved.byArn("iot-commands.json", "command:" + REGION + ":" + NAME, "iot", "command/" + NAME,
                        reference -> {
                            IotCommand command = new IotCommand();
                            command.setCommandArn(reference);
                            return command;
                        }),
                Saved.byArn("iot-command-executions.json", "command-execution:" + REGION + ":" + NAME, "iot",
                        "command/" + NAME,
                        reference -> new IotCommandExecution(NAME, reference, null, null, null, 0L, null, null, null)),
                Saved.byArn("iot-domain-configurations.json", "domain-configuration:" + REGION + ":" + NAME, "iot",
                        "domainconfiguration/" + NAME, reference -> {
                            IotDomainConfiguration configuration = new IotDomainConfiguration();
                            configuration.setDomainConfigurationArn(reference);
                            return configuration;
                        }),
                Saved.byArn("iot-job-templates.json", "job-template:" + REGION + ":" + NAME, "iot",
                        "jobtemplate/" + NAME,
                        reference -> new IotJobTemplate(NAME, reference, null, null, null, null, null)),
                Saved.byArn("iot-packages.json", "package:" + REGION + ":" + NAME, "iot", "package/" + NAME,
                        reference -> new IotPackage(NAME, reference, null, null, null, null, null)),
                Saved.byArn("iot-package-versions.json", "package-version:" + REGION + ":" + NAME + "/1", "iot",
                        "package/" + NAME + "/version/1",
                        reference -> new IotPackageVersion(NAME, "1", reference, null, null, null, null, null, null,
                                null, null)));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(
                new Follower("iot-thing-principals.json", "thing-principal:" + REGION + ":" + NAME,
                        new HashSet<>(Set.of("principal"))),
                new Follower("iot-policy-attachments.json", "policy-attachment:" + REGION + ":" + NAME,
                        new HashSet<>(Set.of("principal"))),
                new Follower("iot-thing-group-memberships.json", "thing-group-membership:" + REGION + ":" + NAME,
                        new HashSet<>(Set.of(NAME))));
    }

    /**
     * The shadows follow their thing by a record of their own (see the tests below), and the rest name no account: the
     * retained messages, and each Region's package, indexing and logging settings.
     */
    @Override
    protected Set<String> ownerless() {
        return Set.of(SHADOWS, "iot-retained-messages.json", "iot-package-configuration.json",
                "iot-indexing-configuration.json", "iot-v2-logging-options.json");
    }

    @Override
    protected void start(StorageFactory stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.defaultRegion()).thenReturn(REGION);
        IotMqttBrokerService broker = mock(IotMqttBrokerService.class);
        service = new IotService(stores, config, regions, JacksonConfig.jsonMapper(), new IotPublishEventRecorder(),
                broker, mock(SqsService.class), mock(SnsService.class), mock(S3Service.class),
                mock(KinesisService.class), mock(DynamoDbFacade.class), mock(LambdaService.class),
                mock(FirehoseService.class), mock(CloudWatchLogsService.class), null,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), () -> null, AllowingAuthorizers::allowQueueKeys,
                () -> mock(SnsKeyAuthorizer.class), AllowingAuthorizers::allowStreamKeys);
        new IotAuthorizerService(stores, regions);
        new IotCommandService(stores, regions);
        new IotDomainConfigurationService(stores, regions, config, mock(TlsCertificateManager.class));
        new IotJobTemplateService(stores, service, regions);
        new IotPackageService(stores, regions);
        new IotFleetIndexingService(stores, service, broker);
        new IotLoggingService(stores);
    }

    @Test
    void aShadowGoesToTheAccountOfItsThingAndNoOtherAccountFindsIt() {
        raw(THINGS).put("thing:" + REGION + ":" + NAME, thing(NAME, arn(REGION, OWNER, "thing/" + NAME)));
        raw(SHADOWS).put(shadowKey(REGION, NAME, ""), shadow(NAME, null));
        raw(SHADOWS).put(shadowKey(REGION, NAME, "named"), shadow(NAME, "named"));

        start();

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + shadowKey(REGION, NAME, ""),
                        OWNER + "/" + shadowKey(REGION, NAME, "named")), raw(SHADOWS).keys()),
                () -> as(OWNER, () -> {
                    service.getThingShadow(NAME, null, REGION);
                    service.getThingShadow(NAME, "named", REGION);
                }),
                () -> as(OTHER, () -> assertThrows(AwsException.class,
                        () -> service.getThingShadow(NAME, "named", REGION))),
                () -> as(DEFAULT_ACCOUNT, () -> assertThrows(AwsException.class,
                        () -> service.getThingShadow(NAME, "named", REGION))));
    }

    @Test
    void aShadowOfAThingNamingNoUsableAccountOrOfNoThingSavedIsTheDefaultAccounts() {
        raw(THINGS).put("thing:" + REGION + ":" + NAME, thing(NAME, "not-an-arn"));
        raw(THINGS).put("thing:" + REGION + ":twelve", thing("twelve", arn(REGION, "12345", "thing/twelve")));
        raw(SHADOWS).put(shadowKey(REGION, NAME, "named"), shadow(NAME, "named"));
        raw(SHADOWS).put(shadowKey(REGION, "twelve", "named"), shadow("twelve", "named"));
        raw(SHADOWS).put(shadowKey(REGION, "orphan", "named"), shadow("orphan", "named"));

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + shadowKey(REGION, NAME, "named"),
                DEFAULT_ACCOUNT + "/" + shadowKey(REGION, "twelve", "named"),
                DEFAULT_ACCOUNT + "/" + shadowKey(REGION, "orphan", "named")), raw(SHADOWS).keys());
    }

    @Test
    void shadowsOfThingsOfOneNameInTwoRegionsGoWithTheThingOfTheirOwnRegion() {
        raw(THINGS).put("thing:" + REGION + ":" + NAME, thing(NAME, arn(REGION, OWNER, "thing/" + NAME)));
        raw(THINGS).put("thing:" + OTHER_REGION + ":" + NAME,
                thing(NAME, arn(OTHER_REGION, OTHER, "thing/" + NAME)));
        raw(SHADOWS).put(shadowKey(REGION, NAME, "named"), shadow(NAME, "named"));
        raw(SHADOWS).put(shadowKey(OTHER_REGION, NAME, "named"), shadow(NAME, "named"));

        start();

        assertEquals(Set.of(OWNER + "/" + shadowKey(REGION, NAME, "named"),
                OTHER + "/" + shadowKey(OTHER_REGION, NAME, "named")), raw(SHADOWS).keys());
    }

    @Test
    void aShadowOfAThingNamedWithColonsFollowsTheThingItsValueNames() {
        raw(THINGS).put("thing:" + REGION + ":site:1", thing("site:1", arn(REGION, OWNER, "thing/site:1")));
        raw(THINGS).put("thing:" + REGION + ":site", thing("site", arn(REGION, OTHER, "thing/site")));
        raw(SHADOWS).put(shadowKey(REGION, "site:1", "named"), shadow("site:1", "named"));
        raw(SHADOWS).put(shadowKey(REGION, "site", "2:named"), shadow("site", "2:named"));

        start();

        assertEquals(Set.of(OWNER + "/" + shadowKey(REGION, "site:1", "named"),
                OTHER + "/" + shadowKey(REGION, "site", "2:named")), raw(SHADOWS).keys());
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheShadowItsOwnStaysAndTheOldOneIsDroppedWithOneWarning() {
        raw(THINGS).put("thing:" + REGION + ":" + NAME, thing(NAME, arn(REGION, OWNER, "thing/" + NAME)));
        String key = shadowKey(REGION, NAME, "named");
        IotShadow own = shadow(NAME, "named");
        raw(SHADOWS).put(key, shadow(NAME, "named"));
        raw(SHADOWS).put(OWNER + "/" + key, own);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + key), raw(SHADOWS).keys()),
                () -> assertSame(own, raw(SHADOWS).get(OWNER + "/" + key).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void aShadowBroughtInAfterTheStartIsNotGivenToAnotherAccountThatAsksForItFirst() {
        raw(SHADOWS);
        start();
        raw(THINGS).put("thing:" + REGION + ":" + NAME, thing(NAME, arn(REGION, OWNER, "thing/" + NAME)));
        raw(SHADOWS).put(shadowKey(REGION, NAME, "named"), shadow(NAME, "named"));

        as(OTHER, () -> assertThrows(AwsException.class, () -> service.getThingShadow(NAME, "named", REGION)));

        assertEquals(Set.of(shadowKey(REGION, NAME, "named")), raw(SHADOWS).keys());
    }

    @Test
    void theOwnerOfALegacyThingFindsItAfterARestartAndNoOtherAccountDoes() {
        saveFor(OWNER);
        start();
        start();

        as(OWNER, () -> assertEquals(arn(REGION, OWNER, "thing/" + NAME),
                service.describeThing(NAME, REGION).getThingArn()));
        as(OTHER, () -> assertAll(
                () -> assertThrows(AwsException.class, () -> service.describeThing(NAME, REGION)),
                () -> assertThrows(AwsException.class, () -> service.getPolicy(NAME, REGION))));
    }

    private static String arn(String region, String account, String resource) {
        return "arn:aws:iot:" + region + ":" + account + ":" + resource;
    }

    private static String shadowKey(String region, String thing, String shadowName) {
        return "shadow:" + region + ":" + thing + ":" + shadowName;
    }

    private static Thing thing(String name, String arn) {
        Thing thing = new Thing();
        thing.setThingName(name);
        thing.setThingArn(arn);
        return thing;
    }

    private static IotShadow shadow(String thingName, String shadowName) {
        IotShadow shadow = new IotShadow();
        shadow.setThingName(thingName);
        shadow.setShadowName(shadowName);
        shadow.setDocument("{}");
        return shadow;
    }
}
