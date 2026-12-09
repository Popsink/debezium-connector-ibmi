/*
 * Copyright Debezium Authors.
 *
 * Licensed under the Apache Software License version 2.0, available at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.debezium.ibmi.db2.journal.retrieve;

import com.ibm.as400.access.AS400Text;

import io.debezium.ibmi.db2.journal.retrieve.rjne0200.EntryHeader;

/**
 * Reads the change type of a {@code D.CG} (file changed) entry. Under commitment control a fast {@code DELETE}
 * without {@code WHERE} and an SQL {@code TRUNCATE} empty the file as a {@code D.CG}, not as an {@code F.CR} or
 * row deletes (Popsink/data-plane#7024, {@code RetrieveJournalClearIT}).
 *
 * <p>
 * The change type sits at 0-based offset 108 of the entry-specific data, after its 16-byte prefix
 * (https://www.ibm.com/docs/en/i/7.5?topic=information-layout-variable-length-portion-journal-entries).
 * </p>
 */
public class FileChangeDecoder implements JournalEntryDeocder<Character> {
    static final int CHANGE_TYPE_OFFSET = 108;
    private static final int EBCDIC = 37;

    /** a digit: the same byte in every EBCDIC CCSID, so the system's own is not needed */
    private final AS400Text changeType = new AS400Text(1, EBCDIC);

    /** @throws IllegalStateException not an {@code IOException}, which the source retries from this same entry, forever */
    @Override
    public Character decode(EntryHeader entryHeader, byte[] data, int offset) {
        final int start = offset + entryHeader.getEntrySpecificDataOffset() + ENTRY_SPECIFIC_DATA_OFFSET;
        final int end = Math.min(offset + entryHeader.getEndOffset(), data.length);
        if (start + CHANGE_TYPE_OFFSET >= end) {
            throw new IllegalStateException(String.format("D.CG entry %s too short for its change type: %d bytes of entry-specific data",
                    entryHeader.getSequenceNumber(), end - start));
        }
        return ((String) changeType.toObject(data, start + CHANGE_TYPE_OFFSET)).charAt(0);
    }

    /** {@code 3}: a fast {@code DELETE} without {@code WHERE}; {@code 8}: {@code TRUNCATE TABLE} */
    public static boolean emptiesFile(char changeType) {
        return changeType == '3' || changeType == '8';
    }
}
