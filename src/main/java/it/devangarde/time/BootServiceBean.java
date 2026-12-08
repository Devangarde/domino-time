package it.devangarde.time;

import it.devangarde.BadRequestException;

/**
 * GET .../book.xsp/boot/{key}
 *
 * First call of every page served at &lt;keyword&gt;/&lt;key&gt;: a single Web Site
 * Rule serves both the booking page of a user and the page of a group
 * meeting, and this call tells them apart. key is first looked up among the
 * slugs of the user profiles, then among the UNIDs of the group meetings.
 *
 * Booking page: { "kind": "book", since, before, freeRanges, profile }, the
 * same as /week/{slug}?full=true for the current week (see Week).
 *
 * Group meeting: { "kind": "groupMeeting", "groupMeeting": {...} } (see
 * GroupMeeting).
 *
 * Neither: 400 "invalidUrl".
 */
public class BootServiceBean extends TimeServiceBean {

    public void get() throws Exception {
        String key = pathKey();
        if (key.isEmpty()) {
            throw new BadRequestException("invalidUrl");
        }

        if (findProfile(key)) {
            this.body.put("kind", "book");
            this.body.putAll(new Week(this).toJson(null, true));
            return;
        }

        GroupMeeting meeting = GroupMeeting.find(this.db, key);
        if (meeting == null) {
            throw new BadRequestException("invalidUrl");
        }
        try {
            this.body.put("kind", "groupMeeting");
            this.body.put("groupMeeting", meeting.toJson());
        } finally {
            meeting.recycle();
        }
    }
}
