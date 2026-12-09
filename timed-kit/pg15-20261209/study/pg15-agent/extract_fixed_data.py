"""extract_fixed_data.py <examples.md> <outdir>: writes the four setup blocks of docs/postgresql-examples.md (engine schema and data, PostgreSQL 18 schema and data), unchanged."""
import re
import sys
from pathlib import Path

doc = Path(sys.argv[1]).read_text(encoding="utf-8")
names = {"ArcadeDB `sql` setup, schema:": "engine_schema.sql", "ArcadeDB `sql` setup, data:": "engine_data.sql",
         "PostgreSQL 18 setup, schema:": "pg_schema.sql", "PostgreSQL 18 setup, data:": "pg_data.sql"}
out = Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
for head, fn in names.items():
    m = re.search(re.escape(head) + r"\n\n```sql\n(.*?)\n```", doc, re.S)
    assert m, head
    (out / fn).write_text(m.group(1) + "\n", encoding="utf-8")
    print(fn, len(m.group(1).splitlines()), "lines")
