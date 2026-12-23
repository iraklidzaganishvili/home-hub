# Home Hub

Home Hub is an Android app that has my calendar, my email and my files in one place, and lets me talk to Claude while it works on my computer. I can give it a task from my phone and answer its questions from wherever I am.

It also gives me the computer itself: I can have an AI find a file on it, open a terminal, or take over the screen, mouse and keyboard.

| Calendar | Mail | A Claude chat |
|---|---|---|
| ![The agenda with a suggestion from an email](docs/screenshots/agenda.png) | ![The mail list, what needs me first](docs/screenshots/mail.png) | ![Claude asks a question in a chat](docs/screenshots/chat.png) |

The screenshots are from an emulator and everything in them is invented.

## How the AI is kept in its place

Anyone can send me an email, so the AI that reads my email is allowed to do very little.

- It works in two steps, and each step has one tool. The first submits a label: how important the email is, a short summary, and a deadline if the email gives one. The second submits a suggestion for the calendar. Neither can send, move or delete anything. The code is short: [`agents.ts`](server/email/lib/agents.ts) and [`labeler.ts`](server/email/lib/labeler.ts).
- The mailbox is opened read only, and the labels are kept in a separate database ([`mail_sync.py`](server/email/mail/mail_sync.py)). A wrong label can't lose an email.
- A deadline becomes a suggestion in the calendar, like the lease in the first screenshot. The email AI can't put it there itself, it is added only if I tap Add ([`suggest.ts`](server/email/lib/suggest.ts)).

This is about the email AI. A Claude chat that I start myself can use my computer, which is what it is for. When Claude has a question or a plan to approve, it shows up in the chat as a card and it waits for my answer.

## Voice, on the phone's own AI chip

I say a message instead of typing it, and the speech model runs on the phone. The model is Whisper large-v3-turbo. On the phone's CPU it would be too slow for this, so it runs on the NPU of a Galaxy S24, through an experimental backend of [whisper.cpp](https://github.com/ggml-org/whisper.cpp). A sentence of 4 seconds takes about 0.75 to 0.9 seconds.

Two things had to be patched, and both patches are in [`phone-app/native/whisper`](phone-app/native/whisper):

- [`whisper-hexagon-kv-view.patch`](phone-app/native/whisper/whisper-hexagon-kv-view.patch): whisper.cpp stopped with an error on the NPU, because it copied a two-dimensional tensor into a one-dimensional view while converting it to 16-bit, and the NPU only converts between tensors of the same shape. The patch gives the view the same shape, over the same bytes.
- [`ggml-hexagon-release-sessions.patch`](phone-app/native/whisper/ggml-hexagon-release-sessions.patch): after the app had been open for a while, the next dictation crashed it. The backend kept one session with the chip for as long as the app lived, and once that session went bad every later load failed too. The patch closes the session whenever the model is unloaded, so each load opens a new one.

[`ikowhisper.cpp`](phone-app/native/whisper/ikowhisper.cpp) connects this to the app. If the chip still fails, the app goes back to Google's speech recognizer instead of crashing. The Kotlin side is in [`voice/`](phone-app/app/src/main/java/com/ikohub/voice).

## How the parts fit together

```mermaid
flowchart LR
    phone["Phone app<br>Kotlin, Compose"]
    pc["PC agent (Rust)<br>Claude Code chats, screen,<br>files, terminal"]
    server["Home server<br>calendar, email, wake-ups"]
    mailbox["Mailbox"]
    phone <-->|"Tailscale"| pc
    phone <-->|"Tailscale"| server
    mailbox -->|"read only"| server
```

- [`phone-app/`](phone-app) is the Android app. It keeps its own copy of the calendar and sets its own alarms, so a reminder doesn't need the server. The calendar is in [`agenda/`](phone-app/app/src/main/java/com/ikohub/agenda) and the mail tab in [`mail/`](phone-app/app/src/main/java/com/ikohub/mail).
- [`pc-agent/`](pc-agent) runs on the PC, on Windows or Linux. It runs real Claude Code sessions, passes on what I write from the phone and sends their progress back. It also streams the screen and takes mouse and keyboard input.
- [`server/email/`](server/email) copies the mailbox, labels each new email and finds the deadlines.

The phone reaches both over a private Tailscale network, with a token on every request.

This is a cleaned copy of a private repository, so some parts are left out, including the server's own API (calendar, mail list and wake-ups). Addresses and names are placeholders. The app builds and its tests run without the rest, see [`phone-app/README.md`](phone-app/README.md).

## The earlier version

[`discord-bot/`](discord-bot) is where this started: a Discord bot that gave each thread its own Claude Code session. I switched it off in December 2026, when the app replaced it.

## Who made it

This is my app, built with AI coding agents (mostly Claude Code). My brother started the first version and wrote most of the PC agent. The calendar, the email and the voice input are mine.
