"""A stand-in for the engine and for PostgreSQL, for the DRY RUN of the kit on a laptop (PG13_DRYRUN=1): no JVM, no jar, no container.
It answers each statement from a table keyed by the statement text, sleeps a fixed time per arm, and prints a plan that follows the
traversal model of config.env (PG13_TRAVERSAL_MODEL, pg13lib.PLAN_MODELS). The plan texts are stand-ins written from the plans of run 2
(the all-starts rule, printed by the engine) and of fork PR #53 (the notes of the bound-start rule); they are never evidence about an
engine. It exists to test the orchestration, the files, the plan gates and the reader. It measures nothing about any engine.

PG13_STUB_BREAK=p2 makes the join answer of that statement differ by one row (tests the parity failure path).
PG13_STUB_MODEL=bound-start|all-starts makes the stand-in print the plans of that traversal model whatever the folder pins (the wrong engine).
PG13_STUB_PLAN_BREAK=p2 makes the plan of p2 with the rule on the plan of the rule off (tests the plan gate).
PG13_STUB_SKEW=1.5 multiplies the join time (tests the verdict path: 1.3 to 2.0, reported not claimed).
"""
from __future__ import annotations

import hashlib
import os
import time

import pg13lib as L


def _h(key):
    return int(hashlib.sha256(key.encode()).hexdigest()[:8], 16)


class Registry:
    def __init__(self, starts, queries):
        self.index = {}          # statement text -> key
        for p in L.PAIRS:
            j, cy = L.TEXTS[p]
            if p == "p1":
                for s in starts:
                    self.index[j.format(id=s)] = f"p1:{s}"
                    self.index[cy.format(id=s)] = f"p1:{s}"
            else:
                self.index[j] = p
                self.index[cy] = p
        for q in L.TPCH_QUERIES:
            self.index[queries[q]] = q

    def rows(self, text, broken=False):
        key = self.index[text]
        h = _h(key)
        if key.startswith("p1:"):
            n = h % 7 + 1
            names, rows = ["name", "qid", "since"], [[f"n{i}", h + i, 2000 + i] for i in range(n)]
        elif key == "p2":
            names, rows = ["age_sum", "n"], [[h % 100000, h % 1000 + 1000]]
        elif key == "p3":
            names, rows = ["age_sum", "edges_n", "rows_n"], [[h % 100000, h % 1000 + 1000, h % 1000 + 1100]]
        else:
            names, rows = ["a", "b"], [[f"g{i}", (h + i) * 0.37] for i in range(3)]
        if broken and key == os.environ.get("PG13_STUB_BREAK", ""):
            rows = rows + [rows[0]]      # one duplicated row
        return names, rows


SUPPORT = "[supported by edge: KNOWS.target_id = Person.rid joins an edge endpoint to an id]"
SUPPORT1 = "[supported by edge: Person.rid = KNOWS.source_id joins an edge endpoint to an id]"


