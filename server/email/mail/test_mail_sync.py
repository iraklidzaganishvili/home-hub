import os, sqlite3, tempfile, unittest
import mail_sync as ms

ms.OWN = ms.own("School=me@school.example,Work=me@work.example,other=other@gmail.com")


def raw(mid="<a@x>", to="me@gmail.com", subject="Hi", body="Hello", extra="", ctype="text/plain; charset=utf-8"):
    return (f"From: Shop <s@x.com>\r\nTo: {to}\r\nSubject: {subject}\r\nMessage-ID: {mid}\r\n{extra}Content-Type: {ctype}\r\n\r\n{body}").encode()


class Gmail:
    """Enough of imaplib for mail_sync, with Gmail's habit of answering `n:*` with the newest email."""
    def __init__(self, mails, validity=b"1", fail=None, spam=None):
        self.all, self.spam, self.validity, self.fail, self.fetched, self.readonly = mails, spam or {}, validity, fail, [], None
    def select(self, folder, readonly=False):
        self.mails = self.spam if folder == ms.SPAM else self.all
        self.readonly = readonly; return "OK", [b"1"]
    def response(self, name): return name, [self.validity]
    def logout(self): pass
    def uid(self, cmd, *a):
        if cmd == "SEARCH":
            uids = sorted(self.mails)
            if a[1] == "UID":
                lo, hi = a[2].split(":")
                hit = [u for u in uids if u >= int(lo) and (hi == "*" or u <= int(hi))]
                uids = hit or (uids[-1:] if hi == "*" else [])
            elif a[1] == "SINCE":
                uids = [u for u in uids if u >= 10]
            return "OK", [b" ".join(str(u).encode() for u in uids)]
        if "X-GM-MSGID" in a[1]:
            return "OK", [f'{i} (X-GM-MSGID {self.mails[int(u)][0]} X-GM-LABELS ({self.mails[int(u)][2]}) UID {u} INTERNALDATE "18-Dec-2026 10:00:00 -0500" RFC822.SIZE 10)'.encode()
                          for i, u in enumerate(a[0].split(","), 1) if int(u) in self.mails]
        u = int(a[0]); self.fetched.append(u)
        if self.fail == u: raise OSError("connection dropped")
        return "OK", [(f"1 (UID {u} BODY[]<0> {{9}}".encode(), self.mails[u][1]), b")"]


