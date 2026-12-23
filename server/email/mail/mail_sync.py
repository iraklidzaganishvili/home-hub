#!/usr/bin/env python3
"""Copy Gmail into one SQLite database. Gmail is only read: nothing is moved, labelled or marked as read.

  mail_sync.py run        check every minute, forever (systemd: mail-sync.service)
  mail_sync.py once       one check
  mail_sync.py backfill   import everything older than the first check (safe to stop and rerun)
  mail_sync.py status     last check, counts, last error (JSON)

Other mailboxes can be forwarded into this Gmail; `mailbox` says which address an email was for (MAIL_OWN). Gmail takes some
forwarded mail for spam, so its Spam folder is checked too, for mail to those addresses only.
Env: GMAIL_IMAP_USER, GMAIL_IMAP_PASSWORD, MAIL_DB (default ../data/mail.db),
MAIL_OWN = the forwarded addresses, e.g. "School=me@school.example,Work=me@work.example".

MAIL_EXTRA=<name> = a secondary mailbox: its own database
../data/mail-extra/<name>.db, which the app, the labeler and the phone alerts never open.
Checked every 5 minutes, Spam left out, older mail imported by `run` itself.
"""
import email, email.policy, imaplib, json, os, re, sqlite3, sys, time
from datetime import datetime, timezone
from html.parser import HTMLParser

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EXTRA = os.environ.get("MAIL_EXTRA")
DB = os.environ.get("MAIL_DB") or os.path.join(ROOT, "data", *(("mail-extra", EXTRA + ".db") if EXTRA else ("mail.db",)))
FOLDER = '"[Gmail]/All Mail"'      # archived and filtered mail too; Gmail keeps Spam and Trash out of it
SPAM = '"[Gmail]/Spam"'
START = "07-Dec-2026"              # the first check begins here; older mail is the backfill
EVERY_S = 300 if EXTRA else 60
MAX_BYTES = 8_000_000              # of one raw email; the text comes before the attachments
MAX_BODY = 200_000                 # characters kept


def own(spec):
    """"School=me@school.example" -> [("School", pattern)]. Also matches the address as a forwarder rewrites it (me+x@, SRS)."""
    out = []
    for name, address in (part.strip().split("=", 1) for part in spec.split(",") if part.strip()):
        user, domain = address.strip().split("@", 1)
        out.append((name, re.compile(rf"(?<![\w.-]){re.escape(user)}(?:\+[^\s@<>]*)?@(?:[\w-]+\.)*{re.escape(domain)}", re.I)))
    return out


OWN = own(os.environ.get("MAIL_OWN", ""))

SCHEMA = """
CREATE TABLE IF NOT EXISTS mail (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  key TEXT NOT NULL UNIQUE,          -- gm:<Gmail message id>
  uid INTEGER, message_id TEXT,
  received_at TEXT NOT NULL, saved_at TEXT NOT NULL,
  mailbox TEXT NOT NULL, sender TEXT, recipient TEXT, subject TEXT,
  body TEXT NOT NULL DEFAULT '', links TEXT NOT NULL DEFAULT '[]', attachments TEXT NOT NULL DEFAULT '[]',
  backlog INTEGER NOT NULL DEFAULT 0, -- 1 = imported history, not labelled by the AI
  level TEXT, category TEXT, summary TEXT, deadline TEXT,
  labeled_at TEXT, label_tries INTEGER NOT NULL DEFAULT 0, label_error TEXT);
CREATE INDEX IF NOT EXISTS mail_received ON mail(received_at);
CREATE INDEX IF NOT EXISTS mail_message_id ON mail(message_id);
CREATE INDEX IF NOT EXISTS mail_todo ON mail(id) WHERE level IS NULL AND backlog = 0;
CREATE TABLE IF NOT EXISTS state (name TEXT PRIMARY KEY, value TEXT);
CREATE VIRTUAL TABLE IF NOT EXISTS mail_fts USING fts5(
  sender, recipient, subject, summary, body, content='mail', content_rowid='id', tokenize='unicode61 remove_diacritics 2');
CREATE TRIGGER IF NOT EXISTS mail_ai AFTER INSERT ON mail BEGIN
  INSERT INTO mail_fts(rowid, sender, recipient, subject, summary, body)
  VALUES (new.id, new.sender, new.recipient, new.subject, new.summary, new.body); END;
CREATE TRIGGER IF NOT EXISTS mail_ad AFTER DELETE ON mail BEGIN
  INSERT INTO mail_fts(mail_fts, rowid, sender, recipient, subject, summary, body)
  VALUES ('delete', old.id, old.sender, old.recipient, old.subject, old.summary, old.body); END;
CREATE TRIGGER IF NOT EXISTS mail_au AFTER UPDATE OF sender, recipient, subject, summary, body ON mail BEGIN
  INSERT INTO mail_fts(mail_fts, rowid, sender, recipient, subject, summary, body)
  VALUES ('delete', old.id, old.sender, old.recipient, old.subject, old.summary, old.body);
  INSERT INTO mail_fts(rowid, sender, recipient, subject, summary, body)
  VALUES (new.id, new.sender, new.recipient, new.subject, new.summary, new.body); END;
"""


