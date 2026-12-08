# Kanna v0.8 — voice companion and voice journal, with a home PC brain

Kanna lives on your phone (Realme Narzo 70) and thinks on your home PC. You open the app, tap the mic, talk in Tamil–English, and it logs, reminds, plans and learns how you work. Everything stays on your phone and PC; nothing goes to the internet.

| Part | Folder | Runs on |
| --- | --- | --- |
| Phone app (voice, reminders, briefs, memory) | `android/` | Narzo 70 |
| Kanna Brain (understanding, linking, priorities with reasons, learning your style, nightly plan) | `pc-brain/` | Your PC, with Ollama |

---

## 1. Get the APK (phone)

1. Push this whole folder to the **MyJarvis** repo (`main` branch). Include the hidden `.github` folder.
2. On github.com → **Actions** → **Build APK** → wait for the green tick (about 6–10 min).
3. Open the run → **Artifacts** → download `kanna-apk` → unzip → install `app-debug.apk` on the phone.

The same run also tests the phone logic and the PC brain. If it goes red, copy the error to Claude.

## 2. Phone setup (one time)

| Step | In the app |
| --- | --- |
| 1 | Allow microphone and notifications |
| 2 | Let briefs and reminders play on time. Then in phone Settings → Apps → Kanna: **Battery: No restrictions** |
| 3 | Check offline speech packs: download **English (India)** and **Tamil**; install the English (India) voice in Text-to-speech |
| — | To talk: open Kanna and tap the red mic (any screen). Tap again to stop. |
| — | Reminders: the notification has **Comment** (type) and **Voice** (speak). A comment can be a note ("Ravi said Tuesday"), a task ("need to buy pipe tomorrow"), a new reminder ("remind me Friday to pay him"), "remind me again at 6", or "done". |
| — | Self talk: pick tags (Work, Personal, Ideas… or + Tag) before you tap the mic; filter your talks by tag; tap a talk's name to edit its title and tags. |

## Journal (v0.8)

Open the **Journal** tab and tap the mic. Talk; stay quiet for your pause (3, 4 or 5 seconds, set in Setup) and Kanna takes it. No need to say “done”.

| Say | What happens |
| --- | --- |
| “Add category Friends” | New category (Work, Personal, Friends, Household are there already) |
| “Add Project Impress under Work” | New sub-category inside Work |
| “Project Impress, met the client, they want the logo bigger. Escalate this. Tag design.” | Read back → **Yes / No** buttons or say yes / no → saved for today with your voice and the words |
| Tap a sub-category first, then talk | Entry goes there without saying the name |
| “Find Project Impress yesterday”, “what did I say about the logo”, “read back escalated”, “design” | Lists matches → say “two” or tap one → plays your voice |
| “Journal brief” | Last few entries per sub-category, then everything marked or escalated (also in the 8:30 / 21:00 briefs) |

While Kanna reads back, you can also say “put it in Malari”, “escalate it” or “tag client” to change it before saving. Tap any entry to mark, escalate, edit tags, move or delete it. Your voice is kept with each entry on Android 13+; if the words can't be written, the entry is still saved with your voice.

## 3. PC brain setup (one time, about 20 minutes, mostly downloads)

| Step | Do this |
| --- | --- |
| 1 | Install **Python 3.10 or newer** from python.org (tick "Add python.exe to PATH") |
| 2 | Install **Ollama** from ollama.com and open it |
| 3 | Open Command Prompt and download the AI models (one time, about 3 GB): `ollama pull qwen2.5:1.5b` then `ollama pull qwen2.5:3b` then `ollama pull nomic-embed-text` |
| 4 | Copy the `pc-brain` folder to the PC (e.g. `C:\Kanna\pc-brain`) and double-click **start_kanna_brain.bat** |
| 5 | The window shows **PC brain address** (like `192.168.1.10:8765`) and a **Brain key**. If Windows asks about the firewall, allow **Private networks** |
| 6 | On the phone: Kanna → Settings → enter the address and key → **Save** → **Test connection** → **Sync now** |

**Start with Windows:** press Win+R → type `shell:startup` → put a shortcut to `start_kanna_brain.bat` there.

**Laptop power (Vostro 3591):** Settings → System → Power → *When plugged in, put my device to sleep after* → **Never**, and keep it plugged in at night. If the laptop was asleep or off at 23:30, Kanna catches up the next morning when the laptop wakes. That first morning's brief uses the simpler plan; the full plan follows a few minutes later ("Plan my day").

### Pick models for your PC

Edit `pc-brain/config.json` (created on first start) and restart the brain window.

| Your PC | fast_model (live answers) | deep_model (nightly thinking) |
| --- | --- | --- |
| NVIDIA GPU with 12 GB+ | `qwen2.5:7b` | `qwen2.5:14b` |
| NVIDIA GPU with 6–8 GB | `qwen2.5:3b` | `qwen2.5:7b` (default) |
| No GPU, 16 GB+ RAM | `qwen2.5:3b` | `qwen2.5:7b` (slow, but it runs overnight) |
| **No GPU, 8 GB RAM (your Vostro 3591, the default)** | `qwen2.5:1.5b` | `qwen2.5:3b` |

On your laptop expect a few seconds to understand a sentence, 10–30 s for "Plan my day", and a few minutes for the nightly plan. Close heavy apps (Chrome with many tabs) for faster answers. More RAM (16 GB) would let you move up a row.

Any Ollama chat model works. Run `ollama pull <name>` for each one you set.

---

## What you can say

Tap the mic, then speak. Kanna never listens on its own (no wake word). It waits up to 8 seconds for you to start.

