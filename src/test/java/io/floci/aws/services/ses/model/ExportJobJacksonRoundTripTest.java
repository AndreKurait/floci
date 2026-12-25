package io.floci.aws.services.ses.model;

import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An export job survives the persistent storage modes. */
class ExportJobJacksonRoundTripTest {

    /** Same configuration {@code PersistentStorage}, {@code HybridStorage} and {@code WalStorage} use. */
    private final ObjectMapper mapper = StorageJson.mapper();

    @Test
    void aStoredJobIsReadBack() {
        ExportJob job = new ExportJob();
        job.setJobId("job-1");
        job.setJobStatus(ExportJob.STATUS_COMPLETED);
        job.setObjectKey("exports/job-1.csv");
        job.setCompletedTimestamp(Instant.parse("2026-09-23T00:00:00Z"));

        ExportJob reloaded = mapper.readValue(mapper.writeValueAsString(job), ExportJob.class);

        assertEquals("job-1", reloaded.getJobId());
        assertEquals(ExportJob.STATUS_COMPLETED, reloaded.getJobStatus());
        assertEquals("exports/job-1.csv", reloaded.getObjectKey());
        assertEquals(Instant.parse("2026-09-23T00:00:00Z"), reloaded.getCompletedTimestamp());
    }

    @Test
    void aJobStoredWithTheDerivedTerminalFlagIsReadBack() {
        ExportJob reloaded = mapper.readValue(
                "{\"JobId\":\"job-1\",\"JobStatus\":\"FAILED\",\"terminal\":true}", ExportJob.class);

        assertEquals("job-1", reloaded.getJobId());
        assertTrue(reloaded.isTerminal());
    }
}