def stub_plan(pair, start, rule, model):
    """The stand-in plan of a pair's join statement for a rule setting under a traversal model (see the module comment)."""
    walk_note = f" [traversal: start bound by p.id = {start}]" if model == "bound-start" else ""
    if rule and model == "all-starts" or rule and pair == "p1":
        src = ("FETCH FROM INDEX Person[id] (id = key)\n+     FILTER pushed to p: (p.id = %s)" % start) if pair == "p1" else "SCAN TYPE Person AS p (polymorphic)"
        kind = "LEFT" if pair == "p3" else "INNER"
        return (f"+ TRAVERSE TO q {kind} ON (k.target_id = q.rid) (read q by rid from the edge) = MATCH (p:Person)-[k:KNOWS]->(q:Person) {SUPPORT}{walk_note}\n"
                f"+   TRAVERSE {kind} ON (k.source_id = p.rid) (out KNOWS AS k FROM p) = MATCH (p:Person)-[k:KNOWS]->() {SUPPORT1}{walk_note}\n"
                f"+     {src}\n+     WALK out EDGES KNOWS AS k of each left row\n"
                "+   READ RECORD BY ID Person AS q (rid = key) for each left row\n+ PROJECT 3 column(s)")
    # the plain joins, with the reason added when the rule is on under the bound-start model and there is no bound start
    hn = " [hash join: no bound start]" if rule else ""
    ln = " [index nested loop: no bound start]" if rule else ""
    if pair == "p3":
        return (f"+ INDEX NESTED LOOP LEFT ON (k.target_id = q.rid) (probe q by rid) {SUPPORT}{ln}\n"
                f"+   HASH JOIN LEFT ON (k.source_id = p.rid) (build k) {SUPPORT1}{hn}\n"
                "+     SCAN TYPE Person AS p (polymorphic)\n+     SCAN TYPE KNOWS AS k (polymorphic)\n"
                "+   READ RECORD BY ID Person AS q (rid = key) for each left row\n+ PROJECT 3 column(s)")
    first = ("+     FETCH FROM INDEX Person[id] (id = key)\n+     FILTER pushed to p: (p.id = %s)\n+     SCAN TYPE KNOWS AS k (polymorphic)" % start
             if pair == "p1" else "+     SCAN TYPE Person AS p (polymorphic)\n+     SCAN TYPE KNOWS AS k (polymorphic)")
    return (f"+ HASH JOIN INNER ON (k.target_id = q.rid) (build q) {SUPPORT}{hn}\n"
            f"+   HASH JOIN INNER ON (k.source_id = p.rid) (build p) {SUPPORT1}{hn}\n{first}\n"
            "+   SCAN TYPE Person AS q (polymorphic)\n+ PROJECT 3 column(s)")


class StubBackend:
    name = "stub"

    def __init__(self, registry):
        self.reg = registry
        self.rule = True
        self.skew = float(os.environ.get("PG13_STUB_SKEW", "1.0"))
        self.model = os.environ.get("PG13_STUB_MODEL", os.environ["PG13_TRAVERSAL_MODEL"])   # PG13_STUB_MODEL: play the other engine (tests the refusal)

    def facts(self):
        return {"backend": "stub", "engine_version": "stub", "engine_code_source": "stub", "rule_default": True}

    def create(self, name):
        pass

    def load_snb(self, c):
        return {"persons": 0, "knows": 0}

    def load_tpch(self, c):
        return {"lineitem": 0, "part": 0}

    def set_rule(self, on):
        self.rule = bool(on)

    def get_rule(self):
        return self.rule

    def _sleep(self, lang, text):
        key = self.reg.index[text]
        base = 0.0001 if key.startswith("p1:") else (0.004 if key in ("p2", "p3") else 0.01)
        if lang == "postgresql":
            # the rule off is slower than on only where the rule on walks (p1 always, p2 and p3 under the all-starts model)
            walks = L.PLAN_MODELS[self.model].get(key.split(":")[0]) == "walk"       # the TPC-H keys are no pair
            base *= self.skew * (1.0 if self.rule or not walks else 3.0)
        time.sleep(base)

    def run(self, lang, text):
        self._sleep(lang, text)
        return len(self.reg.rows(text)[1])

    def table(self, lang, text):
        return self.reg.rows(text, broken=(lang == "postgresql"))

    def explain(self, text):
        key = self.reg.index[text]
        pair = key.split(":")[0]
        start = key.split(":")[1] if ":" in key else ""
        if os.environ.get("PG13_STUB_PLAN_BREAK") == pair and self.rule:     # tests the plan gate: the plan of the other model
            return stub_plan(pair, start, False, self.model)
        return stub_plan(pair, start, self.rule, self.model)

    def gc_stats(self):
        return {"count": 0, "ms": 0, "n_beans": 0, "stub": True}

    def close(self):
        pass


class StubPG:
    """Plays the PostgreSQL 18 reference: the same answers, a slower fixed time."""
    name = "stub-pg"

    def __init__(self, registry):
        self.reg = registry

    def facts(self):
        return {"backend": "stub-pg", "server_version": "stub"}

    def load_snb(self, c):
        return {"persons": 0, "knows": 0}

    def load_tpch(self, c):
        return {"lineitem": 0, "part": 0}

    def run(self, text):
        time.sleep(0.002)
        return len(self.reg.rows(text)[1])

    def table(self, text):
        return self.reg.rows(text)

    def close(self):
        pass
