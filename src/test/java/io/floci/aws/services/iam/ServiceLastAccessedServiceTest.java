package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.model.ServiceLastAccessedJob;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServiceLastAccessedServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<ServiceLastAccessedJob> jobs =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final ServiceLastAccessedService service = new ServiceLastAccessedService(jobs);

    /** A job Floci stored before it kept who generated one names nobody, and stays so when it is written again. */
    @Test
    void aStoredJobThatNamesNobodyIsReadByItsAccount() {
        String stored = """
                {"jobId":"00000000-0000-0000-0000-000000000001","arn":"arn:aws:iam::111122223333:user/ann",
                 "granularity":"SERVICE_LEVEL","jobCreationDate":"2026-12-01T00:00:00Z",
                 "jobCompletionDate":"2026-12-01T00:00:00Z","serviceNamespaces":["sqs"],"entities":[]}""";
        ServiceLastAccessedJob job = MAPPER.readValue(stored, ServiceLastAccessedJob.class);
        jobs.putForAccount(ACCOUNT, job.getJobId(), job);

        assertEquals(List.of("sqs"), service.get(ACCOUNT, job.getJobId(), "AIDAEXAMPLE").getServiceNamespaces());
        assertEquals(List.of("sqs"), service.get(ACCOUNT, job.getJobId(), ACCOUNT).getServiceNamespaces());
        assertThrows(AwsException.class, () -> service.get("444455556666", job.getJobId(), ACCOUNT));
        assertFalse(MAPPER.writeValueAsString(job).contains("generatedBy"));
    }

    @Test
    void aJobKeepsWhoGeneratedIt() {
        String id = service.generate(ACCOUNT, "AIDAEXAMPLE", "arn:aws:iam::111122223333:user/ann", null,
                List.of("sqs"), List.of()).getJobId();
        ServiceLastAccessedJob read = MAPPER.readValue(MAPPER.writeValueAsString(
                service.get(ACCOUNT, id, "AIDAEXAMPLE")), ServiceLastAccessedJob.class);

        assertEquals("AIDAEXAMPLE", read.getGeneratedBy());
        AwsException refused = assertThrows(AwsException.class, () -> service.get(ACCOUNT, id, ACCOUNT));
        assertEquals("NoSuchEntity", refused.getErrorCode());
        assertEquals(404, refused.getHttpStatus());
        assertEquals("Job " + id + " does not exist.", refused.getMessage());
    }
}
