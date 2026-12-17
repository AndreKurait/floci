package io.floci.aws.services.iam.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A policy's default document is read as the default id and then the versions. A write publishes the versions before
 * the id and undoes them id first, so a read that took an id the versions do not hold has been overtaken by a write,
 * and must read again rather than answer that the policy has no document: that drops the policy, and any Deny or
 * permissions boundary in it, from what IAM evaluates.
 */
class IamPolicyDefaultVersionReadTest {
    private static final String OLD = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String NEW = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"n\"}]}";

    private static IamPolicy policyWith(Map<String, PolicyVersion> versions, String defaultId) {
        IamPolicy policy = new IamPolicy();
        policy.setVersions(versions);
        policy.setDefaultVersionId(defaultId);
        return policy;
    }

    private static Map<String, PolicyVersion> oldVersions() {
        Map<String, PolicyVersion> versions = new LinkedHashMap<>();
        versions.put("v1", new PolicyVersion("v1", OLD, true, Instant.EPOCH));
        return versions;
    }

    /** Answers the first id read with the id of a write that has since been undone, then the id the policy holds. */
    private static final class OvertakenRead extends IamPolicy {
        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public String getDefaultVersionId() {
            return reads.getAndIncrement() == 0 ? "v2" : "v1";
        }
    }

    @Test
    void aReadOvertakenByAnUndoneWriteReadsAgainAndAnswersTheStoredDefault() {
        OvertakenRead policy = new OvertakenRead();
        policy.setVersions(oldVersions());

        assertEquals(OLD, policy.getDefaultDocument());
    }

    @Test
    void aVersionIdTheVersionsDoNotHoldIsStillAnsweredNull() {
        IamPolicy policy = policyWith(oldVersions(), "v9");

        assertNull(policy.getDefaultDocument());
        assertNull(policy.defaultVersion());
    }

    @Test
    void theDefaultIsTheVersionTheIdNames() {
        Map<String, PolicyVersion> versions = oldVersions();
        versions.put("v2", new PolicyVersion("v2", NEW, false, Instant.EPOCH));

        assertEquals(OLD, policyWith(versions, "v1").getDefaultDocument());
        assertEquals(NEW, policyWith(versions, "v2").getDefaultDocument());
    }

    @Test
    void aReaderNeverFindsNoDefaultWhileAWriterPublishesAndUndoesANewDefault() throws Exception {
        IamPolicy policy = policyWith(oldVersions(), "v1");
        Map<String, PolicyVersion> next = oldVersions();
        next.put("v2", new PolicyVersion("v2", NEW, true, Instant.EPOCH));
        Map<String, PolicyVersion> previous = oldVersions();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger misses = new AtomicInteger();
        Thread reader = new Thread(() -> {
            while (!stop.get()) {
                if (policy.getDefaultDocument() == null) {
                    misses.incrementAndGet();
                }
            }
        });
        reader.start();
        try {
            for (int round = 0; round < 20000; round++) {
                policy.setVersions(next);
                policy.setDefaultVersionId("v2");
                policy.setDefaultVersionId("v1");
                policy.setVersions(previous);
            }
        } finally {
            stop.set(true);
            reader.join();
        }

        assertEquals(0, misses.get());
    }
}
