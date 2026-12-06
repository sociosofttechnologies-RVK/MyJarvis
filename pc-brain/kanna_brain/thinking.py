"""Kanna's thinking: linking, priority with reasons, work-style learning, understanding speech, answering, nightly reflection.

Numbers (scores, patterns) are computed here deterministically. The local model only reads them and words the result,
so the companion still works (more plainly) if the model is slow or missing.
"""
import collections
import datetime as dt
import json
import re

from .store import cosine

DAY = 24 * 3600 * 1000
PRIO_W = {"HIGH": 1.0, "MEDIUM": 0.6, "LOW": 0.3}
VERBS = ["call", "pay", "send", "review", "fix", "write", "meet", "book", "buy", "check", "email", "update",
         "test", "deploy", "plan", "finish", "submit", "follow", "talk", "visit", "clean", "repair", "file"]


def _local(ms, tz):
    return dt.datetime.fromtimestamp(ms / 1000, tz)


def first_verb(text):
    for w in re.findall(r"[a-z]+", (text or "").lower())[:4]:
        if w in VERBS:
            return w
    return None


# ------------------------------------------------------------------ linking

def link_entries(store, llm, threshold=0.72):
    """Embeds new entries and returns {entry_id: [related ids]} by meaning, not just words."""
    missing = store.missing_embeddings()
    if missing and llm is not None:
        vecs = llm.embed([t for _, t in missing])
        if vecs:
            store.save_embeddings([(i, t, v) for (i, t), v in zip(missing, vecs)])
    vec = store.vectors()
    links = {}
    ids = list(vec)
    for a_i, a in enumerate(ids):
        for b in ids[a_i + 1:]:
            if cosine(vec[a], vec[b]) >= threshold:
                links.setdefault(a, []).append(b)
                links.setdefault(b, []).append(a)
    if not vec:  # no embedding model: fall back to shared significant words
        entries = store.entries()
        words = {e["id"]: set(w for w in re.findall(r"[a-z]{4,}", e["text"].lower())) for e in entries}
        for i, a in enumerate(entries):
            for b in entries[i + 1:]:
                if len(words[a["id"]] & words[b["id"]]) >= 2:
                    links.setdefault(a["id"], []).append(b["id"])
                    links.setdefault(b["id"], []).append(a["id"])
    return links


def similar(store, llm, text, k=6):
    """Past entries most related to a sentence (for understanding and answering)."""
    entries = {e["id"]: e for e in store.entries()}
    vec = store.vectors()
    if llm is not None and vec:
        q = llm.embed([text])
        if q:
            scored = sorted(((cosine(q[0], v), i) for i, v in vec.items() if i in entries), reverse=True)
            return [entries[i] for s, i in scored[:k] if s > 0.5]
    words = set(re.findall(r"[a-z]{3,}", text.lower()))
    scored = sorted(((len(words & set(re.findall(r"[a-z]{3,}", e["text"].lower()))), e["created"], e)
                     for e in entries.values()), key=lambda x: (x[0], x[1]), reverse=True)
    return [e for s, _, e in scored[:k] if s > 0]


# ------------------------------------------------------------------ work style

