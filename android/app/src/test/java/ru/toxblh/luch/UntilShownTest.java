// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

/** What a show's screen says before it is up waits for it (a doc's doc_ready, a video's media_state). */
public class UntilShownTest {
    private static JSONObject m(String t) throws Exception {
        return new JSONObject().put("t", t);
    }

    @Test
    public void heldInOrderUntilTheScreenIsUp() throws Exception {
        UntilShown u = new UntilShown();
        assertTrue(u.hold(m("doc_ready")));
        assertTrue(u.hold(m("doc_page")));
        List<JSONObject> out = u.release();
        assertNotNull(out);
        assertEquals(2, out.size());
        assertEquals("doc_ready", out.get(0).getString("t"));
        assertEquals("doc_page", out.get(1).getString("t"));
        assertFalse("once up, nothing waits", u.hold(m("doc_page")));
        assertNull("released once", u.release());
    }

    @Test
    public void upBeforeAnythingWasSaid() throws Exception {
        UntilShown u = new UntilShown();
        List<JSONObject> out = u.release();
        assertNotNull("the first release says it went up", out);
        assertTrue(out.isEmpty());
        assertFalse(u.hold(m("doc_ready")));
    }
}
