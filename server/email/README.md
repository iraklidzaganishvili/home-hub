# email

Copies a Gmail mailbox into one SQLite database, labels each new email with a small Claude model, and offers real deadlines to the calendar.

- `mail/mail_sync.py`: checks every minute over IMAP. The mailbox is opened read only: nothing is moved, labelled or marked as read there.
- `lib/agents.ts`: runs one Claude turn that has no tools except the one it is given. Emails can come from anyone, so the model gets no built-in tools, none of the account's connectors and a limit on turns and time.
- `lib/labeler.ts` with `mail/label-prompt.md`: level, category, summary and deadline, submitted through one tool, `submit_label`.
- `lib/suggest.ts` with `mail/suggest-prompt.md`: decides whether an email's deadline is worth a suggestion, against what is already in the calendar. It only writes a row in the `suggestion` table. The app shows it with "Add" and "Not needed".
- `main.ts`: runs the labeler and the suggester.

The section "Who the user is now" in `label-prompt.md` is a template to fill in. The app server that reads this database is not part of this copy.

## Running it

```bash
bun install
GMAIL_IMAP_USER=... GMAIL_IMAP_PASSWORD=... python3 mail/mail_sync.py once   # an app password
bun run main.ts                                                              # uses the local Claude Code login
```

Tests: `bun test`, and `python3 -m unittest` in `mail/`.
