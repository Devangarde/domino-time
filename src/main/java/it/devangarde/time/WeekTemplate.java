package it.devangarde.time;

import lotus.domino.DateRange;
import lotus.domino.DateTime;
import lotus.domino.NotesException;
import lotus.domino.Session;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.Vector;

/**
 * Derives the weekly template (open days, hours, breaks) from the FREE
 * intervals returned by Session.freeTimeSearch, rather than from busy blocks
 * as in the REST/Node version of the project: here the first and last free
 * interval of the day define opening/closing, and the gaps between one free
 * interval and the next are the breaks (e.g. lunch).
 *
 * The raw days are derived from a reference week (probeMonday) and then
 * re-expressed in UTC minutes for the week actually being displayed
 * (targetMonday), going through local time as an intermediate step: opening
 * hours are a rule defined in LOCAL wall-clock time (e.g. "9-18"), so they
 * must be converted using each week's own daylight-saving offset, not
 * copied verbatim in UTC across weeks in different seasons (same fix
 * already applied in the Node version of this project).
 *
 * WARNING (to verify against a real Domino server before trusting it):
 * HCL's documentation does not explicitly state whether freeTimeSearch
 * clips free intervals to the edges of the requested window; we do it
 * manually here just in case, but if the real behavior differs (e.g. no
 * result when a day is partially outside the window) the algorithm would
 * need to be revisited.
 */
public class WeekTemplate {

    public static class Day {
        public boolean closed;
        public int startMin;
        public int endMin;
        public List<int[]> breaks = new ArrayList<>(); // each {startMin, endMin}
    }

    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    /**
     * Model of the 7 days (index 0 = Monday) derived from the reference week
     * (probeMonday) and adapted to the week actually being displayed
     * (targetMonday), accounting for any daylight-saving difference between
     * the two.
     */
    public static Day[] deriveTemplate(Session session, String cn, Date probeMonday, Date targetMonday, TimeZone tz, int minDurationMinutes) throws NotesException {
        Date probeEnd = new Date(probeMonday.getTime() + 7 * DAY_MS);
        List<long[]> free = rawFreeRanges(session, cn, probeMonday, probeEnd, minDurationMinutes);

        Day[] days = new Day[7];
        for (int d = 0; d < 7; d++) {
            long probeDayStartMs = probeMonday.getTime() + d * DAY_MS;
            Day rawDay = buildDay(free, probeDayStartMs, probeDayStartMs + DAY_MS);

            if (rawDay.closed) {
                days[d] = rawDay;
                continue;
            }

            int probeOffset = offsetMinutes(tz, probeDayStartMs);
            long targetDayStartMs = targetMonday.getTime() + d * DAY_MS;
            int targetOffset = offsetMinutes(tz, targetDayStartMs);
            int shift = targetOffset - probeOffset; // e.g. CEST(+120) - CET(+60) = +60

            Day day = new Day();
            day.closed = false;
            day.startMin = rawDay.startMin - shift;
            day.endMin = rawDay.endMin - shift;
            for (int[] b : rawDay.breaks) {
                day.breaks.add(new int[]{ b[0] - shift, b[1] - shift });
            }
            days[d] = day;
        }
        return days;
    }

    /** Offset (in minutes) of the given time zone from UTC at the given instant, DST included. */
    static int offsetMinutes(TimeZone tz, long epochMs) {
        return tz.getOffset(epochMs) / 60000;
    }

