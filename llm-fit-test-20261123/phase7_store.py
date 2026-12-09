"""Phase 7 store: the phase 6 memory schema (Person, Topic, Memory, Fact; MENTIONS, ABOUT, DESCRIBES, SUPERSEDES) with a RICHER deterministic seed,
so hard questions are not trivial: 30 persons, 12 topics, 360 memories, about 90 facts. Types, columns and edges are phase5_store's, unchanged.
Features built in on purpose (not tuned to any language): persons never mentioned, memories without a person or without a topic, topics without
memories, NULL importance, NULL person role, facts with supersession chains of length 1 to 3, same-day memories, persons with several memories on one topic.
"""
import datetime
import os
import random
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "vendor"))
import phase5_store as S  # noqa: E402

SEED7 = 20261209
S_PERSONS = [("Alice", "colleague"), ("Bob", "friend"), ("Carol", "family"), ("Dana", "colleague"), ("Eve", "friend"), ("Frank", "colleague"),
             ("Gina", "family"), ("Henry", "friend"), ("Ivan", "colleague"), ("Julia", "friend"), ("Kofi", "colleague"), ("Lena", "family"),
             ("Mara", "friend"), ("Nils", "colleague"), ("Olga", "family"), ("Pavel", "friend"), ("Quinn", "colleague"), ("Rosa", "friend"),
             ("Sven", "colleague"), ("Tara", "family"), ("Umar", "friend"), ("Vera", "colleague"), ("Walt", None), ("Xena", None), ("Yusuf", "friend"),
             ("Zoe", None), ("Anouk", "colleague"), ("Bruno", "friend"), ("Chloe", "family"), ("Dmitri", "colleague")]
NEVER = {"Zoe", "Dmitri", "Chloe", "Bruno"}  # persons no memory mentions
TOPICS7 = S.TOPICS + ["sport", "finance", "school", "garden"]
EXTRA_OBJECTS = {
    "sport": ["the 10k run", "the tennis court", "the climbing gym", "the swim club", "the bike service", "the marathon plan"],
    "finance": ["the tax return", "the savings plan", "the insurance renewal", "the mortgage offer", "the pension letter", "the budget sheet"],
    "school": ["the parent evening", "the exam schedule", "the school trip", "the language course", "the thesis draft", "the library fine"],
    "garden": ["the tomato beds", "the hedge trimming", "the compost bin", "the new fence", "the rose cuttings", "the greenhouse"],
}
OBJ7 = dict(S.OBJECTS, **EXTRA_OBJECTS)
EMPTY_TOPICS = {"garden"}  # no memory is filed under it
PAT_NOP = {"note": "Remember {o}", "event": "Went through {o}", "plan": "Plan: {o}", "preference": "Prefer to keep {o}", "summary": "Summary of {o}"}
PAT7 = dict(S.PATTERNS, summary="Summary: {P} and {o}")
KINDS = ["event", "preference", "plan", "note", "summary"]
CITIES = ["Hamburg", "Berlin", "Lisbon", "Rotterdam", "Utrecht", "Amsterdam", "Oslo", "Vienna", "Brno", "Prague", "Madrid", "Accra", "Basel", "Zurich", "Porto", "Turin"]
EMPLOYERS = ["Acme", "Globex", "Initech", "Hooli", "Umbrella", "Stark", "Wayne"]
DIETS = ["omnivore", "vegetarian", "vegan", "pescatarian"]
HOBBIES = ["chess", "climbing", "pottery", "rowing", "violin", "baking"]
STARTS = ["2022-03-01", "2024-09-01", "2025-11-01"]


def day7(n):
    return (datetime.date(2026, 1, 2) + datetime.timedelta(days=n)).isoformat()


def build_seed7():
    rng = random.Random(SEED7)
    R = S.Ref()
    for i, (n, role) in enumerate(S_PERSONS, 1):
        R.T["Person"][i] = {"id": i, "name": n, "role": role}
    for i, n in enumerate(TOPICS7, 1):
        R.T["Topic"][i] = {"id": i, "name": n}
    pool = [n for n, _ in S_PERSONS if n not in NEVER]
    weights = [max(1, 12 - i) for i in range(len(pool))]  # the first persons are mentioned most
    mems = []
    for t in TOPICS7:
        if t in EMPTY_TOPICS:
            continue
        combos = [(o, k) for o in OBJ7[t] for k in KINDS]
        for o, k in rng.sample(combos, 28):
            r = rng.random()
            nper = 0 if r < 0.10 else (2 if r < 0.35 else 1)
            ps = []
            while len(ps) < nper:
                p = rng.choices(pool, weights)[0]
                if p not in ps:
                    ps.append(p)
            text = PAT7[k].format(P=" and ".join(ps), o=o) if ps else PAT_NOP[k].format(o=o)
            mems.append({"content": text, "kind": k, "topic": t, "ps": ps})
    rng.shuffle(mems)
    for m in mems:
        m["created"] = day7(rng.randint(0, 330))
        m["importance"] = rng.randint(1, 5)
    for i in rng.sample(range(len(mems)), 12):
        mems[i]["importance"] = None
    second = set(rng.sample(range(len(mems)), 45))
    notopic = set(rng.sample([i for i in range(len(mems)) if i not in second], 9))
    for n, m in enumerate(mems, 1):
        R.T["Memory"][n] = {"id": n, "content": m["content"], "kind": m["kind"], "importance": m["importance"], "created": m["created"]}
        if (n - 1) not in notopic:
            R.E["ABOUT"].append((n, R.tid(m["topic"])))
        for p in m["ps"]:
            R.E["MENTIONS"].append((n, R.pid(p)))
        if (n - 1) in second:
            other = rng.choice([t for t in TOPICS7 if t != m["topic"] and t not in EMPTY_TOPICS])
            R.E["ABOUT"].append((n, R.tid(other)))
    fid = 0
    attrs = [("city", CITIES, 0.9), ("employer", EMPLOYERS, 0.55), ("diet", DIETS, 0.6), ("hobby", HOBBIES, 0.4)]
    for attr, vals, share in attrs:
        for pn, _ in S_PERSONS:
            if pn in ("Yusuf", "Xena", "Quinn") and attr != "city":
                continue  # a few persons with no employer, diet or hobby fact
            if rng.random() > share:
                continue
            n = rng.choices([1, 2, 3], [5, 4, 2])[0]
            chain = []
            while len(chain) < n:
                v = rng.choice(vals)
                if not chain or chain[-1] != v:
                    chain.append(v)
            prev = None
            for k, v in enumerate(chain):
                fid += 1
                st = STARTS[3 - n + k] if n > 1 else "2023-06-01"
                vto = None if k == n - 1 else (datetime.date.fromisoformat(STARTS[3 - n + k + 1]) - datetime.timedelta(days=1)).isoformat()
                R.T["Fact"][fid] = {"id": fid, "attribute": attr, "detail": v, "valid_from": st, "valid_to": vto}
                R.E["DESCRIBES"].append((fid, R.pid(pn)))
                if prev:
                    R.E["SUPERSEDES"].append((fid, prev))
                prev = fid
    return R


if __name__ == "__main__":
    R = build_seed7()
    print({t: len(R.T[t]) for t in S.VERTS}, {e: len(R.E[e]) for e in S.EDGES})
