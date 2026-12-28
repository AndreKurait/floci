package io.floci.aws.services.docdb.model;

import io.floci.aws.core.common.BackupWindows;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The settings of a DocumentDB instance as a request carries them; null means left out. */
@RegisterForReflection
public record DocDbInstanceSettings(Boolean autoMinorVersionUpgrade,
                                    String preferredMaintenanceWindow,
                                    Boolean copyTagsToSnapshot,
                                    Integer promotionTier,
                                    String caCertificateIdentifier,
                                    Boolean performanceInsightsEnabled,
                                    String performanceInsightsKmsKeyId) {

    public static DocDbInstanceSettings defaults() {
        return new DocDbInstanceSettings(null, null, null, null, null, null, null);
    }

    /** The same settings with the certificate authority and the key the request's names stand for. */
    public DocDbInstanceSettings with(String certificateIdentifier, String insightsKeyArn) {
        return new DocDbInstanceSettings(autoMinorVersionUpgrade, preferredMaintenanceWindow, copyTagsToSnapshot,
                promotionTier, certificateIdentifier, performanceInsightsEnabled, insightsKeyArn);
    }

    public void validate() {
        if (preferredMaintenanceWindow != null) {
            BackupWindows.parseMaintenanceWindow(preferredMaintenanceWindow);
        }
    }

    public void applyTo(DocDbInstance instance) {
        if (autoMinorVersionUpgrade != null) {
            instance.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
        }
        if (preferredMaintenanceWindow != null && !preferredMaintenanceWindow.isBlank()) {
            instance.setPreferredMaintenanceWindow(BackupWindows.lowerCase(preferredMaintenanceWindow));
        }
        if (copyTagsToSnapshot != null) {
            instance.setCopyTagsToSnapshot(copyTagsToSnapshot);
        }
        if (promotionTier != null) {
            instance.setPromotionTier(promotionTier);
        }
        if (caCertificateIdentifier != null) {
            instance.setCaCertificateIdentifier(caCertificateIdentifier);
        }
        if (performanceInsightsEnabled != null) {
            instance.setPerformanceInsightsEnabled(performanceInsightsEnabled);
        }
        if (performanceInsightsKmsKeyId != null) {
            instance.setPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId);
        }
    }
}
