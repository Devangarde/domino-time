package it.devangarde.time;

import lotus.domino.Database;
import lotus.domino.Document;
import lotus.domino.NotesException;
import com.ibm.commons.util.io.json.JsonJavaObject;

import java.util.regex.Pattern;

/**
 * A group meeting: the Notes document created along with the meeting, in
 * the application's own NSF. Its public URL is &lt;keyword&gt;/&lt;UNID&gt;, the
 * same shape as a booking page, see BootServiceBean.
 */
public class GroupMeeting {

    public static final String FORM = "GroupMeeting";

    private static final Pattern UNID = Pattern.compile("^[0-9A-Fa-f]{32}$");

    private final Document doc;

    private GroupMeeting(Document doc) {
        this.doc = doc;
    }

    /** The group meeting whose UNID is key; null when key is not the UNID of a (not deleted) group meeting. */
    public static GroupMeeting find(Database db, String key) throws NotesException {
        if (key == null || !UNID.matcher(key).matches()) return null;
        Document doc;
        try {
            doc = db.getDocumentByUNID(key);
        } catch (NotesException e) {
            return null; // "Invalid universal id": no document with that UNID
        }
        if (doc == null) return null;
        if (!doc.isValid() || doc.isDeleted() || !FORM.equalsIgnoreCase(doc.getItemValueString("Form"))) {
            doc.recycle();
            return null;
        }
        return new GroupMeeting(doc);
    }

    /**
     * What the page of the group meeting needs.
     * TODO: the meeting data (requester, type, duration, slots, expiry...),
     * once the document is defined by the creation API.
     */
    public JsonJavaObject toJson() throws NotesException {
        JsonJavaObject json = new JsonJavaObject();
        json.put("id", this.doc.getUniversalID());
        return json;
    }

    public void recycle() {
        try { this.doc.recycle(); } catch (NotesException ignored) {}
    }
}
