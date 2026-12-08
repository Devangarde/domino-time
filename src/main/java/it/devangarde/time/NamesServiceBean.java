package it.devangarde.time;

import it.devangarde.ServiceBean;
import it.devangarde.UnauthorizedException;
import lotus.domino.Database;
import lotus.domino.Document;
import lotus.domino.DocumentCollection;
import lotus.domino.Name;
import lotus.domino.NotesException;
import lotus.domino.View;
import com.ibm.commons.util.io.json.JsonJavaArray;
import com.ibm.commons.util.io.json.JsonJavaObject;
import com.ibm.xsp.extlib.util.ExtLibUtil;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Authenticated users only (anonymous requests get a 401 "authenticationRequired").
 *
 * GET .../book.xsp/names?q=&lt;query&gt;[&amp;profiles=true]
 *
 * Names matching the query, for the typeahead fields of the group invitation:
 * Person documents of the Domino Directory (names.nsf, "($Users)") followed
 * by the contacts of the current user's own mail file, deduplicated by
 * e-mail address. With profiles=true only directory users owning an enabled
 * Domino Time profile are returned, each with its slug (the requester field).
 *
 * GET .../book.xsp/names/me
 *
 * The current user, same shape as a directory entry ("slug" only when the
 * user owns an enabled Domino Time profile).
 *
 * Entry shape: { name, displayName, email, source: "directory"|"contacts", slug? }
 */
public class NamesServiceBean extends ServiceBean {

    private static final int MIN_QUERY_LENGTH = 2;
    private static final int MAX_RESULTS = 10;
    /** Fallback scan of the contacts view, when the mail file has no full-text index. */
    private static final int MAX_CONTACTS_SCANNED = 5000;
    private static final Pattern UNSAFE_QUERY_CHARS = Pattern.compile("[^\\p{L}\\p{N}@._\\-\\s]");

    private String currentUser;
    private Database namesDb;
    private Map<String, String> profileSlugs;

    public void get() throws Exception {
        this.currentUser = ExtLibUtil.getCurrentSession().getEffectiveUserName();
        if (this.currentUser == null || "Anonymous".equalsIgnoreCase(this.currentUser)) {
            throw new UnauthorizedException();
        }

        String path = this.request.getPathInfo();
        if (path != null && path.replaceAll("/+$", "").endsWith("/me")) {
            this.body.put("me", me());
            return;
        }

        boolean profilesOnly = "true".equalsIgnoreCase(this.queryString.get("profiles"));
        this.body.put("names", search(this.queryString.get("q"), profilesOnly));
    }

    private JsonJavaObject me() throws NotesException {
        View users = usersView();
        try {
            Document person = users.getDocumentByKey(this.currentUser, true);
            if (person == null) throw new IllegalStateException("directoryUserNotFound");
            try {
                return directoryEntry(person);
            } finally {
                person.recycle();
            }
        } finally {
            users.recycle();
        }
    }

    private JsonJavaArray search(String rawQuery, boolean profilesOnly) throws NotesException {
        JsonJavaArray out = new JsonJavaArray();
        String query = rawQuery == null ? "" : UNSAFE_QUERY_CHARS.matcher(rawQuery).replaceAll(" ").trim();
        if (query.length() < MIN_QUERY_LENGTH) return out;

        Set<String> emails = new HashSet<>();
        searchDirectory(query, profilesOnly, out, emails);
        if (!profilesOnly) searchContacts(query, out, emails);
        return out;
    }

    /**
     * ($Users) is sorted on every name variant of a person (full name, first
     * and last name, short name, internet address...): a partial key lookup
     * gives the same prefix matching as the Notes type-ahead. A person
     * matching more variants is returned once.
     */
    private void searchDirectory(String query, boolean profilesOnly, JsonJavaArray out, Set<String> emails) throws NotesException {
        View users = usersView();
        try {
            DocumentCollection matches = users.getAllDocumentsByKey(query, false);
            try {
                Set<String> unids = new HashSet<>();
                Document doc = matches.getFirstDocument();
                while (doc != null && out.size() < MAX_RESULTS) {
                    Document next = matches.getNextDocument(doc);
                    try {
                        if (unids.add(doc.getUniversalID()) && "Person".equalsIgnoreCase(doc.getItemValueString("Form"))) {
                            JsonJavaObject entry = directoryEntry(doc);
                            if (!profilesOnly || entry.containsKey("slug")) {
                                out.add(entry);
                                remember(emails, entry);
                            }
                        }
                    } finally {
                        doc.recycle();
                    }
                    doc = next;
                }
            } finally {
                matches.recycle();
            }
        } finally {
            users.recycle();
        }
    }

    /**
     * Person documents (Form = "Person") of the current user's mail file.
     * Uses the full-text index when there is one, otherwise scans the
     * "($Contacts)" view. Contacts without an e-mail address cannot be
     * invited and are skipped. A missing mail file or view is not an error:
     * the directory results are still returned.
     */
    private void searchContacts(String query, JsonJavaArray out, Set<String> emails) throws NotesException {
        if (out.size() >= MAX_RESULTS) return;
        Database mailDb = openCurrentUserMailDb();
        if (mailDb == null) return;
        try {
            String[] terms = query.toLowerCase(Locale.ROOT).split("\\s+");
            if (mailDb.isFTIndexed()) {
                StringBuilder ft = new StringBuilder("[Form] = Person");
                for (String term : terms) ft.append(" AND ").append(term).append('*');
                DocumentCollection matches = mailDb.FTSearch(ft.toString(), MAX_CONTACTS_SCANNED);
                try {
                    Document doc = matches.getFirstDocument();
                    while (doc != null && out.size() < MAX_RESULTS) {
                        Document next = matches.getNextDocument(doc);
                        try {
                            addContact(doc, out, emails);
                        } finally {
                            doc.recycle();
                        }
                        doc = next;
                    }
                } finally {
                    matches.recycle();
                }
            } else {
                View contacts = mailDb.getView("($Contacts)");
                if (contacts == null) return;
                try {
                    int scanned = 0;
                    Document doc = contacts.getFirstDocument();
                    while (doc != null && out.size() < MAX_RESULTS && scanned++ < MAX_CONTACTS_SCANNED) {
                        Document next = contacts.getNextDocument(doc);
                        try {
                            if (containsAll(contactSearchText(doc), terms)) addContact(doc, out, emails);
                        } finally {
                            doc.recycle();
                        }
                        doc = next;
                    }
                } finally {
                    contacts.recycle();
                }
            }
        } finally {
            mailDb.recycle();
        }
    }

