package com.group.usbshield.agent.usbguard;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachedStorageRevokeTest {
    private static final String HASH = "RevokedHash";
    private final Session session = mock(Session.class);
    private final AttachedStorageRevoke helper = new AttachedStorageRevoke(() -> session);

    @Test void blocksOnlyMatchingStorageAndVerifiesEveryOriginalInstance() throws IOException {
        var first = attachment("connection-1", false);
        var second = attachment("connection-2", true);
        var hid = new Attachment("hid", HASH, StorageClass.OTHER, false);
        var other = new Attachment("other", "OtherHash", StorageClass.MASS_STORAGE, false);
        when(session.observe()).thenReturn(List.of(first, second, hid, other),
                List.of(attachment("connection-1", true), second, hid, other));

        assertEquals(new Result(Outcome.CONFIRMED, 2, 2, null), helper.block(HASH));
        var ordered = inOrder(session);
        ordered.verify(session).observe();
        ordered.verify(session).block(first);
        ordered.verify(session).observe();
        ordered.verify(session).close();
        verifyNoMoreInteractions(session);
    }

    @Test void replacementCannotStandInForTheOriginalInstance() throws IOException {
        var first = attachment("connection-1", false);
        when(session.observe()).thenReturn(List.of(first), List.of(attachment("connection-2", true)));

        assertEquals(new Result(Outcome.FAILED, 2, 0, Failure.INCOMPLETE_VERIFICATION), helper.block(HASH));
        verify(session).block(first);
    }

    @Test void lossOfReplyDoesNotReplayTheMutation() throws IOException {
        var first = attachment("connection-1", false);
        when(session.observe()).thenReturn(List.of(first));
        doThrow(new IOException("reply lost")).when(session).block(first);

        assertEquals(new Result(Outcome.FAILED, 1, 0, Failure.BACKEND_UNAVAILABLE), helper.block(HASH));
        verify(session).block(first);
        verify(session).observe();
        verify(session).close();
    }

    @Test void emptyObservationDiffersFromUnusableEvidence() throws IOException {
        when(session.observe()).thenReturn(List.of(), List.of(attachment("connection-1", false),
                attachment("connection-1", true)));

        assertEquals(new Result(Outcome.NOT_PRESENT, 0, 0, null), helper.block(HASH));
        assertEquals(new Result(Outcome.FAILED, 0, 0, Failure.BACKEND_UNAVAILABLE), helper.block(HASH));
        verify(session, never()).block(any());
    }

    @Test void unknownInterfaceCannotBeTreatedAsAbsentOrPartlyReconciled() throws IOException {
        var unknown = new Attachment("unknown", HASH, StorageClass.UNKNOWN, false);
        when(session.observe()).thenReturn(List.of(unknown), List.of(attachment("connection-1", false), unknown));

        var failed = new Result(Outcome.FAILED, 0, 0, Failure.BACKEND_UNAVAILABLE);
        assertEquals(failed, helper.block(HASH));
        assertEquals(failed, helper.block(HASH));
        verify(session, never()).block(any());
    }

    @Test void refusesSelectorsOtherThanOneHash() {
        assertThrows(IllegalArgumentException.class, () -> helper.block("0951:1666"));
        assertThrows(IllegalArgumentException.class, () -> helper.block("hash\nallow"));
        verifyNoInteractions(session);
    }

    private static Attachment attachment(String identity, boolean blocked) {
        return new Attachment(identity, HASH, StorageClass.MASS_STORAGE, blocked);
    }
}
