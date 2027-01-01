# DiskANN3 and JVector inside ArcadeDB, at matched recall

Run: `OUT=<label> bash run_ab.sh`; the head of `run_ab.sh` lists the labels and their order.

- JVector's PRODUCT mode was not measured, so no conclusion is drawn about it.
- Rescoring is off on every quantized arm (diskann-8, diskann-1, jvector-int8, jvector-binary): rows are ranked and returned by their codes, and no stored vector is read (a label is invalid otherwise). jvector-float has no codes. Both engines' switches are changes in this engine: `graphRerankFactor` / the query's rerank 0 for DiskANN3, rerank 0 for JVector BINARY; INT8 gained the on side.
- `rescore` (r1 only): the four quantized arms at the same efforts, off and then on. With it on, both sides of a pair score the same number of rows on the stored vectors: max(100, the larger effort of the two).
- Data: Cohere Wikipedia x 768, cosine, 1M or 10M rows. Exact answers by brute force in the kit. Queries 0 to q-1 tune the search effort, queries q to 2q-1 score it (test queries), the rest warm up (q = 2,000; 1,000 at 20k).
- Targets, rescoring off: int8 against 8 bit (jvector-float is shown beside it at the same target) and binary against 1 bit. Each is 0.97; if either side of a pair cannot reach that at any effort up to 4096, the pair's target is the lower of the two ceilings rounded down to two decimals. The summary shows both. Each build chooses its targets and efforts on the tuning queries.
- Three repeats, each with its own build; every arm in its own process on a fresh, cold copy of the database; r2 runs the arms in reverse order.
- Memory: `heap+outside at once` is the highest sum of one sample (every 50 ms) of heap used (garbage included) and anonymous RSS less the fixed pre-touched heap. PSS is sampled every 2 s, not during timed loops, and at the ends of each step. The step `save` begins when a graph file passes 64 KB.
- An arm that runs out of memory, runs over its time limit, saves no graph, or does not catch up after inserts has that as its result; the other arms go on. A pair with such a side takes its target from the other side alone.
- 10m: heap 40 GB, 56 GB per process, DiskANN3 native graph limit 12 GB, page cache at its default (a quarter of the heap). The float rows (about 34 GB) do not fit in that page cache.
- `leastsearchcache`: as the smallest memory to search, with the page cache of every try, and of the full-heap reference, at 3/4 of its heap, for both engines.
- Smallest memory: one bisection per arm (n=1), to 10%, at 80% of the full heap's speed, rescoring off. Each try limits the whole process to heap + the arm's peak outside the heap with the full heap + 512 MiB (file cache counts inside it, no swap); that sum is reported as the smallest total memory.
- Postponed work: `until nothing is left` waits for JVector to have no row outside its graph and no rebuild running (its 15 s idle timer included), and for DiskANN3 to have no deleted row in its graph. `close s` is what closing the database then still does (a DiskANN3 graph save can be in it). A run that did not catch up in time gives no `until nothing is left` figure.
- During inserts the concurrent searcher runs at the arm's own effort, rescoring off.
