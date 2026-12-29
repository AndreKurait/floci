package io.floci.aws.services.iam;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IamQuotasTest {

    @Test
    void eachEntityGetsTheInlinePolicySizeTheGuideGivesIt() {
        assertEquals(2_048, IamQuotas.inlinePolicySize("user"));
        assertEquals(5_120, IamQuotas.inlinePolicySize("group"));
        assertEquals(10_240, IamQuotas.inlinePolicySize("role"));
    }

    @Test
    void aManagedPolicyAndATrustPolicyGetTheSizesAwsGivesThem() {
        assertEquals(6_144, IamQuotas.managedPolicySize());
        assertEquals(2_048, IamQuotas.trustPolicySize(OptionalInt.empty()));
    }

    @Test
    void aTrustPolicysSizeIsRaisedAsFarAsAwsRaisesIt() {
        assertEquals(2_048, IamQuotas.trustPolicySize(OptionalInt.of(2_048)));
        assertEquals(8_192, IamQuotas.trustPolicySize(OptionalInt.of(8_192)));
        for (int size : new int[] {0, 2_047, 8_193}) {
            assertThrows(IllegalStateException.class, () -> IamQuotas.trustPolicySize(OptionalInt.of(size)));
        }
    }

    @Test
    void anEntityTheGuideGivesNoSizeIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamQuotas.inlinePolicySize("instance profile"));
    }

    @Test
    void whiteSpaceIsLeftOutOfAPolicySizeAsTheGuideSays() {
        assertEquals(24, IamQuotas.policySize("{\n\t\"Version\": \"2012-10-17\"\r\n}"));
    }

    @Test
    void theOtherCharactersAPolicyDocumentCanHoldAllCount() {
        // policyDocumentType takes tab, line feed, carriage return and U+0020 to U+00FF: of the last, only the space
        // goes uncounted, the no-break space and the next line counting as the rest do.
        assertEquals(0xFF - 0x20, IamQuotas.policySize(IntStream.rangeClosed(0x20, 0xFF)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString()));
    }
}
