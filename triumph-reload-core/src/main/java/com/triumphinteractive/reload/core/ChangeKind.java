package com.triumphinteractive.reload.core;

/**
 * The filesystem operation represented by a reload change.
 *
 * <p>Classification must fail upward when a change cannot safely be handled at a lower
 * tier.</p>
 */
public enum ChangeKind {
    /** A file was created. */
    CREATED,
    /** A file was modified. */
    MODIFIED,
    /** A file was deleted. */
    DELETED
}