    /** Sorts and merges overlapping/adjacent intervals. */
    static List<long[]> merge(List<long[]> ranges) {
        List<long[]> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparingLong(a -> a[0]));
        List<long[]> out = new ArrayList<>();
        for (long[] r : sorted) {
            long[] last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && r[0] <= last[1]) {
                last[1] = Math.max(last[1], r[1]);
            } else {
                out.add(new long[]{r[0], r[1]});
            }
        }
        return out;
    }

    /** The parts covered by both lists of intervals. */
    static List<long[]> intersect(List<long[]> a, List<long[]> b) {
        List<long[]> out = new ArrayList<>();
        for (long[] x : merge(a)) {
            for (long[] y : merge(b)) {
                long s = Math.max(x[0], y[0]);
                long e = Math.min(x[1], y[1]);
                if (s < e) out.add(new long[]{s, e});
            }
        }
        return out;
    }

    /**
     * Day model from explicit bookable ranges ({startMin, endMin}, minutes
     * from the day's UTC midnight): first start / last end are the opening
     * and closing, the gaps in between are the breaks. No ranges = closed.
     */
    public static Day dayFromRanges(List<int[]> ranges) {
        Day day = new Day();
        if (ranges.isEmpty()) {
            day.closed = true;
            return day;
        }
        List<long[]> asLong = new ArrayList<>();
        for (int[] r : ranges) asLong.add(new long[]{r[0], r[1]});
        List<long[]> merged = merge(asLong);

        day.closed = false;
        day.startMin = (int) merged.get(0)[0];
        day.endMin = (int) merged.get(merged.size() - 1)[1];
        for (int i = 0; i < merged.size() - 1; i++) {
            day.breaks.add(new int[]{(int) merged.get(i)[1], (int) merged.get(i + 1)[0]});
        }
        return day;
    }

    /**
     * The day restricted to the ranges of an override ({startMin, endMin},
     * same minutes as the day): the intersection of its working hours (opening
     * minus breaks) with those ranges, which is also what the real availability
     * (TimeServiceBean.computeFreeRanges) allows. A closed day stays closed and
     * an override that falls entirely outside the working hours closes the day.
     */
    public static Day restrictToRanges(Day day, List<int[]> ranges) {
        if (day.closed) return day;

        List<long[]> working = new ArrayList<>();
        long cursor = day.startMin;
        for (int[] b : day.breaks) {
            if (b[0] > cursor) working.add(new long[]{cursor, b[0]});
            cursor = Math.max(cursor, b[1]);
        }
        if (day.endMin > cursor) working.add(new long[]{cursor, day.endMin});

        List<long[]> allowed = new ArrayList<>();
        for (int[] r : ranges) allowed.add(new long[]{r[0], r[1]});

        List<int[]> restricted = new ArrayList<>();
        for (long[] r : intersect(working, allowed)) restricted.add(new int[]{(int) r[0], (int) r[1]});
        return dayFromRanges(restricted);
    }

    /** Free intervals (absolute ms, UTC epoch) in the requested week, for the real availability check. */
    public static List<long[]> freeRangesForWeek(Session session, String cn, Date weekMonday, int minDurationMinutes) throws NotesException {
        Date weekEnd = new Date(weekMonday.getTime() + 7 * DAY_MS);
        return rawFreeRanges(session, cn, weekMonday, weekEnd, minDurationMinutes);
    }

    private static Day buildDay(List<long[]> free, long dayStartMs, long dayEndMs) {
        List<long[]> dayFree = new ArrayList<>();
        for (long[] f : free) {
            long s = Math.max(f[0], dayStartMs);
            long e = Math.min(f[1], dayEndMs);
            if (s < e) dayFree.add(new long[]{s, e});
        }
        dayFree.sort(Comparator.comparingLong(a -> a[0]));

        Day day = new Day();
        if (dayFree.isEmpty()) {
            day.closed = true;
            return day;
        }

        day.closed = false;
        day.startMin = (int) ((dayFree.get(0)[0] - dayStartMs) / 60000);
        day.endMin = (int) ((dayFree.get(dayFree.size() - 1)[1] - dayStartMs) / 60000);

        for (int i = 0; i < dayFree.size() - 1; i++) {
            long gapStart = dayFree.get(i)[1];
            long gapEnd = dayFree.get(i + 1)[0];
            if (gapStart < gapEnd) {
                day.breaks.add(new int[]{
                        (int) ((gapStart - dayStartMs) / 60000),
                        (int) ((gapEnd - dayStartMs) / 60000),
                });
            }
        }
        return day;
    }

    private static List<long[]> rawFreeRanges(Session session, String cn, Date windowStart, Date windowEnd, int minDurationMinutes) throws NotesException {
        DateTime dtStart = null;
        DateTime dtEnd = null;
        DateRange window = null;
        Vector<?> ranges;
        try {
            dtStart = session.createDateTime(windowStart);
            dtEnd = session.createDateTime(windowEnd);
            window = session.createDateRange(dtStart, dtEnd);
            ranges = session.freeTimeSearch(window, minDurationMinutes, cn, false);
        } finally {
            if (window != null) window.recycle();
            if (dtStart != null) dtStart.recycle();
            if (dtEnd != null) dtEnd.recycle();
        }

        List<long[]> result = new ArrayList<>();
        if (ranges == null) return result;

        for (Object o : ranges) {
            DateRange dr = (DateRange) o;
            DateTime s = null;
            DateTime e = null;
            try {
                s = dr.getStartDateTime();
                e = dr.getEndDateTime();
                long sMs = Math.max(s.toJavaDate().getTime(), windowStart.getTime());
                long eMs = Math.min(e.toJavaDate().getTime(), windowEnd.getTime());
                if (sMs < eMs) result.add(new long[]{sMs, eMs});
            } finally {
                if (s != null) s.recycle();
                if (e != null) e.recycle();
                dr.recycle();
            }
        }
        return result;
    }
}
