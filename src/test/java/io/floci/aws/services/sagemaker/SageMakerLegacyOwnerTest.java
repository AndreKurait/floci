package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointConfigResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** SageMaker resources saved before stores kept accounts apart. */
class SageMakerLegacyOwnerTest extends LegacyOwnerContract {

    private static final String ENDPOINTS = "sagemaker-endpoints.json";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("sagemaker-models.json", REGION + "::m", "sagemaker", "model/m",
                        SageMakerLegacyOwnerTest::model),
                Saved.byArn("sagemaker-endpoint-configs.json", REGION + "::c", "sagemaker", "endpoint-config/c",
                        SageMakerLegacyOwnerTest::endpointConfig),
                Saved.byArn(ENDPOINTS, REGION + "::e", "sagemaker", "endpoint/e", arn -> endpoint(arn, null)),
                Saved.byArn("sagemaker-training-jobs.json", REGION + "::t", "sagemaker", "training-job/t",
                        SageMakerLegacyOwnerTest::trainingJob),
                Saved.byArn("sagemaker-domains.json", REGION + "::d-1", "sagemaker", "domain/d-1",
                        SageMakerLegacyOwnerTest::domain),
                Saved.byArn("sagemaker-user-profiles.json", REGION + "::d-1::ana", "sagemaker", "user-profile/d-1/ana",
                        SageMakerLegacyOwnerTest::userProfile));
    }

    @Override
    protected void start(StorageFactory stores) {
        new SageMakerService(stores, regions, JacksonConfig.jsonMapper(), mock(SageMakerEndpointManager.class),
                mock(SageMakerTrainingRunner.class)).restorePersistedRuntime();
        new SageMakerDomainService(stores, regions, JacksonConfig.jsonMapper());
    }

    @Test
    void anEndpointWithoutAnArnGoesToTheAccountItWasMadeIn() {
        raw(ENDPOINTS).put(REGION + "::e", endpoint(null, OWNER));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::e"), raw(ENDPOINTS).keys());
    }

    private static ModelResource model(String arn) {
        ModelResource model = new ModelResource();
        model.modelArn = arn;
        return model;
    }

    private static EndpointConfigResource endpointConfig(String arn) {
        EndpointConfigResource config = new EndpointConfigResource();
        config.endpointConfigArn = arn;
        return config;
    }

    private static EndpointResource endpoint(String arn, String accountId) {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "e";
        endpoint.endpointArn = arn;
        endpoint.region = REGION;
        endpoint.accountId = accountId;
        endpoint.endpointStatus = "InService";
        return endpoint;
    }

    private static TrainingJobResource trainingJob(String arn) {
        TrainingJobResource job = new TrainingJobResource();
        job.trainingJobArn = arn;
        return job;
    }

    private static DomainResource domain(String arn) {
        DomainResource domain = new DomainResource();
        domain.domainArn = arn;
        return domain;
    }

    private static UserProfileResource userProfile(String arn) {
        UserProfileResource profile = new UserProfileResource();
        profile.userProfileArn = arn;
        return profile;
    }
}
