package com.nsurely.portfolio;

import com.nsurely.common.lifecycle.Lifecycle;

/**
 * The document state machines (spec §09-DOCUMENT).
 *
 * <pre>
 *   Upload:  Pending (scan / validation) ──release by a second person──▶ Released (available)
 *                                        ──reject (failed scan, wrong file)──▶ Rejected (quarantined, never served)
 *   Issued or available document:  Current ──controlled replacement──▶ Superseded (kept with reason and link)
 *                                  Current / Superseded ──approved disposal, past retention, no legal hold──▶ Disposed
 * </pre>
 *
 * An issued document's bytes never change: a correction or a new layout supersedes it, and the earlier version stays
 * retrievable. Every status write on uploads and on policy and claim documents is checked against these tables.
 */
public final class DocumentLifecycles {

    public static final String PENDING = QuarantinedUpload.PENDING;
    public static final String RELEASED = QuarantinedUpload.RELEASED;
    public static final String REJECTED = QuarantinedUpload.REJECTED;
    public static final String CURRENT = DocumentCustody.CURRENT;
    public static final String SUPERSEDED = DocumentCustody.SUPERSEDED;
    public static final String DISPOSED = "DISPOSED";

    /** An uploaded file from staff, the portal or a partner, held until it is scanned and released. */
    public static final Lifecycle UPLOAD = Lifecycle.of("Upload")
            .initial(PENDING)
            .move("release", RELEASED, PENDING)
            .move("reject", REJECTED, PENDING)
            .build();

    /** A generated (issued) or released document on a policy or claim. */
    public static final Lifecycle DOCUMENT = Lifecycle.of("Document")
            .initial(CURRENT)
            .move("supersede", SUPERSEDED, CURRENT)
            .move("dispose", DISPOSED, CURRENT, SUPERSEDED)
            .build();

    private DocumentLifecycles() {
    }
}
