# DiskANN3 and JVector inside ArcadeDB, at matched recall

PRIVATE. Do not publish. Run: `OUT=<label> bash run_ab.sh`; the head of `run_ab.sh` lists the labels and their order.

- JVector's PRODUCT mode was not measured, so no conclusion is drawn about it.
- JVector INT8 has no final ranking on floats in ArcadeDB: the walk scores the 8-bit values from the index pages and returns those scores. DiskANN3 ranks its best candidates again on the stored floats.
- Data: Cohere Wikipedia, 1M x 768, cosine. Exact answers by brute force in the kit. Queries 0 to q-1 tune the search effort, queries q to 2q-1 score it (test queries), the rest warm up (q = 2,000; 1,000 at 20k).
- Targets: jvector-float against diskann-8 at recall@10 0.975 (diskann-4 alone too); jvector-int8 against diskann-8 and jvector-binary against diskann-1 at 0.951. The effort is chosen once per build, on the tuning queries.
- Three repeats, each with its own build; every arm in its own process on a fresh, cold copy of the database; r2 runs the arms in reverse order.
- Memory: `heap+outside at once` is the highest sum of one sample (every 50 ms) of heap used (garbage included) and anonymous RSS less the fixed pre-touched heap. PSS is sampled every 2 s, not during timed loops, and at the ends of each step. The step `save` begins when a graph file passes 64 KB.
- Smallest heap: one bisection per arm (n=1), to 10%, at 80% of the full heap's speed. The process may use the rest of its memory limit as file cache.
- Postponed work: `until nothing is left` waits for JVector to have no row outside its graph and no rebuild running (its 15 s idle timer included), and for DiskANN3 to have no deleted row in its graph. `close s` is what closing the database then still does (a DiskANN3 graph save can be in it).
- During inserts the concurrent searcher runs at the arm's own effort; diskann-8 uses its 0.975 effort there.