def iso(dt=None):
    return (dt or datetime.now(timezone.utc)).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def connect(path=DB):
    new = not os.path.exists(path)
    con = sqlite3.connect(path, timeout=15)
    if new:
        os.chmod(path, 0o600)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA journal_mode = WAL")
    con.executescript(SCHEMA)
    return con


def get(con, name, default=None):
    r = con.execute("SELECT value FROM state WHERE name = ?", (name,)).fetchone()
    return r[0] if r else default


def put(con, **values):
    con.executemany("INSERT INTO state VALUES (?, ?) ON CONFLICT(name) DO UPDATE SET value = excluded.value",
                    [(k, None if v is None else str(v)) for k, v in values.items()])


# ---- one email -> text

class Text(HTMLParser):
    SKIP = {"script", "style", "head", "title", "template"}
    BLOCK = {"p", "div", "br", "tr", "li", "table", "ul", "ol", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "hr"}

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.out, self.links, self.skip = [], [], 0

    def handle_starttag(self, tag, attrs):
        if tag in self.SKIP:
            self.skip += 1
        elif tag == "body":
            self.skip = 0                # an unclosed <head> must not swallow the email
        elif tag in self.BLOCK:
            self.out.append("\n")
        elif tag in ("td", "th"):
            self.out.append(" ")
        if tag == "a":
            href = (dict(attrs).get("href") or "").strip()
            if href.lower().startswith(("http://", "https://")) and href not in self.links:
                self.links.append(href)

    def handle_endtag(self, tag):
        if tag in self.SKIP:
            self.skip = max(0, self.skip - 1)
        elif tag in self.BLOCK:
            self.out.append("\n")

    def handle_data(self, data):
        if not self.skip:
            self.out.append(re.sub(r"\s+", " ", data))


def tidy(s):
    s = re.sub(r"[\u200b-\u200f\u2060\ufeff\u00ad\u034f]", "", s).replace("\r", "").replace("\xa0", " ").replace("\0", "")
    return re.sub(r"\n{3,}", "\n\n", "\n".join(re.sub(r"[ \t]+", " ", l).strip() for l in s.split("\n"))).strip()


def content(part):
    try:
        return part.get_content()
    except Exception:                    # unknown or wrong charset
        return (part.get_payload(decode=True) or b"").decode("utf-8", "replace")


def header(msg, name):
    try:
        return re.sub(r"\s+", " ", str(msg[name])).strip() if msg[name] is not None else None
    except Exception:
        raw = next((v for k, v in msg.raw_items() if k.lower() == name.lower()), None)
        return re.sub(r"\s+", " ", str(raw)).strip() if raw is not None else None


def mailbox(msg):
    if EXTRA:
        return EXTRA
    names = {"to", "cc", "delivered-to", "x-forwarded-to", "x-forwarded-for", "return-path", "resent-from", "received"}
    text = "\n".join(str(v) for k, v in msg.raw_items() if k.lower() in names)
    return next((name for name, pat in OWN if pat.search(text)), "Gmail")


def parse(raw):
    msg = email.message_from_bytes(raw, policy=email.policy.default)
    plain, html, files = [], [], []
    for part in msg.walk():
        if part.is_multipart():
            continue
        kind, name = part.get_content_type(), part.get_filename()
        if name or part.get_content_disposition() == "attachment":
            files.append(name or kind)
        elif kind == "text/plain":
            plain.append(content(part))
        elif kind == "text/html":
            html.append(content(part))
    h = Text()
    h.feed("\n".join(html)); h.close()
    text, from_html = tidy("\n".join(plain)), tidy("".join(h.out))
    # some senders put only "view this in a browser" in the plain part
    body = from_html if len(from_html) > 3 * len(text) else text
    links = h.links or list(dict.fromkeys(re.findall(r"https?://[^\s<>\")\]]+", text)))
    return {"message_id": header(msg, "Message-ID"), "sender": header(msg, "From"),
            "recipient": ", ".join(x for x in (header(msg, "To"), header(msg, "Cc")) if x) or None,
            "subject": header(msg, "Subject"), "mailbox": mailbox(msg), "body": body[:MAX_BODY],
            "links": json.dumps(links[:60]), "attachments": json.dumps(files, ensure_ascii=False)}


# ---- Gmail