class Sync(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory(); self.addCleanup(self.dir.cleanup)
        self.con = ms.connect(os.path.join(self.dir.name, "mail.db")); self.addCleanup(self.con.close)
    def rows(self, cols="uid", where="1"):
        return [tuple(r) for r in self.con.execute(f"SELECT {cols} FROM mail WHERE {where} ORDER BY uid")]
    def check(self, g): return ms.check(self.con, lambda: g)

    def test_new_mail_once_and_read_only(self):
        mails = {10: (100, raw("<a@x>"), ""), 11: (101, raw("<b@x>"), "")}
        g = Gmail(mails); self.assertEqual(self.check(g), 2); self.assertTrue(g.readonly)
        g = Gmail(mails); self.assertEqual(self.check(g), 0); self.assertEqual(g.fetched, [])
        mails[12] = (102, raw("<c@x>"), ""); self.assertEqual(self.check(Gmail(mails)), 1)
        self.assertEqual(self.rows(), [(10,), (11,), (12,)])

    def test_drop_halfway_resumes_without_loss_or_repeat(self):
        mails = {u: (u, raw(f"<{u}@x>"), "") for u in range(10, 130)}
        self.assertFalse(ms.try_check(self.con, lambda: Gmail(mails, fail=75)))
        self.assertIn("connection dropped", ms.status(self.con)["last_error"])
        self.assertTrue(ms.try_check(self.con, lambda: Gmail(mails)))
        self.assertEqual([r[0] for r in self.rows()], list(range(10, 130)))
        self.assertIsNone(ms.status(self.con)["last_error"])

    def test_renumbered_folder_does_not_repeat(self):
        self.check(Gmail({10: (100, raw(), "")}))
        self.assertEqual(self.check(Gmail({50: (100, raw(), ""), 51: (101, raw("<n@x>"), "")}, validity=b"2")), 1)
        self.assertEqual(self.check(Gmail({50: (100, raw(), ""), 51: (101, raw("<n@x>"), "")}, validity=b"2")), 0)

    def test_second_copy_of_one_email_is_skipped(self):
        self.check(Gmail({10: (1, raw(), ""), 11: (2, raw(to="me@school.example"), ""), 12: (3, raw(subject="Other"), "")}))
        self.assertEqual(self.rows(), [(10,), (12,)])

    def test_secondary_mailbox_keeps_its_name_and_no_spam(self):
        ms.EXTRA = "second"; self.addCleanup(setattr, ms, "EXTRA", None)
        self.check(Gmail({10: (1, raw(to="me@school.example"), "")}, spam={11: (2, raw("<s@x>"), "")}))
        self.assertEqual(self.rows("uid, mailbox"), [(10, "second")])

    def test_drafts_and_sent_are_skipped(self):
        self.check(Gmail({10: (1, raw(), r'"\\Draft"'), 11: (2, raw(), r'"\\Sent"'), 12: (3, raw(), r'"\\Inbox" "\\Sent"'), 13: (4, raw("<d@x>"), r'"ai-junk"')}))
        self.assertEqual(self.rows(), [(12,), (13,)])

    def test_backfill_is_marked_and_resumable(self):
        mails = {u: (u, raw(f"<{u}@x>"), "") for u in range(1, 13)}
        self.check(Gmail(mails)); self.assertEqual(self.rows(), [(10,), (11,), (12,)])
        self.assertEqual(ms.backfill(self.con, lambda: Gmail(mails)), 9)
        self.assertEqual(ms.backfill(self.con, lambda: Gmail(mails)), 0)
        self.assertEqual(len(self.rows(where="backlog = 1")), 9)

    def test_backfill_reconnects_and_goes_on(self):
        mails = {u: (u, raw(f"<{u}@x>"), "") for u in range(1, 13)}
        self.check(Gmail(mails))
        gs = [Gmail(mails, fail=4), Gmail(mails, fail=4), Gmail(mails, fail=7), Gmail(mails)]
        left = list(gs)
        self.assertEqual(ms.backfill(self.con, lambda: left.pop(0), waits=(0, 0)), 9)
        self.assertEqual([g.fetched for g in gs], [[1, 2, 3, 4], [4], [4, 5, 6, 7], [7, 8, 9]])
        self.assertEqual([r[0] for r in self.rows()], list(range(1, 13)))

    def test_backfill_gives_up_without_progress(self):
        mails = {u: (u, raw(f"<{u}@x>"), "") for u in range(1, 13)}
        self.check(Gmail(mails)); tries = []
        with self.assertRaises(OSError):
            ms.backfill(self.con, lambda: tries.append(1) or Gmail(mails, fail=1), waits=(0, 0))
        self.assertEqual(len(tries), 3)

    def test_database_is_free_during_downloads(self):
        mails = {u: (u, raw(f"<{u}@x>"), "") for u in range(1, 130)}
        other = sqlite3.connect(os.path.join(self.dir.name, "mail.db"), timeout=0); self.addCleanup(other.close)
        class Busy(Gmail):
            def uid(self, cmd, *a):
                other.execute("INSERT OR REPLACE INTO state VALUES ('other', '1')"); other.commit()
                return super().uid(cmd, *a)
        self.assertTrue(ms.try_check(self.con, lambda: Busy(mails)), ms.status(self.con)["last_error"])
        self.assertEqual(ms.backfill(self.con, lambda: Busy(mails), waits=()), 9)

    def test_renumbered_folder_then_a_drop_loses_nothing(self):
        self.check(Gmail({u: (u, raw(f"<{u}@x>"), "") for u in range(100, 110)}))
        mails = {u: (u + 90, raw(f"<{u + 90}@x>"), "") for u in range(10, 25)}
        self.assertFalse(ms.try_check(self.con, lambda: Gmail(mails, validity=b"2", fail=20)))
        self.assertTrue(ms.try_check(self.con, lambda: Gmail(mails, validity=b"2")))
        self.assertEqual(self.con.execute("SELECT count(*) FROM mail").fetchone()[0], 15)

    def test_school_mail_in_spam_is_kept_and_real_spam_is_not(self):
        spam = {10: (500, raw("<s@x>"), ""), 11: (501, raw("<u@x>", to="me@student.work.example"), ""), 12: (502, raw("<n@x>", to="me@school.example"), "")}
        mails = {10: (100, raw("<a@x>"), "")}
        g = Gmail(mails, spam=spam); self.assertEqual(self.check(g), 3); self.assertTrue(g.readonly)
        self.assertEqual(sorted(self.rows("key, mailbox")), [("gm:100", "Gmail"), ("gm:501", "Work"), ("gm:502", "School")])
        g = Gmail(mails, spam=spam); self.assertEqual(self.check(g), 0); self.assertEqual(g.fetched, [])
        # Moved to the inbox by hand later: the same email, not a second one. All Mail goes on from its own number.
        mails[11] = (501, spam.pop(11)[1], ""); mails[12] = (101, raw("<b@x>"), "")
        self.assertEqual(self.check(Gmail(mails, spam=spam)), 1)
        self.assertEqual(ms.status(self.con)["unlabeled"], 4)

    def test_a_drop_in_spam_is_reported_and_resumed(self):
        work = "me@student.work.example"
        spam = {u: (500 + u, raw(f"<{u}@s>", to=work), "") for u in range(20, 24)}
        self.assertFalse(ms.try_check(self.con, lambda: Gmail({10: (100, raw(), "")}, spam=spam, fail=22)))
        self.assertIsNotNone(ms.status(self.con)["last_error"])
        self.assertTrue(ms.try_check(self.con, lambda: Gmail({10: (100, raw(), "")}, spam=spam)))
        self.assertEqual(ms.status(self.con)["by_mailbox"], {"Gmail": 1, "Work": 4})

    def test_unreadable_email_is_kept(self):
        real = ms.parse; ms.parse = lambda raw: 1 / 0; self.addCleanup(setattr, ms, "parse", real)
        self.check(Gmail({10: (100, raw(body="still here"), "")}))
        self.assertIn("still here", self.rows("body")[0][0])

    def test_search_follows_updates(self):
        self.check(Gmail({10: (100, raw(subject="Housing deposit", body="Pay by Friday"), "")}))
        hit = lambda q: self.con.execute("SELECT count(*) FROM mail_fts WHERE mail_fts MATCH ?", (q,)).fetchone()[0]
        self.assertEqual((hit("deposit"), hit("friday"), hit("university")), (1, 1, 0))
        self.con.execute("UPDATE mail SET summary = 'The university wants money'"); self.assertEqual(hit("university"), 1)


class Parse(unittest.TestCase):
    def test_mailbox(self):
        box = lambda **k: ms.parse(raw(**k))["mailbox"]
        self.assertEqual(box(), "Gmail")
        self.assertEqual(box(to="me@school.example"), "School")
        self.assertEqual(box(to="me@student.work.example"), "Work")
        self.assertEqual(box(to="all-students@lists.example.edu", extra="Return-Path: <me+SRS=ab=cd@school.example>\r\n"), "School")
        self.assertEqual(box(to="someone.else@school.example"), "Gmail")
        self.assertEqual(box(to="other@gmail.com"), "other")
        self.assertEqual(box(to="list@x.com", extra="Return-Path: <other+caf_=me=gmail.com@gmail.com>\r\n"), "other")
        self.assertEqual(box(to="another@gmail.com"), "Gmail")

    def test_html(self):
        p = ms.parse(raw(ctype="text/html; charset=utf-8", body="<head><title>T</title><style>p{}</style></head><body><p>Pay&nbsp;<b>now</b></p><script>x()</script><a href='https://a.b/c'>Open</a> <a href='mailto:x@y'>m</a></body>"))
        self.assertEqual(p["body"], "Pay now\nOpen m"); self.assertEqual(p["links"], '["https://a.b/c"]')

    def test_stub_plain_part_loses_to_html(self):
        body = "--b\r\nContent-Type: text/plain\r\n\r\nView online\r\n--b\r\nContent-Type: text/html\r\n\r\n<p>" + "Real content. " * 20 + "</p>\r\n--b\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"bill.pdf\"\r\n\r\nx\r\n--b--"
        p = ms.parse(raw(ctype="multipart/mixed; boundary=b", body=body))
        self.assertTrue(p["body"].startswith("Real content.")); self.assertEqual(p["attachments"], '["bill.pdf"]')

    def test_headers_and_bad_charset(self):
        p = ms.parse(raw(subject="=?utf-8?B?4YOS4YOQ4YOb4YOQ4YOg4YOv4YOd4YOR4YOQ?=", ctype="text/plain; charset=nonsense", body="ok"))
        self.assertEqual((p["subject"], p["body"]), ("გამარჯობა", "ok"))


if __name__ == "__main__":
    unittest.main()
