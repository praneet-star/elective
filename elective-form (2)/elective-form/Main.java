import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/** Open Elective Willing Form - single-file Java app (JDK 17+, no libraries). Run: java Main.java */
public class Main {
    static Store S;
    static final Set<String> SESSIONS = ConcurrentHashMap.newKeySet();
    static final SecureRandom RND = new SecureRandom();
    static final ZoneId ZONE = ZoneId.of(System.getenv().getOrDefault("TZ_ID", "Asia/Kolkata"));
    static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm");
    static final String HTML = "text/html; charset=utf-8", JSON = "application/json; charset=utf-8";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.ALWAYS).build();
    static final Object WAKE = new Object();
    static void wake() { synchronized (WAKE) { WAKE.notifyAll(); } }

    /** POST json to the storage link. Returns null when stored, otherwise a short error text. */
    static String post(String url, String json) {
        try {
            HttpRequest rq = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json; charset=utf-8").POST(HttpRequest.BodyPublishers.ofString(json)).build();
            HttpResponse<String> rs = HTTP.send(rq, HttpResponse.BodyHandlers.ofString());
            String body = rs.body() == null ? "" : rs.body().trim();
            if (rs.statusCode() / 100 != 2) return "The link answered HTTP " + rs.statusCode() + " (check the link and that access is set to Anyone).";
            if (body.equalsIgnoreCase("denied")) return "The link refused the message: the secret key does not match.";
            return null;
        } catch (Exception e) {
            return "Could not reach the link (" + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ")";
        }
    }

    public static void main(String[] a) throws Exception {
        S = new Store(Paths.get(System.getenv().getOrDefault("DATA_DIR", "data")));
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer srv = HttpServer.create(new InetSocketAddress(port), 0);
        srv.createContext("/", Main::route);
        srv.setExecutor(Executors.newFixedThreadPool(16));
        srv.start();
        Thread sender = new Thread(() -> {
            while (true) {
                try { synchronized (WAKE) { WAKE.wait(15000); } S.flush(); } catch (Exception e) { e.printStackTrace(); }
            }
        }, "storage-sender");
        sender.setDaemon(true);
        sender.start();
        System.out.println("Form : http://localhost:" + port + "/");
        System.out.println("Admin: http://localhost:" + port + "/admin");
    }

    // ---------------------------------------------------------------- routing
    static void route(HttpExchange x) {
        try {
            String p = x.getRequestURI().getPath(), m = x.getRequestMethod();
            if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
            if (p.equals("/")) send(x, 200, HTML, S.cfg("shareLock").equals("true") ? lockedPage() : publicPage(x, ""));
            else if (p.startsWith("/f/")) {
                if (p.substring(3).equals(S.cfg("shareToken"))) send(x, 200, HTML, publicPage(x, p.substring(3)));
                else send(x, 404, HTML, msgPage("This link is not valid", "The form link has been changed or is wrong. Please ask for the new link."));
            }
            else if (p.equals("/api/avail")) { if (allowed(x)) send(x, 200, JSON, S.availJson()); else send(x, 403, JSON, "{\"locked\":true}"); }
            else if (p.equals("/api/submit") && m.equals("POST")) submit(x);
            else if (p.equals("/logo.png")) logo(x);
            else if (p.startsWith("/admin")) admin(x, p, m);
            else send(x, 404, HTML, head("Not found", "pub") + "<div class=col><div class=card><h2>Page not found</h2><a href=/>Go to the form</a></div></div></body></html>");
        } catch (Exception e) {
            e.printStackTrace();
            try { send(x, 500, "text/plain; charset=utf-8", "Server error"); } catch (Exception ignore) { }
        }
    }

    static void send(HttpExchange x, int code, String type, String body) throws IOException {
        sendBytes(x, code, type, body.getBytes(StandardCharsets.UTF_8));
    }
    static void sendBytes(HttpExchange x, int code, String type, byte[] b) throws IOException {
        Headers h = x.getResponseHeaders();
        h.set("Content-Type", type);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "SAMEORIGIN");
        x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0) try (OutputStream o = x.getResponseBody()) { o.write(b); }
        x.close();
    }
    static void redirect(HttpExchange x, String to) throws IOException {
        x.getResponseHeaders().set("Location", to);
        x.sendResponseHeaders(303, -1);
        x.close();
    }
    static void flash(HttpExchange x, String to, String msg, boolean err) throws IOException {
        redirect(x, to + "?m=" + URLEncoder.encode(msg, StandardCharsets.UTF_8) + (err ? "&e=1" : ""));
    }
    static void logo(HttpExchange x) throws IOException {
        Path f = S.dir.resolve("logo.png");
        if (Files.exists(f)) sendBytes(x, 200, "image/png", Files.readAllBytes(f));
        else send(x, 404, "text/plain", "no logo");
    }

    static Map<String, String> form(HttpExchange x) throws IOException {
        return parse(new String(x.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8));
    }
    static Map<String, String> parse(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        if (s == null || s.isEmpty()) return m;
        for (String kv : s.split("&")) {
            int i = kv.indexOf('=');
            String k = i < 0 ? kv : kv.substring(0, i), v = i < 0 ? "" : kv.substring(i + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }
    static int num(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; } }
    static String sid(HttpExchange x) {
        String c = x.getRequestHeaders().getFirst("Cookie");
        if (c == null) return "";
        for (String part : c.split(";")) { part = part.trim(); if (part.startsWith("sid=")) return part.substring(4); }
        return "";
    }

    // ---------------------------------------------------------------- student API
    static boolean allowed(HttpExchange x) {
        if (!S.cfg("shareLock").equals("true")) return true;
        return S.cfg("shareToken").equals(parse(x.getRequestURI().getRawQuery()).get("t"));
    }
    static String msgPage(String title, String text) {
        return head(title, "pub") + "<div class=col><div class=\"card hd\"><h2>" + h(title) + "</h2><p class=mu>" + h(text) + "</p></div></div></body></html>";
    }
    static String lockedPage() { return msgPage("Please use the form link", "This form can be opened only through the link shared by the admin."); }
    static String baseUrl(HttpExchange x) {
        String b = S.cfg("baseUrl");
        if (!b.isEmpty()) return b;
        String proto = x.getRequestHeaders().getFirst("X-Forwarded-Proto");
        String host = x.getRequestHeaders().getFirst("X-Forwarded-Host");
        if (host == null) host = x.getRequestHeaders().getFirst("Host");
        if (host == null) host = "localhost:" + x.getLocalAddress().getPort();
        return (proto == null ? "http" : proto.split(",")[0].trim()) + "://" + host.split(",")[0].trim();
    }
    static List<String> lanUrls(int port) {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add("http://" + a.getHostAddress() + ":" + port);
            }
        } catch (Exception ignore) { }
        return out;
    }

    static void submit(HttpExchange x) throws IOException {
        if (!allowed(x)) { send(x, 403, JSON, "{\"ok\":false,\"msg\":\"Please open the form using the link shared with you.\"}"); return; }
        Map<String, String> f = form(x);
        String err = S.submit(f.getOrDefault("name", ""), f.getOrDefault("reg", ""), f.getOrDefault("year", ""),
                num(f.getOrDefault("dept", "")), num(f.getOrDefault("subj", "")));
        String msg = err == null ? S.cfg("success") : err;
        if (err == null) wake();
        send(x, 200, JSON, "{\"ok\":" + (err == null) + ",\"msg\":" + js(msg) + "}");
    }

    // ---------------------------------------------------------------- admin
    static void admin(HttpExchange x, String p, String m) throws IOException {
        Map<String, String> q = parse(x.getRequestURI().getRawQuery());
        if (p.equals("/admin/login") && m.equals("POST")) {
            if (S.checkPw(form(x).getOrDefault("pw", ""))) {
                byte[] r = new byte[24]; RND.nextBytes(r);
                String t = HexFormat.of().formatHex(r);
                SESSIONS.add(t);
                x.getResponseHeaders().add("Set-Cookie", "sid=" + t + "; Path=/; HttpOnly; SameSite=Strict");
                redirect(x, "/admin/responses");
            } else {
                try { Thread.sleep(600); } catch (InterruptedException ignore) { }
                send(x, 200, HTML, loginPage("Wrong password."));
            }
            return;
        }
        if (!SESSIONS.contains(sid(x))) { send(x, 200, HTML, loginPage(p.equals("/admin") ? null : "Please log in.")); return; }
        boolean post = m.equals("POST");
        Map<String, String> f = post ? form(x) : Map.of();
        String err;
        switch (p) {
            case "/admin": redirect(x, "/admin/responses"); return;
            case "/admin/logout":
                SESSIONS.remove(sid(x));
                x.getResponseHeaders().add("Set-Cookie", "sid=; Path=/; Max-Age=0");
                redirect(x, "/admin"); return;
            case "/admin/responses": send(x, 200, HTML, respPage(q)); return;
            case "/admin/export.csv": csv(x, q); return;
            case "/admin/reports": send(x, 200, HTML, reportsPage(q)); return;
            case "/admin/storage": send(x, 200, HTML, storagePage(q)); return;
            case "/admin/share": send(x, 200, HTML, sharePage(x, q)); return;
            case "/admin/subjects": send(x, 200, HTML, subjPage(q)); return;
            case "/admin/departments": send(x, 200, HTML, deptPage(q)); return;
            case "/admin/form": send(x, 200, HTML, formPage(q)); return;
        }
        if (!post) { send(x, 404, HTML, loginPage("Not found.")); return; }
        switch (p) {
            case "/admin/responses/delete":
                S.delResp(num(f.getOrDefault("id", ""))); flash(x, "/admin/responses", "Response deleted. The seat is free again.", false); return;
            case "/admin/departments/add":
                err = S.addDept(f.getOrDefault("name", "")); flash(x, "/admin/departments", err == null ? "Department added. Now set its limits under Subjects & Limits." : err, err != null); return;
            case "/admin/departments/save":
                err = S.saveDepts(f); flash(x, "/admin/departments", err == null ? "Departments saved." : err, err != null); return;
            case "/admin/departments/delete":
                err = S.delDept(num(f.getOrDefault("id", ""))); flash(x, "/admin/departments", err == null ? "Department deleted." : err, err != null); return;
            case "/admin/subjects/add":
                err = S.addSubj(f.getOrDefault("code", ""), f.getOrDefault("name", ""), num(f.getOrDefault("lim", ""))); flash(x, "/admin/subjects", err == null ? "Subject added." : err, err != null); return;
            case "/admin/subjects/save":
                S.saveSubjs(f); flash(x, "/admin/subjects", "Subjects and limits saved.", false); return;
            case "/admin/subjects/delete":
                err = S.delSubj(num(f.getOrDefault("id", ""))); flash(x, "/admin/subjects", err == null ? "Subject deleted." : err, err != null); return;
            case "/admin/share/base":
                err = S.setBase(f.getOrDefault("url", "")); flash(x, "/admin/share", err == null ? "Public address saved. The link below uses it now." : err, err != null); return;
            case "/admin/share/regen":
                S.regenToken(); flash(x, "/admin/share", "New link generated. The old link no longer works.", false); return;
            case "/admin/share/lock":
                S.setLock(f.containsKey("lock")); flash(x, "/admin/share", f.containsKey("lock") ? "Locked: the form opens only through the share link." : "Unlocked: the plain address opens the form too.", false); return;
            case "/admin/storage/save":
                err = S.saveStore(f.getOrDefault("url", ""), f.getOrDefault("secret", "")); wake();
                flash(x, "/admin/storage", err == null ? "Saved. Responses are now sent to this link automatically." : err, err != null); return;
            case "/admin/storage/test":
                err = S.testStore(); flash(x, "/admin/storage", err == null ? "Test OK - the link accepted the message." : "Test failed: " + err, err != null); return;
            case "/admin/storage/flush": case "/admin/storage/resend": {
                if (p.endsWith("resend")) S.markAllUnsent();
                S.flush();
                int left = S.unsent();
                flash(x, "/admin/storage", left == 0 ? "All responses are stored at the link." : left + " response(s) are still pending. " + S.lastErr, left > 0); return;
            }
            case "/admin/form/save":
                S.saveCfg(f); flash(x, "/admin/form", "Form settings saved.", false); return;
            case "/admin/password":
                err = S.changePw(f.getOrDefault("cur", ""), f.getOrDefault("new", ""), f.getOrDefault("new2", ""));
                flash(x, "/admin/form", err == null ? "Password changed." : err, err != null); return;
            default: send(x, 404, HTML, loginPage("Not found."));
        }
    }

    static void csv(HttpExchange x, Map<String, String> q) throws IOException {
        StringBuilder b = new StringBuilder("\uFEFFNo,Time,Name,Register No,Year,Department,Subject Code,Subject Name\r\n");
        int fd = num(q.getOrDefault("d", "")), fs = num(q.getOrDefault("s", ""));
        String fn = "responses";
        synchronized (S) {
            if (fd >= 0) fn += "_" + S.deptName(fd);
            if (fs >= 0 && S.subj(fs) != null) fn += "_" + S.subj(fs).code;
            int n = 0;
            for (Resp r : S.resps) {
                if (fd >= 0 && r.dept != fd) continue;
                if (fs >= 0 && r.subj != fs) continue;
                Subj s = S.subj(r.subj);
                b.append(++n).append(',').append(csvCell(FMT.format(Instant.ofEpochMilli(r.ts).atZone(ZONE)))).append(',')
                 .append(csvCell(r.name)).append(',').append(csvCell(r.reg)).append(',').append(csvCell(r.year)).append(',')
                 .append(csvCell(S.deptName(r.dept))).append(',').append(csvCell(s == null ? "" : s.code)).append(',')
                 .append(csvCell(s == null ? "" : s.name)).append("\r\n");
            }
        }
        x.getResponseHeaders().set("Content-Disposition", "attachment; filename=" + fn.replaceAll("[^A-Za-z0-9_-]", "_") + ".csv");
        send(x, 200, "text/csv; charset=utf-8", b.toString());
    }
    static String csvCell(String s) {
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    // ---------------------------------------------------------------- html helpers
    static String h(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
    static String js(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': break;
                case '<': b.append("\\u003c"); break;
                default: if (c < 32) b.append(' '); else b.append(c);
            }
        }
        return b.append('"').toString();
    }
    static String head(String title, String cls) {
        return "<!DOCTYPE html><html lang=en><head><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\"><title>"
                + h(title) + "</title><style>" + CSS + "</style></head><body class=" + cls + ">";
    }
    static String layout(String active, String title, Map<String, String> q, String body) {
        StringBuilder b = new StringBuilder(head("Admin - " + title, "adm"));
        b.append("<div class=top><b>Admin Panel</b><nav>");
        String[][] nav = {{"responses", "Responses"}, {"reports", "Dept / Topic Reports"}, {"subjects", "Subjects &amp; Limits"}, {"departments", "Departments"}, {"form", "Form Settings"}, {"share", "Share Form"}, {"storage", "Storage Link"}};
        for (String[] n : nav) b.append("<a href=/admin/").append(n[0]).append(n[0].equals(active) ? " class=on" : "").append('>').append(n[1]).append("</a>");
        b.append("<a href=\"/f/" + S.cfg("shareToken") + "\" target=_blank>View form</a><a href=/admin/logout>Logout</a></nav></div><div class=wrap>");
        if (q.containsKey("m")) b.append("<div class=\"msg").append(q.containsKey("e") ? " err" : "").append("\">").append(h(q.get("m"))).append("</div>");
        return b.append(body).append("</div></body></html>").toString();
    }
    static String loginPage(String msg) {
        return head("Admin login", "adm") + "<div class=login><form class=card method=post action=/admin/login><h2>Admin login</h2>"
                + (msg == null ? "" : "<div class=\"msg err\">" + h(msg) + "</div>")
                + "<label class=q>Password</label><input class=in type=password name=pw autofocus required><p><button class=btn>Login</button></p>"
                + "<p class=mu><a href=/>Back to form</a></p></form></div></body></html>";
    }

    static final String COPY_JS = "function copyLink(id,btn){var i=document.getElementById(id);i.select();var ok=false;try{ok=document.execCommand('copy');}catch(e){}"
            + "if(navigator.clipboard){navigator.clipboard.writeText(i.value);ok=true;}var o=btn.textContent;btn.textContent=ok?'Copied!':'Press Ctrl+C';setTimeout(function(){btn.textContent=o;},2000);}";

    static String publicPage(HttpExchange x, String token) {
        String t = PUBLIC.replace("@@TOKEN@@", token);
        String bar = "";
        if (SESSIONS.contains(sid(x)))
            bar = "<div class=adminbar><b>Admin preview</b><input id=shl readonly value=\"" + h(baseUrl(x) + "/f/" + S.cfg("shareToken"))
                    + "\"><button type=button class=\"btn sm\" onclick=\"copyLink('shl',this)\">Copy link</button><a href=/admin/share>Share options</a><a href=/admin/responses>Back to admin</a></div><script>" + COPY_JS + "</script>";
        t = t.replace("@@BAR@@", bar);
        String[][] k = {{"TITLE", "title"}, {"SUB", "subtitle"}, {"COLLEGE", "college"}, {"TAG", "tagline"}, {"LNAME", "l_name"},
                {"LREG", "l_reg"}, {"LYEAR", "l_year"}, {"LDEPT", "l_dept"}, {"LSUBJ", "l_subj"}, {"BTN", "btn"}, {"CLOSED", "closedMsg"}};
        for (String[] kv : k) t = t.replace("@@" + kv[0] + "@@", h(S.cfg(kv[1])));
        return t.replace("@@CSS@@", CSS);
    }

    static String respPage(Map<String, String> q) {
        synchronized (S) {
            int fd = num(q.getOrDefault("d", "")), fs = num(q.getOrDefault("s", ""));
            String term = q.getOrDefault("q", "").trim().toLowerCase();
            StringBuilder b = new StringBuilder();
            b.append("<div class=card><div class=bar><h2>Responses <span class=mu>(").append(S.resps.size()).append(" total)</span></h2>")
             .append("<a class=\"btn sm\" href=/admin/export.csv>Download CSV</a></div>")
             .append("<form class=filters method=get action=/admin/responses><select class=in name=d><option value=''>All departments</option>");
            for (Dept d : S.depts) b.append("<option value=").append(d.id).append(d.id == fd ? " selected" : "").append('>').append(h(d.name)).append("</option>");
            b.append("</select><select class=in name=s><option value=''>All subjects</option>");
            for (Subj s : S.subjs) b.append("<option value=").append(s.id).append(s.id == fs ? " selected" : "").append('>').append(h(s.code)).append("</option>");
            b.append("</select><input class=in name=q placeholder='Search name / register no' value=\"").append(h(q.getOrDefault("q", "")))
             .append("\"><button class=\"btn sm\">Filter</button></form><div class=scroll><table><tr><th>#<th>Time<th>Name<th>Register No<th>Year<th>Department<th>Subject<th></tr>");
            int n = 0, shown = 0;
            for (Resp r : S.resps) {
                n++;
                if (fd >= 0 && r.dept != fd) continue;
                if (fs >= 0 && r.subj != fs) continue;
                if (!term.isEmpty() && !(r.name.toLowerCase().contains(term) || r.reg.toLowerCase().contains(term))) continue;
                shown++;
                Subj s = S.subj(r.subj);
                b.append("<tr><td>").append(n).append("<td>").append(FMT.format(Instant.ofEpochMilli(r.ts).atZone(ZONE))).append("<td>").append(h(r.name))
                 .append("<td>").append(h(r.reg)).append("<td>").append(h(r.year)).append("<td>").append(h(S.deptName(r.dept)))
                 .append("<td>").append(s == null ? "" : "<b>" + h(s.code) + "</b> " + h(s.name))
                 .append("<td><form method=post action=/admin/responses/delete onsubmit=\"return confirm('Delete this response?')\"><input type=hidden name=id value=")
                 .append(r.id).append("><button class=\"btn sm dng\">Delete</button></form></tr>");
            }
            if (shown == 0) b.append("<tr><td colspan=8 class=mu>No responses found.</tr>");
            return layout("responses", "Responses", q, b.append("</table></div></div>").toString());
        }
    }

    static String subjPage(Map<String, String> q) {
        synchronized (S) {
            Map<Long, Integer> cnt = S.counts();
            StringBuilder b = new StringBuilder();
            b.append("<div class=card><h2>Subjects &amp; department limits</h2><p class=mu>Type the maximum number of students allowed for each subject in each department. "
                    + "When a subject reaches its limit in a department it is disabled for that department only. Leave a box empty (or 0) to hide the subject from that department.</p>"
                    + "<form method=post action=/admin/subjects/save oninput=\"document.getElementById('dirty').hidden=false\"><button class=defbtn type=submit tabindex=-1 aria-hidden=true></button><div class=scroll><table><tr><th>Code<th>Subject name");
            for (Dept d : S.depts) b.append("<th>").append(h(d.name));
            b.append("<th></tr>");
            for (Subj s : S.subjs) {
                b.append("<tr><td><input class=\"in code\" name=code_").append(s.id).append(" value=\"").append(h(s.code)).append("\">")
                 .append("<td><input class=\"in wide\" name=name_").append(s.id).append(" value=\"").append(h(s.name)).append("\">");
                StringJoiner shown = new StringJoiner(", ");
                for (Dept d : S.depts) if (s.lim.getOrDefault(d.id, 0) > 0) shown.add(h(d.name));
                b.append(shown.length() == 0 ? "<small class=full><b>Hidden on the form - no limit set</b></small>" : "<small class=mu>Shown to: " + shown + "</small>");
                for (Dept d : S.depts) {
                    int lim = s.lim.getOrDefault(d.id, 0), used = cnt.getOrDefault(key(s.id, d.id), 0);
                    b.append("<td><input class=\"in num\" type=number min=0 max=100000 name=lim_").append(s.id).append('_').append(d.id)
                     .append(lim > 0 ? " value=" + lim : "").append("><small class=mu>").append(used).append(" filled")
                     .append(lim > 0 && used >= lim ? " <b class=full>FULL</b>" : "").append("</small>");
                }
                b.append("<td><button class=\"btn sm dng\" formaction=/admin/subjects/delete name=id value=").append(s.id)
                 .append(" onclick=\"return confirm('Delete this subject?')\">Delete</button></tr>");
            }
            if (S.subjs.isEmpty()) b.append("<tr><td colspan=20 class=mu>No subjects yet. Add one below.</tr>");
            b.append("</table></div><div class=savebar><button class=btn>Save all changes</button><span id=dirty hidden>Unsaved changes - click Save all changes.</span></div></form></div>")
             .append("<div class=card><h2>Add a subject</h2><form method=post action=/admin/subjects/add class=filters>")
             .append("<input class=in name=code placeholder='Code e.g. U24CSO12' required><input class=in name=name placeholder='Subject name' required>")
             .append("<input class=\"in num\" type=number min=0 name=lim placeholder='Limit for all depts'><button class=btn>Add subject</button></form>")
             .append("<p class=mu>The optional limit is applied to every department; you can change each one above afterwards.</p></div>");
            return layout("subjects", "Subjects & Limits", q, b.toString());
        }
    }

    static String deptPage(Map<String, String> q) {
        synchronized (S) {
            StringBuilder b = new StringBuilder("<div class=card><h2>Departments</h2><form method=post action=/admin/departments/save><button class=defbtn type=submit tabindex=-1 aria-hidden=true></button><table><tr><th>Name<th>Responses<th></tr>");
            Map<Integer, Integer> perDept = new HashMap<>();
            for (Resp r : S.resps) perDept.merge(r.dept, 1, Integer::sum);
            for (Dept d : S.depts)
                b.append("<tr><td><input class=in name=dn_").append(d.id).append(" value=\"").append(h(d.name)).append("\"><td>").append(perDept.getOrDefault(d.id, 0))
                 .append("<td><button class=\"btn sm dng\" formaction=/admin/departments/delete name=id value=").append(d.id)
                 .append(" onclick=\"return confirm('Delete this department?')\">Delete</button></tr>");
            b.append("</table><p><button class=btn>Save names</button></p></form></div><div class=card><h2>Add a department</h2>")
             .append("<form method=post action=/admin/departments/add class=filters><input class=in name=name placeholder='Department name' required><button class=btn>Add</button></form></div>");
            return layout("departments", "Departments", q, b.toString());
        }
    }

    static String formPage(Map<String, String> q) {
        synchronized (S) {
            StringBuilder b = new StringBuilder("<div class=card><h2>Form settings</h2><p class=mu>Everything the students see on the form can be edited here.</p><form method=post action=/admin/form/save>");
            String[][] fields = {{"title", "Form title"}, {"subtitle", "Sub title (academic year)"}, {"college", "College name"}, {"tagline", "College tagline / address"},
                    {"l_name", "Question 1 label (Name)"}, {"l_reg", "Question 2 label (Register No)"}, {"l_year", "Question 3 label (Year of studying)"},
                    {"l_dept", "Question 4 label (Department)"}, {"l_subj", "Question 5 label (Subject)"}, {"btn", "Submit button text"},
                    {"success", "Message after successful submit"}, {"closedMsg", "Message when form is closed"}};
            b.append("<div class=grid2>");
            for (String[] f : fields)
                b.append("<div><label class=q>").append(f[1]).append("</label><input class=in name=").append(f[0]).append(" value=\"").append(h(S.cfg(f[0]))).append("\"></div>");
            b.append("</div><p><label class=chk><input type=checkbox name=open").append(S.cfg("open").equals("true") ? " checked" : "")
             .append("> Form is open for responses</label></p><p><button class=btn>Save settings</button></p></form>")
             .append("<p class=mu>To show your college logo, put a file named <b>logo.png</b> in the data folder.</p></div>")
             .append("<div class=card><h2>Change admin password</h2><form method=post action=/admin/password class=grid2>")
             .append("<div><label class=q>Current password</label><input class=in type=password name=cur required></div><div></div>")
             .append("<div><label class=q>New password (min 6 characters)</label><input class=in type=password name=new required minlength=6></div>")
             .append("<div><label class=q>Repeat new password</label><input class=in type=password name=new2 required></div>")
             .append("<div><button class=btn>Change password</button></div></form></div>");
            return layout("form", "Form Settings", q, b.toString());
        }
    }


    static String reportTable(List<Resp> rs, boolean byTopic) {
        StringBuilder b = new StringBuilder("<div class=scroll><table><tr><th>#<th>Time<th>Name<th>Register No<th>Year<th>")
                .append(byTopic ? "Department" : "Subject").append("</tr>");
        int n = 0;
        for (Resp r : rs) {
            Subj s = S.subj(r.subj);
            b.append("<tr><td>").append(++n).append("<td>").append(FMT.format(Instant.ofEpochMilli(r.ts).atZone(ZONE))).append("<td>").append(h(r.name))
             .append("<td>").append(h(r.reg)).append("<td>").append(h(r.year)).append("<td>")
             .append(byTopic ? h(S.deptName(r.dept)) : (s == null ? "" : "<b>" + h(s.code) + "</b> " + h(s.name))).append("</tr>");
        }
        if (rs.isEmpty()) b.append("<tr><td colspan=6 class=mu>No responses yet.</tr>");
        return b.append("</table></div>").toString();
    }
    static String chip(String label, int used, int lim) {
        return "<span class=\"chip" + (lim > 0 && used >= lim ? " fl" : "") + "\"><b>" + h(label) + "</b> " + used + (lim > 0 ? " / " + lim : "") + "</span>";
    }

    static String reportsPage(Map<String, String> q) {
        synchronized (S) {
            boolean topic = q.getOrDefault("by", "dept").equals("topic");
            Map<Long, Integer> cnt = S.counts();
            StringBuilder b = new StringBuilder("<div class=card><div class=bar><h2>Reports</h2><div class=filters style=margin:0>")
                    .append("<a class=\"btn sm").append(topic ? " sec" : "").append("\" href=\"/admin/reports?by=dept\">Department-wise</a>")
                    .append("<a class=\"btn sm").append(topic ? "" : " sec").append("\" href=\"/admin/reports?by=topic\">Topic-wise</a>")
                    .append("<a class=\"btn sm sec\" href=/admin/export.csv>Download everything (CSV)</a></div></div>")
                    .append("<p class=mu style=margin:0>").append(topic ? "Each subject with the students who chose it. The numbers show filled / limit for every department."
                            : "Each department with its students. The numbers show filled / limit for every subject.").append(" CSV files open in Excel.</p></div>");
            if (!topic) {
                for (Dept d : S.depts) {
                    List<Resp> rs = new ArrayList<>();
                    for (Resp r : S.resps) if (r.dept == d.id) rs.add(r);
                    StringBuilder chips = new StringBuilder();
                    for (Subj s : S.subjs) {
                        int lim = s.lim.getOrDefault(d.id, 0), used = cnt.getOrDefault(key(s.id, d.id), 0);
                        if (lim > 0 || used > 0) chips.append(chip(s.code, used, lim));
                    }
                    if (rs.isEmpty() && chips.length() == 0) continue;
                    b.append("<div class=card><div class=bar><h2>").append(h(d.name)).append(" <span class=mu>(").append(rs.size()).append(" responses)</span></h2>")
                     .append("<a class=\"btn sm\" href=\"/admin/export.csv?d=").append(d.id).append("\">Download CSV</a></div><div class=chips>").append(chips).append("</div>")
                     .append(reportTable(rs, false)).append("</div>");
                }
            } else {
                for (Subj s : S.subjs) {
                    List<Resp> rs = new ArrayList<>();
                    for (Resp r : S.resps) if (r.subj == s.id) rs.add(r);
                    StringBuilder chips = new StringBuilder();
                    for (Dept d : S.depts) {
                        int lim = s.lim.getOrDefault(d.id, 0), used = cnt.getOrDefault(key(s.id, d.id), 0);
                        if (lim > 0 || used > 0) chips.append(chip(d.name, used, lim));
                    }
                    if (rs.isEmpty() && chips.length() == 0) continue;
                    b.append("<div class=card><div class=bar><h2>").append(h(s.code)).append(" - ").append(h(s.name)).append(" <span class=mu>(").append(rs.size()).append(" responses)</span></h2>")
                     .append("<a class=\"btn sm\" href=\"/admin/export.csv?s=").append(s.id).append("\">Download CSV</a></div><div class=chips>").append(chips).append("</div>")
                     .append(reportTable(rs, true)).append("</div>");
                }
            }
            return layout("reports", "Reports", q, b.toString());
        }
    }

    static String storagePage(Map<String, String> q) {
        synchronized (S) {
            int pending = S.unsent(), total = S.resps.size();
            boolean on = !S.cfg("storeUrl").isEmpty();
            StringBuilder b = new StringBuilder("<div class=card><h2>Storage link</h2><p class=mu>Paste the link where you also want every response to be stored. "
                    + "Each new response is sent there automatically, in addition to being kept in this admin panel. If the link is down, responses wait and are sent again every 15 seconds.</p>"
                    + "<form method=post action=/admin/storage/save><label class=q>Link (web app URL)</label><input class=in name=url value=\"").append(h(S.cfg("storeUrl")))
                    .append("\" placeholder=\"https://script.google.com/macros/s/.../exec\"><p></p><label class=q>Secret key (optional)</label><input class=in name=secret value=\"")
                    .append(h(S.cfg("storeSecret"))).append("\" placeholder=\"any word you also put inside the script\"><p><button class=btn>Save link</button></p></form></div>");
            b.append("<div class=card><h2>Status</h2>");
            if (!on) b.append("<p class=mu>No link saved. Responses are kept only in this admin panel.</p>");
            else {
                b.append("<p><b>").append(total - pending).append("</b> of <b>").append(total).append("</b> responses stored at the link. <b").append(pending > 0 ? " class=full" : "").append(">")
                 .append(pending).append("</b> pending.</p>");
                if (!S.lastOk.isEmpty()) b.append("<p class=mu>Last stored: ").append(h(S.lastOk)).append("</p>");
                if (!S.lastErr.isEmpty()) b.append("<div class=\"msg err\">").append(h(S.lastErr)).append("</div>");
                b.append("<div class=filters><form method=post action=/admin/storage/test><button class=\"btn sm sec\">Send test message</button></form>")
                 .append("<form method=post action=/admin/storage/flush><button class=\"btn sm\">Send pending now</button></form>")
                 .append("<form method=post action=/admin/storage/resend onsubmit=\"return confirm('Send ALL responses again? The Google Sheet script skips register numbers it already has.')\"><button class=\"btn sm sec\">Re-send all responses</button></form></div>");
            }
            b.append("</div><div class=card><h2>How to get the link</h2><p class=mu>A Word or Excel file link on its own cannot receive data (those files are protected by login). "
                    + "The link must be a small <b>web app</b> that adds the rows for you. Easy ways:</p>"
                    + "<h3>1. Google Sheet (free) - recommended</h3><ol><li>Open a Google Sheet, then <b>Extensions &rarr; Apps Script</b>.</li><li>Delete the sample code, paste the script below, press Save.</li>"
                    + "<li><b>Deploy &rarr; New deployment &rarr; Web app</b>. Execute as: <b>Me</b>. Who has access: <b>Anyone</b>. Deploy and allow the permissions.</li>"
                    + "<li>Copy the <b>Web app URL</b> (ends with /exec), paste it above and press Save link, then Send test message.</li></ol>"
                    + "<p class=mu>The sheet gets a tab <b>All</b>, one tab per department (Dept - CSE) and one tab per topic (Topic - U24CSO12), filled automatically. "
                    + "Use <b>File &rarr; Download &rarr; Microsoft Excel (.xlsx)</b> if you need an Excel file.</p><details><summary><b>Show the Google Sheet script</b></summary><pre>")
                    .append(h(SCRIPT_SHEET)).append("</pre></details>")
                    .append("<h3>2. Google Doc</h3><p class=mu>Same steps, but open a Google Doc, and use this script (each response is added as one line). Download as Word with File &rarr; Download &rarr; .docx.</p>")
                    .append("<details><summary><b>Show the Google Doc script</b></summary><pre>").append(h(SCRIPT_DOC)).append("</pre></details>")
                    .append("<h3>3. Microsoft Excel / Word online</h3><p class=mu>Create a Power Automate flow with the trigger <b>When an HTTP request is received</b>, then the action <b>Add a row into a table</b> (Excel) "
                    + "or <b>Create file</b> (Word/OneDrive). Paste the flow's HTTP POST URL above. The message fields are: id, time, name, reg, year, department, subjectCode, subjectName. "
                    + "Note: the HTTP trigger needs a Power Automate plan that includes it.</p><p class=mu>If someone deletes a response in this panel, the copy at the link is not removed.</p></div>");
            return layout("storage", "Storage Link", q, b.toString());
        }
    }


    static String sharePage(HttpExchange x, Map<String, String> q) {
        synchronized (S) {
            String base = baseUrl(x), url = base + "/f/" + S.cfg("shareToken"), title = S.cfg("title");
            boolean locked = S.cfg("shareLock").equals("true");
            String text = (title + " - " + url);
            StringBuilder b = new StringBuilder("<div class=card><h2>Share this form</h2><p class=mu>Send this link to the students. It opens <b>only the form</b>. "
                    + "The admin panel always needs the password and is never shared with this link.</p>"
                    + "<div class=filters><input class=in id=shl readonly value=\"").append(h(url)).append("\"><button class=btn type=button onclick=\"copyLink('shl',this)\">Copy link</button></div>")
                    .append("<div class=filters><a class=\"btn sm sec\" target=_blank href=\"").append(h(url)).append("\">Open form</a>")
                    .append("<a class=\"btn sm sec\" target=_blank href=\"https://wa.me/?text=").append(URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20")).append("\">Share on WhatsApp</a>")
                    .append("<a class=\"btn sm sec\" href=\"mailto:?subject=").append(URLEncoder.encode(title, StandardCharsets.UTF_8).replace("+", "%20"))
                    .append("&amp;body=").append(URLEncoder.encode(url, StandardCharsets.UTF_8).replace("+", "%20")).append("\">Share by email</a></div></div>");
            b.append("<div class=card><h2>Public address</h2><p class=mu>The link starts with this address. Students must be able to reach it: <b>localhost</b> works only on this computer. "
                    + "If you run the app on a college PC, use that PC's network address; if it is hosted online, use the website address.</p>")
                    .append("<form method=post action=/admin/share/base class=filters><input class=in name=url value=\"").append(h(S.cfg("baseUrl")))
                    .append("\" placeholder=\"e.g. http://192.168.1.10:8080  or  https://yourcollege-form.onrender.com\"><button class=btn>Save address</button></form>");
            String host = base.replaceFirst("^https?://", "");
            if (S.cfg("baseUrl").isEmpty() && (host.startsWith("localhost") || host.startsWith("127."))) {
                List<String> lan = lanUrls(x.getLocalAddress().getPort());
                if (!lan.isEmpty()) {
                    b.append("<p class=mu>This computer's network address (for students on the same Wi-Fi / LAN):</p><div class=filters>");
                    for (String u : lan)
                        b.append("<form method=post action=/admin/share/base><input type=hidden name=url value=\"").append(h(u)).append("\"><button class=\"btn sm sec\">Use ").append(h(u)).append("</button></form>");
                    b.append("</div>");
                }
            }
            b.append("</div><div class=card><h2>Link control</h2><form method=post action=/admin/share/lock><label class=chk><input type=checkbox name=lock").append(locked ? " checked" : "")
                    .append("> Open the form only through this share link</label><p class=mu>When ticked, the plain address (without /f/...) shows a \"use the form link\" page and the form data is not served without the link.</p>"
                            + "<button class=\"btn sm\">Save</button></form><hr style=\"border:0;border-top:1px solid var(--line);margin:18px 0\">"
                            + "<form method=post action=/admin/share/regen onsubmit=\"return confirm('Generate a new link? The old link will stop working.')\"><button class=\"btn sm dng\">Generate a new link</button>"
                            + "<span class=mu> The old link stops working. Use this if the link was shared with the wrong people.</span></form></div><script>").append(COPY_JS).append("</script>");
            return layout("share", "Share Form", q, b.toString());
        }
    }

    static long key(int subj, int dept) { return (long) subj * 1_000_000L + dept; }

    // ---------------------------------------------------------------- data model + storage
    static class Dept { int id; String name; }
    static class Subj { int id; String code, name; Map<Integer, Integer> lim = new HashMap<>(); }
    static class Resp { int id; long ts; String name, reg, year; int dept, subj; boolean sent; }

    static class Store {
        static final Map<String, String> DEF = new LinkedHashMap<>();
        static {
            DEF.put("title", "Open Elective Willing Form");
            DEF.put("subtitle", "Academic Year 2026 - 2027 (Even Semester)");
            DEF.put("college", "Selvam College of Technology");
            DEF.put("tagline", "An Autonomous Institution | Salem Road (NH 44), Namakkal - 637 003, Tamil Nadu");
            DEF.put("l_name", "Name");
            DEF.put("l_reg", "Register No");
            DEF.put("l_year", "Year of Studying");
            DEF.put("l_dept", "Department");
            DEF.put("l_subj", "Select your Willing Open Elective Subject from the below list");
            DEF.put("btn", "Submit");
            DEF.put("success", "Your response has been recorded. Thank you!");
            DEF.put("closedMsg", "This form is currently closed.");
            DEF.put("open", "true");
        }
        final Path dir;
        final Properties cfg = new Properties();
        final List<Dept> depts = new ArrayList<>();
        final List<Subj> subjs = new ArrayList<>();
        final List<Resp> resps = new ArrayList<>();
        int nextId = 1;

        Store(Path dir) throws IOException {
            this.dir = dir;
            Files.createDirectories(dir);
            if (Files.exists(dir.resolve("config.properties"))) load(); else seed();
            if (cfg.getProperty("shareToken", "").isEmpty()) { cfg.setProperty("shareToken", newToken()); persist(); }
        }
        static String newToken() { byte[] r = new byte[6]; RND.nextBytes(r); return HexFormat.of().formatHex(r); }
        synchronized void regenToken() { cfg.setProperty("shareToken", newToken()); persist(); }
        synchronized void setLock(boolean on) { cfg.setProperty("shareLock", on ? "true" : "false"); persist(); }
        synchronized String setBase(String url) {
            url = clean(url, 200);
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            if (!url.isEmpty() && !(url.startsWith("http://") || url.startsWith("https://"))) return "The address must start with http:// or https://";
            cfg.setProperty("baseUrl", url); persist(); return null;
        }

        synchronized String cfg(String k) { return cfg.getProperty(k, DEF.getOrDefault(k, "")); }

        void seed() throws IOException {
            String pw = System.getenv().getOrDefault("ADMIN_PASSWORD", "admin123");
            setPw(pw);
            for (String d : new String[]{"CSE", "CIVIL", "Biotech", "BME", "AIDS", "IT", "ECE", "EEE", "Mech"}) {
                Dept x = new Dept(); x.id = nextId++; x.name = d; depts.add(x);
            }
            String[][] sj = {{"U24CSO12", "DIGITAL MARKETING"}, {"U24IT011", "INDUSTRIAL INTERNET OF THINGS"}, {"U24ADO11", "DATA SCIENCE FUNDAMENTALS"},
                    {"U24BMO11", "PHARMACEUTICAL NANOTECHNOLOGY"}, {"U24BT014", "FOOD SCIENCE AND NUTRITION"}, {"U24EEO16", "BATTERIES AND MANAGEMENT SYSTEM"},
                    {"U24ME016", "MAINTENANCE ENGINEERING"}, {"U24ECO16", "RADAR TECHNOLOGIES"}};
            for (String[] s : sj) {
                Subj x = new Subj(); x.id = nextId++; x.code = s[0]; x.name = s[1];
                subjs.add(x);
            }
            save();
        }

        void setPw(String pw) {
            byte[] r = new byte[16]; RND.nextBytes(r);
            String salt = HexFormat.of().formatHex(r);
            cfg.setProperty("salt", salt);
            cfg.setProperty("pw", hash(salt, pw));
        }
        static String hash(String salt, String pw) {
            try {
                var spec = new javax.crypto.spec.PBEKeySpec(pw.toCharArray(), salt.getBytes(StandardCharsets.UTF_8), 60000, 256);
                return HexFormat.of().formatHex(javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
            } catch (Exception e) { throw new RuntimeException(e); }
        }
        boolean checkPw(String pw) {
            String salt, want;
            synchronized (this) { salt = cfg.getProperty("salt", ""); want = cfg.getProperty("pw", ""); }
            return java.security.MessageDigest.isEqual(hash(salt, pw).getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8));
        }
        synchronized String changePw(String cur, String n, String n2) {
            if (!checkPw(cur)) return "Current password is wrong.";
            if (n.length() < 6) return "New password must be at least 6 characters.";
            if (!n.equals(n2)) return "New passwords do not match.";
            setPw(n); persist();
            return null;
        }

        // ---- file format helpers
        static String esc(String s) { return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", ""); }
        static String unesc(String s) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\\' && i + 1 < s.length()) { char d = s.charAt(++i); b.append(d == 't' ? '\t' : d == 'n' ? '\n' : d); }
                else b.append(c);
            }
            return b.toString();
        }
        void load() throws IOException {
            try (Reader r = Files.newBufferedReader(dir.resolve("config.properties"), StandardCharsets.UTF_8)) { cfg.load(r); }
            for (String l : lines("departments.tsv")) {
                String[] p = l.split("\t", -1); Dept d = new Dept(); d.id = Integer.parseInt(p[0]); d.name = unesc(p[1]); depts.add(d); nextId = Math.max(nextId, d.id + 1);
            }
            for (String l : lines("subjects.tsv")) {
                String[] p = l.split("\t", -1); Subj s = new Subj(); s.id = Integer.parseInt(p[0]); s.code = unesc(p[1]); s.name = unesc(p[2]);
                if (p.length > 3 && !p[3].isEmpty()) for (String kv : p[3].split(",")) { String[] a = kv.split(":"); s.lim.put(Integer.parseInt(a[0]), Integer.parseInt(a[1])); }
                subjs.add(s); nextId = Math.max(nextId, s.id + 1);
            }
            for (String l : lines("responses.tsv")) {
                String[] p = l.split("\t", -1); Resp r = new Resp(); r.id = Integer.parseInt(p[0]); r.ts = Long.parseLong(p[1]); r.name = unesc(p[2]); r.reg = unesc(p[3]);
                r.year = unesc(p[4]); r.dept = Integer.parseInt(p[5]); r.subj = Integer.parseInt(p[6]); r.sent = p.length > 7 && p[7].equals("1"); resps.add(r); nextId = Math.max(nextId, r.id + 1);
            }
        }
        List<String> lines(String f) throws IOException {
            Path p = dir.resolve(f);
            List<String> out = new ArrayList<>();
            if (Files.exists(p)) for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) if (!l.isBlank()) out.add(l);
            return out;
        }
        void save() throws IOException {
            StringBuilder cf = new StringBuilder();
            StringWriter sw = new StringWriter();
            cfg.store(sw, "Open Elective form settings");
            write("config.properties", sw.toString());
            StringBuilder b = new StringBuilder();
            for (Dept d : depts) b.append(d.id).append('\t').append(esc(d.name)).append('\n');
            write("departments.tsv", b.toString());
            b.setLength(0);
            for (Subj s : subjs) {
                StringJoiner j = new StringJoiner(",");
                for (var e : s.lim.entrySet()) j.add(e.getKey() + ":" + e.getValue());
                b.append(s.id).append('\t').append(esc(s.code)).append('\t').append(esc(s.name)).append('\t').append(j).append('\n');
            }
            write("subjects.tsv", b.toString());
            b.setLength(0);
            for (Resp r : resps)
                b.append(r.id).append('\t').append(r.ts).append('\t').append(esc(r.name)).append('\t').append(esc(r.reg)).append('\t').append(esc(r.year))
                 .append('\t').append(r.dept).append('\t').append(r.subj).append('\t').append(r.sent ? '1' : '0').append('\n');
            write("responses.tsv", b.toString());
        }
        void write(String f, String content) throws IOException {
            Path tmp = dir.resolve(f + ".tmp"), dst = dir.resolve(f);
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try { Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING); }
        }
        void persist() { try { save(); } catch (IOException e) { throw new UncheckedIOException(e); } }

        // ---- lookups
        Subj subj(int id) { for (Subj s : subjs) if (s.id == id) return s; return null; }
        Dept dept(int id) { for (Dept d : depts) if (d.id == id) return d; return null; }
        String deptName(int id) { Dept d = dept(id); return d == null ? "?" : d.name; }
        Map<Long, Integer> counts() {
            Map<Long, Integer> m = new HashMap<>();
            for (Resp r : resps) m.merge(key(r.subj, r.dept), 1, Integer::sum);
            return m;
        }
        static String norm(String s) { return s.replaceAll("\\s+", "").toUpperCase(); }
        static String clean(String s, int max) {
            if (s == null) return "";
            s = s.replaceAll("\\p{Cntrl}", " ").trim();
            return s.length() > max ? s.substring(0, max) : s;
        }

        // ---- student submit (the limit check and the save happen together under one lock)
        synchronized String submit(String name, String reg, String year, int deptId, int subjId) {
            if (!cfg("open").equals("true")) return cfg("closedMsg");
            name = clean(name, 100); reg = clean(reg, 40); year = clean(year, 30);
            if (name.isEmpty() || reg.isEmpty() || year.isEmpty()) return "Please fill in all the fields.";
            Dept d = dept(deptId); Subj s = subj(subjId);
            if (d == null) return "Please select your department.";
            if (s == null) return "Please select a subject.";
            int limit = s.lim.getOrDefault(d.id, 0);
            if (limit <= 0) return "This subject is not open for the " + d.name + " department.";
            for (Resp r : resps) if (norm(r.reg).equals(norm(reg))) return "This register number has already submitted a response.";
            int used = counts().getOrDefault(key(s.id, d.id), 0);
            if (used >= limit) return "Sorry, " + s.code + " is already full for the " + d.name + " department. Please choose another subject.";
            Resp r = new Resp(); r.id = nextId++; r.ts = System.currentTimeMillis(); r.name = name; r.reg = reg; r.year = year; r.dept = d.id; r.subj = s.id;
            resps.add(r);
            try { save(); } catch (IOException e) { resps.remove(r); return "Could not save your response. Please try again."; }
            return null;
        }

        synchronized String availJson() {
            Map<Long, Integer> cnt = counts();
            StringBuilder b = new StringBuilder("{\"open\":").append(cfg("open").equals("true")).append(",\"depts\":[");
            boolean firstDept = true;
            for (Dept d : depts) {
                boolean offered = false;
                for (Subj s : subjs) if (s.lim.getOrDefault(d.id, 0) > 0) { offered = true; break; }
                if (!offered) continue;   // students only see departments the admin has set limits for
                b.append(firstDept ? "" : ",").append("{\"id\":").append(d.id).append(",\"name\":").append(js(d.name)).append('}');
                firstDept = false;
            }
            b.append("],\"subjects\":[");
            for (int i = 0; i < subjs.size(); i++) {
                Subj s = subjs.get(i);
                b.append(i > 0 ? "," : "").append("{\"id\":").append(s.id).append(",\"code\":").append(js(s.code)).append(",\"name\":").append(js(s.name)).append(",\"avail\":{");
                boolean first = true;
                for (Dept d : depts) {
                    int lim = s.lim.getOrDefault(d.id, 0);
                    if (lim <= 0) continue;
                    b.append(first ? "" : ",").append('"').append(d.id).append("\":{\"limit\":").append(lim).append(",\"left\":").append(lim - cnt.getOrDefault(key(s.id, d.id), 0)).append('}');
                    first = false;
                }
                b.append("}}");
            }
            return b.append("]}").toString();
        }

        // ---- storage link (Google Sheet / Doc web app, Power Automate, any webhook)
        volatile String lastErr = "", lastOk = "";
        synchronized int unsent() { int n = 0; for (Resp r : resps) if (!r.sent) n++; return n; }
        synchronized String saveStore(String url, String secret) {
            url = clean(url, 1000); secret = clean(secret, 100);
            if (!url.isEmpty() && !(url.startsWith("https://") || url.startsWith("http://"))) return "The link must start with https://";
            boolean changed = !url.equals(cfg("storeUrl"));
            cfg.setProperty("storeUrl", url); cfg.setProperty("storeSecret", secret);
            if (changed) for (Resp r : resps) r.sent = false;   // a new link gets every response again
            lastErr = ""; persist(); return null;
        }
        synchronized void markAllUnsent() { for (Resp r : resps) r.sent = false; persist(); }
        String testStore() {
            String url, secret;
            synchronized (this) { url = cfg("storeUrl"); secret = cfg("storeSecret"); }
            if (url.isEmpty()) return "No link is saved yet.";
            String err = post(url, "{\"test\":true,\"secret\":" + js(secret) + "}");
            lastErr = err == null ? "" : err;
            return err;
        }
        String payload(Resp r) {
            Subj s = subj(r.subj);
            return "{\"id\":" + r.id + ",\"time\":" + js(FMT.format(Instant.ofEpochMilli(r.ts).atZone(ZONE))) + ",\"name\":" + js(r.name) + ",\"reg\":" + js(r.reg)
                    + ",\"year\":" + js(r.year) + ",\"department\":" + js(deptName(r.dept)) + ",\"subjectCode\":" + js(s == null ? "" : s.code)
                    + ",\"subjectName\":" + js(s == null ? "" : s.name) + ",\"formTitle\":" + js(cfg("title")) + ",\"secret\":" + js(cfg("storeSecret")) + "}";
        }
        /** Sends every response that is not stored yet, oldest first. Stops at the first failure and tries again later. */
        void flush() {
            while (true) {
                String url, json; Resp r = null;
                synchronized (this) {
                    url = cfg("storeUrl");
                    if (url.isEmpty()) return;
                    for (Resp x : resps) if (!x.sent) { r = x; break; }
                    if (r == null) return;
                    json = payload(r);
                }
                String err = post(url, json);
                synchronized (this) {
                    if (!url.equals(cfg("storeUrl"))) continue;
                    if (err != null) { lastErr = err; return; }
                    r.sent = true; lastErr = ""; lastOk = FMT.format(Instant.now().atZone(ZONE));
                    persist();
                }
            }
        }

        // ---- admin edits
        synchronized void delResp(int id) { if (resps.removeIf(r -> r.id == id)) persist(); }
        synchronized void saveCfg(Map<String, String> f) {
            for (String k : DEF.keySet()) if (!k.equals("open") && f.containsKey(k)) { String v = clean(f.get(k), 300); if (!v.isEmpty()) cfg.setProperty(k, v); }
            cfg.setProperty("open", f.containsKey("open") ? "true" : "false");
            persist();
        }
        boolean dup(String name, int exceptId) { for (Dept d : depts) if (d.id != exceptId && d.name.equalsIgnoreCase(name)) return true; return false; }
        synchronized String addDept(String name) {
            name = clean(name, 40);
            if (name.isEmpty()) return "Enter a department name.";
            if (dup(name, -1)) return "That department already exists.";
            Dept d = new Dept(); d.id = nextId++; d.name = name; depts.add(d); persist(); return null;
        }
        synchronized String saveDepts(Map<String, String> f) {
            for (Dept d : depts) {
                String n = clean(f.get("dn_" + d.id), 40);
                if (n.isEmpty()) continue;
                if (dup(n, d.id)) return "Two departments cannot have the same name: " + n;
            }
            for (Dept d : depts) { String n = clean(f.get("dn_" + d.id), 40); if (!n.isEmpty()) d.name = n; }
            persist(); return null;
        }
        synchronized String delDept(int id) {
            long n = resps.stream().filter(r -> r.dept == id).count();
            if (n > 0) return "Cannot delete: " + n + " response(s) belong to this department. Delete or export them first.";
            depts.removeIf(d -> d.id == id);
            for (Subj s : subjs) s.lim.remove(id);
            persist(); return null;
        }
        synchronized String addSubj(String code, String name, int lim) {
            code = clean(code, 30); name = clean(name, 120);
            if (code.isEmpty() || name.isEmpty()) return "Enter both a code and a name.";
            Subj s = new Subj(); s.id = nextId++; s.code = code; s.name = name;
            if (lim > 0) for (Dept d : depts) s.lim.put(d.id, Math.min(lim, 100000));
            subjs.add(s); persist(); return null;
        }
        synchronized void saveSubjs(Map<String, String> f) {
            for (Subj s : subjs) {
                String c = clean(f.get("code_" + s.id), 30), n = clean(f.get("name_" + s.id), 120);
                if (!c.isEmpty()) s.code = c;
                if (!n.isEmpty()) s.name = n;
                for (Dept d : depts) {
                    int v = num(f.getOrDefault("lim_" + s.id + "_" + d.id, ""));
                    if (v > 0) s.lim.put(d.id, Math.min(v, 100000)); else s.lim.remove(d.id);
                }
            }
            persist();
        }
        synchronized String delSubj(int id) {
            long n = resps.stream().filter(r -> r.subj == id).count();
            if (n > 0) return "Cannot delete: " + n + " response(s) chose this subject. Delete or export them first (or set its limits to empty to hide it).";
            subjs.removeIf(s -> s.id == id); persist(); return null;
        }
    }

    // ---------------------------------------------------------------- front-end

    static final String SCRIPT_SHEET = """
// Google Sheet: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty
const HEAD = ['Time', 'Name', 'Register No', 'Year', 'Department', 'Subject Code', 'Subject Name'];

function doPost(e) {
  const lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    const d = JSON.parse(e.postData.contents);
    if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
    if (d.test) return ContentService.createTextOutput('ok (test)');
    const ss = SpreadsheetApp.getActiveSpreadsheet();
    const all = tab(ss, 'All');
    if (all.createTextFinder(d.reg).matchEntireCell(true).findNext()) return ContentService.createTextOutput('ok (already stored)');
    const row = [d.time, d.name, d.reg, d.year, d.department, d.subjectCode, d.subjectName];
    [all, tab(ss, 'Dept - ' + d.department), tab(ss, 'Topic - ' + d.subjectCode)].forEach(function (s) { s.appendRow(row); });
    return ContentService.createTextOutput('ok');
  } finally {
    lock.releaseLock();
  }
}

function tab(ss, name) {
  name = name.replace(/[^A-Za-z0-9 _-]/g, ' ').substring(0, 99);
  let s = ss.getSheetByName(name);
  if (!s) {
    s = ss.insertSheet(name);
    s.getRange('C:C').setNumberFormat('@');   // keep register numbers as text
    s.appendRow(HEAD);
    s.setFrozenRows(1);
  }
  return s;
}
""";
    static final String SCRIPT_DOC = """
// Google Doc: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty

function doPost(e) {
  const d = JSON.parse(e.postData.contents);
  if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
  if (d.test) return ContentService.createTextOutput('ok (test)');
  DocumentApp.getActiveDocument().getBody().appendParagraph(
    d.time + ' | ' + d.name + ' | ' + d.reg + ' | Year ' + d.year + ' | ' + d.department + ' | ' + d.subjectCode + ' - ' + d.subjectName);
  return ContentService.createTextOutput('ok');
}
""";

    static final String CSS = """
:root{--g:#12b76a;--ink:#10241a;--mu:#5b7467;--line:#d6e6dc}
*{box-sizing:border-box}
body{margin:0;font:16px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--ink)}
h2{margin:0 0 10px;font-size:22px}
a{color:#0b7a45}
.mu,.mu a{color:var(--mu)}
.card{background:#fff;border:1px solid var(--line);border-radius:16px;padding:22px;margin-bottom:14px;box-shadow:0 6px 24px rgba(16,36,26,.06)}
.in{width:100%;padding:11px 13px;border:1.5px solid var(--line);border-radius:10px;font:inherit;background:#fff;color:var(--ink)}
.in:focus{outline:none;border-color:var(--g);box-shadow:0 0 0 3px rgba(18,183,106,.2)}
.q{display:block;font-weight:700;margin-bottom:8px}
.req{color:#d92d20}
.btn{background:linear-gradient(135deg,#12b76a,#0e9f5b);color:#fff;border:0;border-radius:10px;padding:12px 24px;font:inherit;font-weight:700;cursor:pointer;text-decoration:none;display:inline-block;transition:transform .15s,box-shadow .15s}
.btn:hover{transform:translateY(-2px);box-shadow:0 8px 18px rgba(18,183,106,.35)}
.btn:disabled{opacity:.6;cursor:wait;transform:none}
.btn.sm{padding:7px 14px;font-size:14px}
.btn.dng{background:#d92d20}
.btn.sec{background:#fff;color:var(--ink);border:1.5px solid var(--line)}
.msg{padding:11px 15px;border-radius:10px;background:#e5fbef;border:1px solid #9be0bd;margin-bottom:14px}
.msg.err{background:#fde8e8;border-color:#f1a7a7}
.full{color:#b4121b}
/* student form */
body.pub{background:linear-gradient(160deg,#d3f9e3,#e7f4ff 60%,#f1e9ff);min-height:100vh}
.col{max-width:720px;margin:0 auto;padding:22px 14px 60px}
.brand{text-align:center;margin-bottom:14px}
.brand img{max-width:100%;max-height:120px}
.brand h1{margin:6px 0 2px;font-size:26px;color:#c8102e}
.brand p{margin:0;color:var(--mu);font-size:14px}
.hd{border-top:10px solid var(--g)}
.hd h2{font-size:30px;margin-bottom:4px}
.fld{margin-bottom:20px}
.dgrid{display:grid;grid-template-columns:repeat(auto-fill,minmax(130px,1fr));gap:8px}
.tile{display:flex;gap:10px;align-items:center;border:1.5px solid var(--line);border-radius:12px;padding:11px 13px;cursor:pointer;transition:.15s;background:#fff}
.tile:hover{border-color:var(--g);background:#f3fff8}
.tile:has(input:checked){border-color:var(--g);background:#e5fbef;box-shadow:0 0 0 3px rgba(18,183,106,.18)}
.tile input{accent-color:var(--g);width:18px;height:18px;flex-shrink:0;margin:0}
.tile .t{flex:1}
.tile em{font-style:normal;font-size:12.5px;font-weight:700;border-radius:99px;padding:2px 10px;white-space:nowrap}
.tile em.left{background:#e5fbef;color:#0b7a45}
.tile em.full{background:#fde8e8;color:#b4121b}
.tile.off{opacity:.55;cursor:not-allowed;background:#f1f1f1}
.tile.off:hover{border-color:var(--line);background:#f1f1f1}
#subjs .tile{margin:8px 0}
.hint{color:var(--mu);margin:0}
#err{color:#d92d20;font-weight:600;margin:0 0 12px;min-height:1px}
.ok{text-align:center}.ok .tick{font-size:52px}
[hidden]{display:none!important}
/* admin */
body.adm{background:#f3f7f5}
.top{background:#0f3d28;color:#fff;display:flex;gap:16px;align-items:center;padding:12px 20px;flex-wrap:wrap}
.top nav{display:flex;gap:4px;flex-wrap:wrap;margin-left:auto}
.top a{color:#cfeedd;padding:6px 12px;border-radius:8px;text-decoration:none;font-size:15px}
.top a:hover,.top a.on{background:rgba(255,255,255,.16);color:#fff}
.wrap{max-width:1250px;margin:0 auto;padding:20px 16px 60px}
.login{max-width:380px;margin:12vh auto;padding:0 14px}
.scroll{overflow-x:auto}
table{border-collapse:collapse;width:100%;font-size:14.5px}
th,td{padding:8px 10px;border-bottom:1px solid var(--line);text-align:left;vertical-align:middle}
th{background:#f0f7f3;font-size:12.5px;text-transform:uppercase;letter-spacing:.04em;color:var(--mu);white-space:nowrap}
td small{display:block;font-size:12px;color:var(--mu);margin-top:2px}
.bar{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:10px}
.filters{display:flex;gap:10px;flex-wrap:wrap;margin-bottom:14px}
.filters .in{flex:1;min-width:150px;width:auto}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:14px}
@media(max-width:700px){.grid2{grid-template-columns:1fr}}
input.num{width:84px!important;min-width:0!important;flex:none!important}
input.code{min-width:120px}input.wide{min-width:240px}
.chk{display:flex;gap:8px;align-items:center;font-weight:600}
.chips{display:flex;flex-wrap:wrap;gap:8px;margin:0 0 12px}
.chip{background:#eef7f2;border:1px solid var(--line);border-radius:99px;padding:3px 12px;font-size:13.5px}
.chip.fl{background:#fde8e8;border-color:#f1a7a7}
pre{background:#10241a;color:#d8ffe9;padding:14px;border-radius:10px;overflow:auto;font-size:13px}
details{margin:8px 0}summary{cursor:pointer}
.adminbar{display:flex;gap:10px;align-items:center;flex-wrap:wrap;background:#0f3d28;color:#fff;padding:8px 14px;font-size:14px}
.adminbar input{flex:1;min-width:200px;padding:6px 10px;border-radius:8px;border:0;font:inherit}
.adminbar a{color:#cfeedd}
.defbtn{position:absolute;left:-9999px;width:1px;height:1px;opacity:0}
.savebar{position:sticky;bottom:0;background:#fff;border-top:1px solid var(--line);padding:12px 0;margin-top:10px;display:flex;gap:14px;align-items:center}
#dirty{color:#b54708;font-weight:700}
""";

    static final String PUBLIC = """
<!DOCTYPE html><html lang=en><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>@@TITLE@@</title><style>@@CSS@@</style></head><body class=pub>@@BAR@@<div class=col>
<div class=brand><img src=/logo.png alt="" onerror="this.remove()"><h1>@@COLLEGE@@</h1><p>@@TAG@@</p></div>
<div class="card hd"><h2>@@TITLE@@</h2><div class=mu>@@SUB@@</div></div>
<div id=closed class=card hidden><h2>@@CLOSED@@</h2></div>
<div id=done class="card ok" hidden><div class=tick>&#9989;</div><h2 id=donemsg></h2><p><button class="btn sec" onclick="location.reload()">Submit another response</button></p></div>
<form id=f autocomplete=off>
<div id=formwrap>
<div class=card><div class=fld><label class=q for=name>@@LNAME@@ <span class=req>*</span></label><input class=in id=name name=name required maxlength=100 placeholder="Your answer"></div>
<div class=fld><label class=q for=reg>@@LREG@@ <span class=req>*</span></label><input class=in id=reg name=reg required maxlength=40 placeholder="Your answer"></div>
<div class=fld style="margin:0"><label class=q for=year>@@LYEAR@@ <span class=req>*</span></label><input class=in id=year name=year required maxlength=30 placeholder="Your answer"></div></div>
<div class=card><label class=q>@@LDEPT@@ <span class=req>*</span></label><div id=depts class=dgrid><p class=hint>Loading...</p></div></div>
<div class=card><label class=q>@@LSUBJ@@ <span class=req>*</span></label><div id=subjs><p class=hint>Please choose your department first.</p></div></div>
<p id=err role=alert></p>
<p><button class=btn id=go type=submit>@@BTN@@</button></p>
</div></form></div>
<script>
const $=s=>document.querySelector(s);
const TOKEN="@@TOKEN@@";
let data=null,dept=null,sig='';
function esc(s){return String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
async function load(){
  try{const r=await fetch('/api/avail?t='+encodeURIComponent(TOKEN),{cache:'no-store'});data=await r.json();}catch(e){return;}
  if(!data.open){$('#formwrap').hidden=true;$('#closed').hidden=false;return;}
  $('#closed').hidden=true;
  const s=JSON.stringify(data.depts);
  if(s!==sig){sig=s;
    if(!data.depts.some(d=>String(d.id)===dept))dept=null;
    $('#depts').innerHTML=!data.depts.length?'<p class=hint>No electives have been opened yet. Please check back later.</p>':data.depts.map(d=>'<label class=tile><input type=radio name=dept value="'+d.id+'"'+(String(d.id)===dept?' checked':'')+'><span class=t>'+esc(d.name)+'</span></label>').join('');}
  render();
}
function render(){
  const box=$('#subjs');
  const chk=document.querySelector('input[name=dept]:checked');dept=chk?chk.value:null;
  if(!dept){box.innerHTML='<p class=hint>Please select your department in the box above. The subjects open for your department will appear here.</p>';return;}
  const cur=document.querySelector('input[name=subj]:checked');const sel=cur?cur.value:null;
  let html='',n=0;
  data.subjects.forEach(s=>{const a=s.avail[dept];if(!a)return;n++;const full=a.left<=0;
    html+='<label class="tile'+(full?' off':'')+'"><input type=radio name=subj value="'+s.id+'"'+(full?' disabled':'')+(sel===String(s.id)&&!full?' checked':'')+'><span class=t><b>'+esc(s.code)+'</b> - '+esc(s.name)+'</span><em class="'+(full?'full':'left')+'">'+(full?'Full':a.left+' left')+'</em></label>';});
  box.innerHTML=n?html:'<p class=hint>No subjects are open for this department yet.</p>';
}
$('#depts').addEventListener('change',e=>{if(e.target.name==='dept'){dept=e.target.value;render();}});
$('#f').addEventListener('submit',async e=>{
  e.preventDefault();const err=$('#err');err.textContent='';
  const fd=new FormData(e.target);
  const chk=document.querySelector('input[name=dept]:checked');dept=chk?chk.value:null;
  if(!dept){err.textContent='Please select your department.';return;}
  if(!fd.get('subj')){err.textContent='Please select a subject.';return;}
  const btn=$('#go');btn.disabled=true;
  try{
    const r=await fetch('/api/submit?t='+encodeURIComponent(TOKEN),{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},
      body:new URLSearchParams({name:fd.get('name'),reg:fd.get('reg'),year:fd.get('year'),dept:dept,subj:fd.get('subj')})});
    const j=await r.json();
    if(j.ok){$('#formwrap').hidden=true;$('#done').hidden=false;$('#donemsg').textContent=j.msg;window.scrollTo({top:0,behavior:'smooth'});}
    else{err.textContent=j.msg;await load();}
  }catch(x){err.textContent='Network error. Please try again.';}
  btn.disabled=false;
});
load();setInterval(load,8000);
</script></body></html>
""";
}
