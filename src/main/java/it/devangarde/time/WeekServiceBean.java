package it.devangarde.time;

import java.time.Instant;
import java.util.Date;

/**
 * GET .../book.xsp/week/{slug}?date=ISO-8601&amp;full=true
 *
 * date is any instant within the desired week (server resolves it to that
 * week's Monday..Sunday); omitted, it defaults to the current week. There is
 * no "week offset" concept: to browse, the client simply shifts the last
 * received `since` by &plusmn;7 days and passes that as `date`.
 *
 * full=true should be used only on the first call: it also returns the
 * profile's "static" data (subject, types+durations, weekly hour template)
 * that the client will cache in Vue state; subsequent calls (changing week)
 * can omit full and receive only the free intervals for the requested week.
 * The booking page gets its first week from /boot instead, see
 * BootServiceBean.
 *
 * The response is built by Week.
 */
public class WeekServiceBean extends TimeServiceBean {

    public void get() throws Exception {
        loadProfile();

        boolean full = "true".equalsIgnoreCase(this.queryString.get("full"));
        Date referenceDate = parseDateParam(this.queryString.get("date"));
        this.body.putAll(new Week(this).toJson(referenceDate, full));
    }

    /** null (-> defaults to the current week) when absent or not a valid ISO-8601 instant. */
    private static Date parseDateParam(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return Date.from(Instant.parse(raw));
        } catch (Exception e) {
            return null;
        }
    }
}