| Say | What happens |
| --- | --- |
| Everything from v0.1 | Updates, tasks, blockers, notes, reminders (also in your own voice), priority, status, done, undo, "not Malari, Bharath", park, briefs |
| Any free sentence, e.g. "bathroom kozhaya leak romba aagudhu, seekiram fix pannanum" | If the rules can't place it, the PC brain understands it: *Home Maintenance, need to fix the bathroom leak, urgent* |
| "Plan my day" | Top 3 for today, each with why |
| "What should I do now?" | The single best next thing, and why |
| "Why is Bharath first?" | The reasons behind the ranking |
| "What have you learned about me?" | Your work patterns, in plain words |
| "Remember that Malari comes first this month" / "I work best in the mornings" | A rule Kanna follows when planning |
| "When did I last update Malari?" / "How is Bharath going?" | Answers from your own data |

## New in v0.6: mic fix, read back by voice

**Mic fix.** Kanna used to answer "I didn't catch that" at once on some phones, because the speech engine gave up before you spoke. Now:
- It waits up to 8 seconds for you to start talking, and quietly retries early give-ups.
- If one speech setup fails it tries the next (on-device → standard in your language → phone language).
- If none works, it switches to **Google's voice box** by itself. Setup → Voice input turns this on or off.
- Setup → "What Kanna heard and said" shows the speech engine's reason (for example "offline language pack missing").

**Read back by voice** (tap the mic, then say):

| Say | What happens |
| --- | --- |
| "Read Malari" / "What's in Malari" / "Malari enna irukku" | Status, open items (blockers first) and the last updates |
| "Malari notes" / "Notes for Malari" / "Read my tasks" / "Read Personal" / "Read inbox" | Just that kind, project, stream or Inbox |
| "Play my last talk" / "Play my work talks" / "Play my talk about pricing" / "Play my talk from yesterday" | Self talks picked by tag, day or title words |
| "List my talks" / "How many talks do I have" | Names and days, no playback |
| "Slap me" / "Play my slap" / "Play slap for Malari" / "Play all my slaps" | Your slap clips in your own voice |
| "What slaps do I have" | Which slaps you've recorded |
| "How is Malari going?" with the PC away | Answered from the phone instead of "I need the home PC" |

## New in v0.3: Today screen, Slap Me, Quiet mode, Self talk

The app now opens on a black, white and red **Today** screen for silent glances, with tabs for Slap Me, Self talk, Quiet and Setup.

| Say | What happens |
| --- | --- |
| "Record a slap" / "record a slap for Malari" / "record a slap for personal" | Records your own wake-up line (general, one project, or a stream) |
| "Slap me mode on / off", "slap level gentle / firm / hard" | Turns it on or off and sets how hard (Gentle: normal volume; Firm: at least 70%; Slap: full volume, twice) |
| (automatic) | When a task slips twice, a reminder is missed, a high-priority item goes overdue, or you ignore the same nudge 3 times, the brief plays your own slap clip before naming the item. At most 2 per brief, once per item a day |
| "Go quiet" / "quiet mode on", "speak again" / "quiet mode off" | Quiet mode: Kanna shows silent notifications instead of speaking. Also automatic on Silent, Do not disturb and in quiet hours (22:30–07:00); with earphones in, it still speaks |
| "Self talk" | Kanna stays silent while you talk (pause a few seconds to finish), then plays it straight back (Mirror) |
| "Talk to me tomorrow at 7" / "self talk for Monday" | Future me: records now, plays it back then (a day without a time means 7 am) |
| "Play my last talk" / "play my talk from yesterday" | Journal: replays a saved talk |

Slap clips and self talks stay on the phone and are never sent to the PC brain.

## How Kanna thinks (on the PC)

| Step | When | What |
| --- | --- | --- |
| Sync | When you open the app (if 15+ min since the last), after changes, and just before the morning brief | The phone sends its data; the PC sends back priorities, links and the plan |
| Linking | Each sync | Related entries are joined by meaning (e.g. "call plumber Ravi" ↔ "bathroom leak getting worse") |
| Priority | Each sync | Score from deadline, project priority, blocking, your slip history, age and your usual hours, with spoken reasons |
| Learning | Each sync | From what you do: when you log, when you finish each stream, what you let slip, how late tasks run, whether you act on nudges |
| Nightly reflection | 23:30 | Reviews the day with your rules and patterns, writes tomorrow's plan, nudges and a profile of how you work |
| Morning brief | 08:30 | Reminders + **"Here's your plan…"** from the night before + nudges |

Away from home: everything still works with the v0.1 rules. "Plan my day" and "What have you learned" use the last saved plan and profile; things you teach are saved and sent at the next sync.

## Trial checklist (please report)

1. Mic: tap, speak, does it understand? Does the live effect follow your voice? (The Setup log shows what it heard.)
2. Self talk: title, record, tap to stop, playback, rename.
3. Mixed speech: 20 real sentences. Which went to the wrong project or type?
4. PC brain: does **Test connection** succeed? How long do "Plan my day" answers take?
5. Morning: did the 08:30 brief say "Here's your plan"?
6. Battery use after one day, and the PC's CPU, RAM and graphics card (to tune the models).

## For developers

- Phone logic (no Android code): `android/app/src/main/java/com/kamal/kanna/core`, tests in `CoreLogicTest`.
- Brain: `pc-brain/kanna_brain/thinking.py`. Tests use a fake model and need no Ollama: `cd pc-brain && python -m unittest discover tests`.
- The API needs the `X-Kanna-Key` header. Endpoints: `GET /health`, `POST /sync`, `/understand`, `/ask`, `/reflect`.