def learn_style(store, tz, now_ms):
    """Patterns from what Kamal actually does. Returns (stats dict, plain sentences)."""
    events = store.events(since=now_ms - 90 * DAY)
    entries = store.entries()
    projects = {p["id"]: p for p in store.projects()}
    stats, said = {}, []

    def window(hours):
        if not hours:
            return None
        c = collections.Counter(hours)
        best = max(range(24), key=lambda h: c[h] + c[(h + 1) % 24] + c[(h + 2) % 24])
        total = sum(c[(best + d) % 24] for d in range(3))
        return (best, total, len(hours))

    log_hours = [_local(e["created"], tz).hour for e in entries if e["created"]]
    w = window(log_hours)
    if w and w[2] >= 8 and w[1] / w[2] >= 0.35:
        stats["log_window"] = [w[0], (w[0] + 3) % 24]
        said.append(f"You log most of your updates between {w[0]}:00 and {(w[0] + 3) % 24}:00.")

    done_by_stream = collections.defaultdict(list)
    for e in entries:
        if e["done_at"] and e["project_id"] in projects:
            done_by_stream[projects[e["project_id"]]["stream"]].append(_local(e["done_at"], tz).hour)
    stats["best_hours"] = {}
    for stream, hours in done_by_stream.items():
        w = window(hours)
        if w and w[2] >= 5 and w[1] / w[2] >= 0.4:
            stats["best_hours"][stream] = [w[0], (w[0] + 3) % 24]
            said.append(f"You usually finish {stream} items between {w[0]}:00 and {(w[0] + 3) % 24}:00.")

    weekend = collections.defaultdict(lambda: [0, 0])
    for e in entries:
        if e["done_at"] and e["project_id"] in projects:
            s = projects[e["project_id"]]["stream"]
            weekend[s][0 if _local(e["done_at"], tz).weekday() >= 5 else 1] += 1
    stats["weekend_streams"] = []
    for s, (we, wd) in weekend.items():
        if we + wd >= 5 and we / (we + wd) >= 0.6:
            stats["weekend_streams"].append(s)
            said.append(f"{s} things mostly get done at weekends.")

    slips = collections.defaultdict(lambda: [0, 0])  # verb -> [slipped, total]
    for e in entries:
        if e["kind"] in ("TASK", "REMINDER") and e["due_at"]:
            v = first_verb(e["text"]) or e["kind"].lower()
            late = (e["missed_count"] or 0) > 0 or (e["done_at"] and e["done_at"] > e["due_at"] + DAY) or \
                   (e["open"] and now_ms > e["due_at"] + DAY)
            slips[v][1] += 1
            slips[v][0] += 1 if late else 0
    snoozes = collections.Counter(v["entry_id"] for v in events if v["type"] == "snoozed")
    by_id = {e["id"]: e for e in entries}
    for eid, n in snoozes.items():
        if eid in by_id:
            v = first_verb(by_id[eid]["text"]) or by_id[eid]["kind"].lower()
            slips[v][0] += min(n, 2) * 0.5
    stats["slip_rate"] = {v: round(min(1.0, s / t), 2) for v, (s, t) in slips.items() if t >= 3}
    for v, r in sorted(stats["slip_rate"].items(), key=lambda x: -x[1]):
        if r >= 0.5:
            said.append(f"Items that start with '{v}' slip {int(r * 100)}% of the time.")

    late_days = [(e["done_at"] - e["due_at"]) / DAY for e in entries
                 if e["kind"] == "TASK" and e["done_at"] and e["due_at"]]
    if len(late_days) >= 4:
        med = sorted(late_days)[len(late_days) // 2]
        stats["median_days_late"] = round(med, 1)
        if med >= 1:
            said.append(f"Tasks usually finish about {round(med)} days after the date you set.")

    nudges = [v for v in events if v["type"] == "nudge"]
    acted, total = 0, 0
    for n in nudges:
        pid = n["project_id"]
        if pid is None:
            continue
        total += 1
        if any(e["project_id"] == pid and n["at"] < e["created"] < n["at"] + DAY for e in entries):
            acted += 1
    if total >= 4:
        stats["nudge_response"] = round(acted / total, 2)
        said.append(f"You act on about {int(acted / total * 100)}% of my nudges within a day.")

    return stats, said


# ------------------------------------------------------------------ priority

def score_open(store, links, stats, tz, now_ms):
    """Scores every open task, reminder and blocker. Returns list of dicts sorted best first, each with reasons."""
    projects = {p["id"]: p for p in store.projects()}
    out = []
    now = _local(now_ms, tz)
    for e in store.entries(open_only=True):
        if e["kind"] not in ("TASK", "REMINDER", "BLOCKER"):
            continue
        p = projects.get(e["project_id"])
        if p and (p["parked"] or p["status"] == "DONE"):
            continue
        parts = []
        if e["due_at"]:
            hrs = (e["due_at"] - now_ms) / 3600000
            if hrs < 0:
                d = 1.0 + min(-hrs / 24 * 0.1, 0.5)
                days = int(-hrs // 24)
                parts.append((d, f"overdue {days} day{'s' if days != 1 else ''}" if days >= 1 else "due earlier today"))
            elif hrs < 24:
                parts.append((0.8, "due today" if _local(e["due_at"], tz).date() == now.date() else "due within a day"))
            elif hrs < 72:
                parts.append((0.5, "due in the next few days"))
            elif hrs < 168:
                parts.append((0.25, "due this week"))
            else:
                parts.append((0.1, ""))
        else:
            parts.append((0.15, ""))
        imp = PRIO_W.get(p["priority"], 0.6) if p else 0.5
        if e["priority"] == "HIGH":
            imp += 0.3
        parts.append((imp * 0.8, f"{p['name']} is high priority" if p and p["priority"] == "HIGH" else
                      ("marked high priority" if e["priority"] == "HIGH" else "")))
        if e["kind"] == "BLOCKER":
            parts.append((0.6, "it's blocking work"))
        n_links = len(links.get(e["id"], []))
        if n_links:
            parts.append((0.1 * min(n_links, 3), f"linked to {n_links} other item{'s' if n_links != 1 else ''}"))
        verb = first_verb(e["text"]) or e["kind"].lower()
        slip = stats.get("slip_rate", {}).get(verb, 0) * 0.3 + min(e["missed_count"] or 0, 3) * 0.15
        if slip >= 0.15:
            parts.append((slip, f"you tend to let '{verb}' items slip" if verb in VERBS else "it has slipped before"))
        age = (now_ms - e["created"]) / DAY
        if age >= 5:
            parts.append((min(age / 14, 0.5) * 0.4, f"open for {int(age)} days"))
        if p:
            bh = stats.get("best_hours", {}).get(p["stream"])
            if bh and (now.hour - bh[0]) % 24 < 3:
                parts.append((0.2, f"this is your usual time for {p['stream']} work"))
        score = round(sum(v for v, _ in parts), 3)
        reasons = [r for v, r in sorted(parts, key=lambda x: -x[0]) if r][:2]
        out.append({"entryId": e["id"], "score": score, "reasons": reasons, "text": e["text"],
                    "project": p["name"] if p else None, "kind": e["kind"]})
    out.sort(key=lambda x: -x["score"])
    return out


def reason_sentence(item):
    who = f"{item['project']}, " if item["project"] else ""
    why = " and ".join(item["reasons"]) if item["reasons"] else "it's next in line"
    return f"{who}{item['text'].rstrip('.')}, because {why}."


# ------------------------------------------------------------------ understanding speech

UNDERSTAND_SYSTEM = """You turn Kamal's spoken sentence (often Tamil-English mixed, maybe misheard) into ONE short plain-English command for his offline assistant Kanna.
Use these forms exactly where they fit:
- "<Project>, <update>"                       (something happened)
- "<Project>, need to <task> [tomorrow|on Monday|at 6 pm] [urgent]"
- "<Project> blocked on <thing>"
- "remind me <when> to <thing>"                (keep 'in my voice' if he said it)
- "note for <Project> <text>"
- "<item> done" | "make <Project or item> high|medium|low priority" | "<Project> at risk|on track"
- "create project <Name> under <Stream>"
- "what's pending on <Project>" | "what's high priority"
Rules: use the exact project names given. Translate Tamil words to English. If an urgent or important tone is implied, add "urgent".
If no project fits, leave the project out. Never invent facts. Answer JSON: {"command": "...", "project": "<name or empty>", "confidence": 0.0-1.0}"""


def understand(store, llm, text, tz, now_ms):
    projects = store.projects()
    rel = similar(store, llm, text, k=5)
    names = ", ".join(f"{p['name']} ({p['stream']})" for p in projects) or "none yet"
    context = "\n".join(f"- {e['text']}" for e in rel) or "- (nothing related)"
    user = (f"Today: {_local(now_ms, tz):%A %d %B %Y, %H:%M}\nProjects: {names}\n"
            f"Related past entries:\n{context}\n\nSentence: {text}")
    out = llm.chat_json(UNDERSTAND_SYSTEM, user, deep=False, timeout=20) if llm else None
    if not isinstance(out, dict):
        return None
    cmd = str(out.get("command", "")).strip()
    if not cmd or len(cmd) > 220:
        return None
    try:
        conf = float(out.get("confidence", 0.5))
    except (TypeError, ValueError):
        conf = 0.5
    return {"command": cmd, "project": str(out.get("project", "") or ""), "confidence": conf}


# ------------------------------------------------------------------ answering

ANSWER_SYSTEM = """You are Kanna, Kamal's private offline companion. Answer ONLY from the data given (his own entries, plan and patterns).
If the data doesn't contain the answer, say so briefly. Speak naturally, at most 3 short sentences, no lists, no markdown.
Answer JSON: {"say": "..."}"""


def _fmt_entry(e, projects, tz):
    p = projects.get(e["project_id"])
    when = _local(e["created"], tz).strftime("%a %d %b")
    state = "open" if e["open"] else "done"
    due = f", due {_local(e['due_at'], tz):%a %d %b %H:%M}" if e["due_at"] else ""
    return f"[{when}] {p['name'] if p else 'Inbox'} — {e['kind'].lower()} ({state}{due}): {e['text']}"


def ask(store, llm, kind, text, tz, now_ms):
    """kind: learned | plan | now | why | teach | question. Returns a sentence to speak."""
    links = link_entries(store, None)
    stats, said = learn_style(store, tz, now_ms)
    ranked = score_open(store, links, stats, tz, now_ms)
    projects = {p["id"]: p for p in store.projects()}
    teachings = [t["text"] for t in store.teachings()][-10:]

    if kind == "teach":
        store.add_teaching(text, now_ms)
        return "Got it. I'll keep that in mind when I plan."

    if kind == "learned":
        profile = store.get("profile")
        if profile and profile.get("summary"):
            return profile["summary"]
        if said:
            return " ".join(said[:4])
        return "I'm still learning. Give me a week or two of updates and I'll tell you what I see."

    if kind in ("plan", "now"):
        if not ranked:
            return "Nothing open right now. A good moment to log what's on your mind."
        top = ranked[:3] if kind == "plan" else ranked[:1]
        lead = "Here's what I'd do: " if kind == "plan" else "Do this next: "
        plain = lead + " Then ".join(reason_sentence(i) for i in top)
        if llm is None:
            return plain
        user = (f"Now: {_local(now_ms, tz):%A %H:%M}\nRanked open items with reasons:\n" +
                "\n".join(f"{n + 1}. {reason_sentence(i)}" for n, i in enumerate(ranked[:6])) +
                f"\nHis patterns: {' '.join(said) or 'not enough data yet'}\nHis own rules: {'; '.join(teachings) or 'none'}\n"
                f"Task: {'Give a short spoken plan for today, top 3, each with why.' if kind == 'plan' else 'Say the single best thing to do now and why.'}")
        out = llm.chat_json(ANSWER_SYSTEM, user, deep=False, timeout=30)
        return (out or {}).get("say") or plain

    if kind == "why":
        words = set(re.findall(r"[a-z]{3,}", text.lower())) - {"why", "first", "top", "important", "the", "this"}
        for i in ranked:
            hay = f"{i['project'] or ''} {i['text']}".lower()
            if words and any(w in hay for w in words):
                pos = ranked.index(i) + 1
                return f"It's number {pos} because " + (" and ".join(i["reasons"]) or "of its timing and priority") + "."
        return "I couldn't find that among your open items."

    # free question about his own data
    rel = similar(store, llm, text, k=10)
    recent = sorted(store.entries(), key=lambda e: -e["created"])[:15]
    seen, ctx = set(), []
    for e in rel + recent:
        if e["id"] not in seen:
            seen.add(e["id"]); ctx.append(_fmt_entry(e, projects, tz))
    if llm is None:
        return ("The closest thing I have: " + ctx[0].split(": ", 1)[-1]) if rel else "I need the home PC's model to answer that."
    user = (f"Now: {_local(now_ms, tz):%A %d %B %Y %H:%M}\nHis entries:\n" + "\n".join(ctx[:25]) +
            f"\nHis patterns: {' '.join(said) or 'n/a'}\nQuestion: {text}")
    out = llm.chat_json(ANSWER_SYSTEM, user, deep=False, timeout=40)
    return (out or {}).get("say") or "I couldn't work that out right now."


# ------------------------------------------------------------------ nightly reflection

REFLECT_SYSTEM = """You are Kanna, Kamal's private offline work companion. Each night you review his day and plan tomorrow.
Be specific to his data, warm but brief, and never invent tasks or facts. Respect his own rules above everything else.
Answer JSON:
{"profile_summary": "<=4 sentences on how Kamal works, from the patterns and rules>",
 "plan_spoken": "<=80 words to be read aloud tomorrow morning: the top 3 things in order, each with a short why>",
 "plan_item_ids": [<entry ids in order>],
 "nudges": ["<=2 short sentences about slipping or stuck work, each with one suggestion>"]}"""


def reflect(store, llm, tz, now_ms):
    links = link_entries(store, llm)
    stats, said = learn_style(store, tz, now_ms)
    tomorrow_ms = int((_local(now_ms, tz).replace(hour=9, minute=0, second=0, microsecond=0)
                       + dt.timedelta(days=1 if _local(now_ms, tz).hour >= 12 else 0)).timestamp() * 1000)
    ranked = score_open(store, links, stats, tz, tomorrow_ms)
    plan_day = _local(tomorrow_ms, tz).date().isoformat()
    teachings = [t["text"] for t in store.teachings()][-15:]
    projects = {p["id"]: p for p in store.projects()}
    day_start = int(_local(now_ms, tz).replace(hour=0, minute=0, second=0, microsecond=0).timestamp() * 1000)
    today = [e for e in store.entries() if e["created"] >= day_start]

    # plain fallback (no model, or model failed)
    top = ranked[:3]
    plan_plain = ("Your plan: " + " Then ".join(reason_sentence(i) for i in top)) if top else "Nothing urgent is open. A good day to push a high-priority project forward."
    nudges_plain = []
    for i in ranked:
        if any(r.startswith("overdue") or "slip" in r for r in i["reasons"]):
            nudges_plain.append(f"{i['text'].rstrip('.')} keeps slipping. Split it, move it, or drop it?")
        if len(nudges_plain) == 2:
            break
    result = {"date": plan_day, "plan_spoken": plan_plain, "plan_item_ids": [i["entryId"] for i in top],
              "nudges": nudges_plain, "profile_summary": " ".join(said[:4]) or "Still learning your rhythm.",
              "made_by": "rules"}

    if llm is not None:
        user = ("His own rules (most important):\n" + ("\n".join(f"- {t}" for t in teachings) or "- none") +
                "\n\nPatterns learned from his behaviour:\n" + ("\n".join(f"- {s}" for s in said) or "- not enough data yet") +
                f"\n\nToday's entries ({_local(now_ms, tz):%A %d %B}):\n" +
                ("\n".join(_fmt_entry(e, projects, tz) for e in today) or "- nothing logged") +
                f"\n\nOpen items ranked for {_local(tomorrow_ms, tz):%A} with reasons (id: item):\n" +
                ("\n".join(f"{i['entryId']}: {reason_sentence(i)}" for i in ranked[:10]) or "- none") +
                "\n\nPrevious summary: " + ((store.get("profile") or {}).get("summary") or "none"))
        out = llm.chat_json(REFLECT_SYSTEM, user, deep=True, timeout=600)
        if isinstance(out, dict) and out.get("plan_spoken"):
            valid = {i["entryId"] for i in ranked}
            ids = [int(x) for x in out.get("plan_item_ids", []) if str(x).isdigit() and int(x) in valid] or result["plan_item_ids"]
            result.update({
                "plan_spoken": str(out["plan_spoken"])[:700],
                "plan_item_ids": ids[:5],
                "nudges": [str(n)[:200] for n in (out.get("nudges") or [])][:2] or nudges_plain,
                "profile_summary": str(out.get("profile_summary") or result["profile_summary"])[:600],
                "made_by": "model",
            })

    store.put("profile", {"summary": result["profile_summary"], "stats": stats, "updated": now_ms})
    store.put("plan", result)
    if _local(now_ms, tz).hour >= 12:  # a morning catch-up must not cancel tonight's reflection
        store.put("last_reflect_day", _local(now_ms, tz).date().isoformat())
    return result


def snapshot_reply(store, llm, tz, now_ms):
    """What the phone gets back after each sync."""
    links = link_entries(store, llm)
    stats, said = learn_style(store, tz, now_ms)
    ranked = score_open(store, links, stats, tz, now_ms)
    plan = store.get("plan") or {}
    profile = store.get("profile") or {}
    return {
        "ok": True,
        "plan": plan,
        "profile": {"summary": profile.get("summary") or " ".join(said[:4]), "patterns": said},
        "priorities": [{"entryId": i["entryId"], "score": i["score"], "reason": reason_sentence(i)} for i in ranked[:15]],
        "links": {str(k): v for k, v in links.items()},
    }
