package org.example.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class JournalTest {
    @Test public void lineIsOneJsonObjectWithEscapedText() throws Exception {
        String line = Journal.line(1000, 7, "xa", "l", "from \"tun\"\naccepted", "n2", 5);
        assertTrue(!line.contains("\n"));
        JSONObject event = new JSONObject(line);
        assertEquals(1000, event.getLong("t"));
        assertEquals(7, event.getLong("n"));
        assertEquals("xa", event.getString("k"));
        assertEquals("from \"tun\"\naccepted", event.getString("l"));
        assertEquals(5, event.getInt("n2"));
    }

    @Test public void pinIsAnExitTagOrAutomaticAndPaceIsClamped() {
        assertEquals("own_udp", Journal.choosePin("own_udp"));
        assertEquals("", Journal.choosePin(""));
        assertEquals("", Journal.choosePin(null));
        assertEquals("", Journal.choosePin("../etc"));
        assertEquals(20, Journal.pace(1));
        assertEquals(600, Journal.pace(100000));
        assertEquals(60, Journal.pace(60));
    }
}