def imap():
    m = imaplib.IMAP4_SSL("imap.gmail.com", 993, timeout=60)
    m.login(os.environ["GMAIL_IMAP_USER"], os.environ["GMAIL_IMAP_PASSWORD"])
    return m


def ok(answer, what):
    if answer[0] != "OK":
        raise RuntimeError(f"{what}: {answer}")
    return answer[1]


def search(m, *criteria):
    data = ok(m.uid("SEARCH", None, *criteria), "SEARCH")
    return sorted(int(u) for u in (data[0] or b"").split())


def fetch_meta(m, uids):
    """{uid: {gm, labels, date, size}}; a label sent as a literal arrives split over several items."""
    data = ok(m.uid("FETCH", ",".join(map(str, uids)), "(X-GM-MSGID X-GM-LABELS INTERNALDATE RFC822.SIZE)"), "FETCH")
    text = "".join((b" ".join(p) if isinstance(p, tuple) else p or b"").decode("utf-8", "replace") + "\n" for p in data)
    out = {}
    for item in re.split(r"(?m)^(?=\d+ \(X-GM-MSGID )", text):
        uid, gm = re.search(r"\bUID (\d+)", item), re.search(r"X-GM-MSGID (\d+)", item)
        when, size = re.search(r'INTERNALDATE "([^"]+)"', item), re.search(r"RFC822\.SIZE (\d+)", item)
        if uid and gm and when:
            date = datetime.strptime(when.group(1).strip(), "%d-%b-%Y %H:%M:%S %z")
            out[int(uid.group(1))] = {"gm": gm.group(1), "labels": item, "date": iso(date), "size": int(size.group(1)) if size else 0}
    return out


def fetch_raw(m, uid):
    data = ok(m.uid("FETCH", str(uid), f"(BODY.PEEK[]<0.{MAX_BYTES}>)"), "FETCH")
    raw = next((p[1] for p in data if isinstance(p, tuple)), None)
    if raw is None:
        raise RuntimeError(f"no content for uid {uid}")
    return raw


def download(con, m, uid, x, backlog, spam=False):
    """One email as a row, or None when it is not kept."""
    sent = "\\\\Sent" in x["labels"] or "\\Sent" in x["labels"]
    inbox = "\\\\Inbox" in x["labels"] or "\\Inbox" in x["labels"]
    draft = "\\\\Draft" in x["labels"] or "\\Draft" in x["labels"]
    key = "gm:" + x["gm"]
    if draft or (sent and not inbox) or con.execute("SELECT 1 FROM mail WHERE key = ?", (key,)).fetchone():
        return None
    raw = fetch_raw(m, uid)
    try:
        row = parse(raw)
    except Exception as e:               # one odd email must not stop the rest, or get lost
        print(f"uid {uid}: saved unparsed: {e!r}", flush=True)
        row = {"subject": "(could not be read, open it in Gmail)", "mailbox": EXTRA or "Gmail", "body": raw[:MAX_BODY].decode("utf-8", "replace")}
    if spam:
        if row["mailbox"] == "Gmail":    # real spam
            return None
        uid = None                       # a number of the Spam folder, not of All Mail
    return row | {"key": key, "uid": uid, "received_at": x["date"], "saved_at": iso(), "backlog": backlog}


def write(con, rows, upto, mark):
    new = 0
    for row in rows:
        # the same email delivered twice (once directly, once forwarded) is one email
        if row.get("message_id") and con.execute("SELECT 1 FROM mail WHERE message_id = ? AND sender IS ? AND subject IS ?",
                                                 (row["message_id"], row["sender"], row["subject"])).fetchone():
            continue
        new += con.execute(f"INSERT OR IGNORE INTO mail ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})", list(row.values())).rowcount
    put(con, **{mark: upto})
    con.commit()
    return new


def save(con, m, uids, mark):
    """Saves uids in order, 50 at a time; `mark` is the state that says how far it got. Returns how many were new.
    Each group is downloaded first and written after, so the database is never locked during a download.
    When the connection drops, what was downloaded is still written and the next run goes on from there."""
    new = 0
    for i in range(0, len(uids), 50):
        chunk = uids[i:i + 50]
        rows, upto = [], None
        try:
            meta = fetch_meta(m, chunk)
            for uid in chunk:
                if uid in meta:          # else deleted between the search and the fetch
                    row = download(con, m, uid, meta[uid], int(mark == "backfill_uid"), mark == "spam_uid")
                    if row:
                        rows.append(row)
                upto = uid
        finally:
            if upto is not None:
                new += write(con, rows, upto, mark)
    return new


