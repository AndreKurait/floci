package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KeptMembersTest {

    @Test
    void whatTheResourceHasAlreadyIsTakenAgain() {
        assertDoesNotThrow(() -> KeptMembers.check(true, refusing("port 81"), refusing("port 81")));
    }

    @Test
    void anotherValueIsHeldToTheRule() {
        assertRefused(false, refusing("port 81"), refusing("port 81"));
    }

    @Test
    void aMemberThatWasRightOrWrongInAnotherWayIsHeldToTheRule() {
        assertRefused(true, refusing("port 81"), () -> { });
        assertRefused(true, refusing("port 81"), refusing("no such container"));
    }

    @Test
    void aRightMemberIsTaken() {
        assertDoesNotThrow(() -> KeptMembers.check(false, () -> { }, refusing("port 81")));
    }

    private static void assertRefused(boolean kept, Runnable asked, Runnable stored) {
        assertEquals("port 81", assertThrows(AwsException.class,
                () -> KeptMembers.check(kept, asked, stored)).getMessage());
    }

    private static Runnable refusing(String message) {
        return () -> {
            throw new AwsException("InvalidParameterException", message, 400);
        };
    }
}
