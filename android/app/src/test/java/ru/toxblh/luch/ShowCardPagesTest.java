// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The show card's Back and Next for a document shared from another app (not only in the notification). */
public class ShowCardPagesTest {
    private static final SharePlan.Kind DOC = SharePlan.Kind.DOC;

    @Test
    public void aDocumentTurnsBothWaysInsideItsPages() {
        assertTrue(CastService.Now.canTurn(DOC, true, 1, 3, 1));
        assertTrue(CastService.Now.canTurn(DOC, true, 1, 3, -1));
        assertFalse(CastService.Now.canTurn(DOC, true, 0, 3, -1));   // the first page has no Back
        assertFalse(CastService.Now.canTurn(DOC, true, 2, 3, 1));    // the last has no Next
    }

    @Test
    public void pagesNotCountedYetStillGoOn() {
        assertTrue(CastService.Now.canTurn(DOC, true, 4, 0, 1));
        assertFalse(CastService.Now.canTurn(DOC, true, 0, 0, -1));
    }

    @Test
    public void notADocumentOrNotUpYetDoesNotTurn() {
        assertFalse(CastService.Now.canTurn(SharePlan.Kind.PHOTOS, true, 0, 3, 1));
        assertFalse(CastService.Now.canTurn(SharePlan.Kind.MEDIA, true, 0, 3, 1));
        assertFalse(CastService.Now.canTurn(DOC, false, 0, 3, 1));
        assertFalse(CastService.Now.canTurn(null, true, 0, 3, 1));
        assertFalse(CastService.Now.canTurn(DOC, true, 1, 3, 0));
    }
}