    private void addContact(Document doc, JsonJavaArray out, Set<String> emails) throws NotesException {
        if (!"Person".equalsIgnoreCase(doc.getItemValueString("Form"))) return;
        String email = firstNonEmpty(doc.getItemValueString("MailAddress"), doc.getItemValueString("InternetAddress"));
        if (email.isEmpty() || emails.contains(email.toLowerCase(Locale.ROOT))) return;

        String displayName = (doc.getItemValueString("FirstName") + " " + doc.getItemValueString("LastName")).trim();
        if (displayName.isEmpty()) displayName = abbreviate(doc.getItemValueString("FullName"));
        if (displayName.isEmpty()) displayName = email;

        JsonJavaObject entry = new JsonJavaObject();
        entry.put("name", displayName);
        entry.put("displayName", displayName);
        entry.put("email", email);
        entry.put("source", "contacts");
        out.add(entry);
        remember(emails, entry);
    }

    private static String contactSearchText(Document doc) throws NotesException {
        StringBuilder sb = new StringBuilder();
        for (String field : new String[]{"FirstName", "LastName", "FullName", "CompanyName", "MailAddress", "InternetAddress"}) {
            sb.append(doc.getItemValueString(field)).append(' ');
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean containsAll(String text, String[] terms) {
        for (String term : terms) {
            if (!text.contains(term)) return false;
        }
        return true;
    }

    private JsonJavaObject directoryEntry(Document person) throws NotesException {
        String canonical = person.getItemValueString("FullName");
        JsonJavaObject entry = new JsonJavaObject();
        entry.put("name", canonical);
        entry.put("displayName", commonName(canonical));
        entry.put("email", person.getItemValueString("InternetAddress"));
        entry.put("source", "directory");
        String slug = profileSlugs().get(canonical.toLowerCase(Locale.ROOT));
        if (slug != null) entry.put("slug", slug);
        return entry;
    }

    /**
     * Canonical name (lower case) -> slug of every enabled profile. Read once
     * per request: there is one profile per user, so the "By Slug" view
     * stays small.
     */
    private Map<String, String> profileSlugs() throws NotesException {
        if (this.profileSlugs == null) {
            this.profileSlugs = new HashMap<>();
            View view = this.db.getView("By Slug");
            if (view == null) throw new IllegalStateException("usersViewNotFound");
            try {
                Document doc = view.getFirstDocument();
                while (doc != null) {
                    Document next = view.getNextDocument(doc);
                    try {
                        String username = doc.getItemValueString("Username");
                        String slug = doc.getItemValueString("Slug");
                        // Enabled: presence-based, same rule as TimeServiceBean.loadProfile
                        if (!username.isEmpty() && !slug.isEmpty() && !doc.getItemValueString("Enabled").isEmpty()) {
                            this.profileSlugs.put(username.toLowerCase(Locale.ROOT), slug);
                        }
                    } finally {
                        doc.recycle();
                    }
                    doc = next;
                }
            } finally {
                view.recycle();
            }
        }
        return this.profileSlugs;
    }

    /** Mail file of the current user, from the MailServer/MailFile items of the Person document; null when not available. */
    private Database openCurrentUserMailDb() throws NotesException {
        View users = usersView();
        String server;
        String path;
        try {
            Document person = users.getDocumentByKey(this.currentUser, true);
            if (person == null) return null;
            try {
                server = person.getItemValueString("MailServer");
                path = person.getItemValueString("MailFile");
            } finally {
                person.recycle();
            }
        } finally {
            users.recycle();
        }
        if (path.isEmpty()) return null;
        Database mailDb = this.session.getDatabase(server.isEmpty() ? this.session.getServerName() : server, path, false);
        if (mailDb == null || !mailDb.isOpen()) {
            if (mailDb != null) mailDb.recycle();
            return null;
        }
        return mailDb;
    }

    private View usersView() throws NotesException {
        if (this.namesDb == null) {
            this.namesDb = this.session.getDatabase(this.session.getServerName(), "names.nsf");
        }
        View view = this.namesDb.getView("($Users)");
        if (view == null) throw new IllegalStateException("directoryViewNotFound");
        return view;
    }

    private String commonName(String canonical) throws NotesException {
        if (canonical.isEmpty()) return canonical;
        Name name = this.session.createName(canonical);
        try {
            return name.getCommon();
        } finally {
            name.recycle();
        }
    }

    private String abbreviate(String name) throws NotesException {
        return name.contains("=") ? commonName(name) : name;
    }

    private static void remember(Set<String> emails, JsonJavaObject entry) {
        String email = entry.getString("email");
        if (email != null && !email.isEmpty()) emails.add(email.toLowerCase(Locale.ROOT));
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    @Override
    protected void close() {
        try { if (this.namesDb != null) this.namesDb.recycle(); } catch (Exception ignored) {}
        super.close();
    }
}