def check(con, connect_imap=imap):
    """One check: every uid above the last saved one. Returns how many emails were new."""
    m = connect_imap()
    try:
        ok(m.select(FOLDER, readonly=True), "SELECT")
        validity = m.response("UIDVALIDITY")[1][0].decode()
        last = get(con, "last_uid")
        if last is None or get(con, "uidvalidity") != validity:
            # first check, or Gmail renumbered the folder: go by date again, known emails are skipped by their id
            uids = search(m, "SINCE", START)
            put(con, uidvalidity=validity, first_uid=uids[0] if uids else 1, last_uid=uids[0] - 1 if uids else 0, backfill_uid=0)
            con.commit()
        else:
            # "n:*" always returns the newest email, even when it is older than n
            uids = [u for u in search(m, "UID", f"{int(last) + 1}:*") if u > int(last)]
        new = save(con, m, uids, "last_uid")
        if EXTRA:
            put(con, address=os.environ.get("GMAIL_IMAP_USER"))
        else:
            new += check_spam(con, m)
        put(con, last_ok=iso(), last_error=None)
        con.commit()
        return new
    finally:
        try:
            m.logout()
        except Exception:
            pass


def check_spam(con, m):
    """School mail that Gmail took for spam."""
    ok(m.select(SPAM, readonly=True), "SELECT Spam")
    validity = m.response("UIDVALIDITY")[1][0].decode()
    if get(con, "spam_validity") != validity:
        uids = search(m, "SINCE", START)
        put(con, spam_validity=validity, spam_uid=uids[0] - 1 if uids else 0)
        con.commit()
    last = int(get(con, "spam_uid"))
    return save(con, m, [u for u in search(m, "UID", f"{last + 1}:*") if u > last], "spam_uid")


def backfill(con, connect_imap=imap, waits=(10, 30, 60, 300, 900, 1800)):
    """Gmail closes a long import now and then: connect again and go on. Gives up when all waits pass with no email further."""
    if get(con, "first_uid") is None:
        sys.exit("run a check first")
    before = con.execute("SELECT count(*) FROM mail WHERE backlog = 1").fetchone()[0]
    failed = 0
    while True:
        done = int(get(con, "backfill_uid", 0))
        try:
            m = connect_imap()
            try:
                ok(m.select(FOLDER, readonly=True), "SELECT")
                if m.response("UIDVALIDITY")[1][0].decode() != get(con, "uidvalidity"):
                    raise RuntimeError("Gmail renumbered the folder, the next check sorts it out")
                first = int(get(con, "first_uid"))
                save(con, m, [u for u in search(m, "UID", f"{done + 1}:{first}") if done < u < first], "backfill_uid")
            finally:
                try:
                    m.logout()
                except Exception:
                    pass
            return con.execute("SELECT count(*) FROM mail WHERE backlog = 1").fetchone()[0] - before
        except (imaplib.IMAP4.error, OSError, RuntimeError) as e:
            now = int(get(con, "backfill_uid", 0))
            failed = 1 if now > done else failed + 1
            print(f"stopped after uid {now}: {e!r}", flush=True)
            if failed > len(waits):
                raise
            time.sleep(waits[failed - 1])


def status(con):
    one = lambda sql: con.execute(sql).fetchone()[0]
    return {"last_ok": get(con, "last_ok"), "last_error": get(con, "last_error"), "total": one("SELECT count(*) FROM mail"),
            "unlabeled": one("SELECT count(*) FROM mail WHERE level IS NULL AND backlog = 0"), "history": one("SELECT count(*) FROM mail WHERE backlog = 1"),
            "newest": one("SELECT max(received_at) FROM mail"), "oldest": one("SELECT min(received_at) FROM mail"),
            "by_mailbox": dict(con.execute("SELECT mailbox, count(*) FROM mail GROUP BY 1").fetchall())}


def try_check(con, connect_imap=imap):
    try:
        new = check(con, connect_imap)
        if new:
            print(f"{new} new", flush=True)
        return True
    except Exception as e:
        con.rollback()
        print(f"check failed: {e!r}", flush=True)
        put(con, last_error=f"{iso()} {e!r}"[:500])
        con.commit()
        return False


def main():
    cmd = sys.argv[1] if len(sys.argv) == 2 else ""
    if cmd not in ("run", "once", "backfill", "status"):
        sys.exit(__doc__)
    con = connect()
    if cmd == "run":
        imported = not EXTRA
        while True:
            started = time.monotonic()
            if try_check(con) and not imported:
                print(f"{backfill(con)} older imported", flush=True)
                imported = True
            time.sleep(max(1, EVERY_S - (time.monotonic() - started)))
    elif cmd == "once":
        sys.exit(0 if try_check(con) else 1)
    elif cmd == "backfill":
        print(f"{backfill(con)} imported")
    else:
        print(json.dumps(status(con), indent=1))


if __name__ == "__main__":
    main()
