# arcadedb-vector-diskann (prototype)

A DiskANN3 graph behind ArcadeDB's `LSM_VECTOR` index, to measure it beside JVector. Not a part of the build: no `pom.xml`.

- `native/`: a Rust library with a small C interface over the DiskANN3 crates (`diskann`, pinned and unmodified). The graph and its codes live in native memory. On Linux they ask for large pages (`madvise`), all but the first 4,096 rows of a graph, where the system gives them to those who ask.
- `src/main/java`: the FFM binding (Java 22 or later), the provider the engine loads, and `Bench`, the measuring program.
- `build.sh <out dir> [test]`: builds without Maven. `kit/make-kit.sh` puts a build into a folder a host can run (`kit/run_ab.sh`, or `kit/run_ab_e.sh`: both indexes at equal recall, one label per group of measurements, described at its head).

## Native dependencies

The jar includes the [crate versions, licenses, and notices](src/main/resources/META-INF/arcadedb-diskann-licenses.txt) for all targets, including build dependencies. After changing the lockfile or notices, run the following from `vector-diskann` with Cargo and `jq`. Review new license expressions and any additional notices in the crate sources.

```bash
file=src/main/resources/META-INF/arcadedb-diskann-licenses.txt
bash native/licenses.sh > "$file.new" && mv "$file.new" "$file"
```

## Using it

An index whose metadata says `graphImplementation: diskann` keeps its live writes and searches in the DiskANN3 graph. The default, `jvector`, is unchanged. It needs the module jar, which holds the library for each platform and unpacks the right one into a new folder in the temporary directory to load it. Where nothing in that directory may be run, `-Darcadedb.diskann.library=<path>` names a copy. Without a library that loads, the index uses JVector and a warning says so once. A `quantization` beside it says how small the graph's codes are (`INT8`: 8 bits per dimension, `BINARY`: 1, `PRODUCT`: 2, whatever its other settings), unless `graphCodeBits` does, which can also be 32 or 16 ([Code widths](#code-widths)). The index keeps no second set of codes in its pages, so where it falls back to JVector, that one walks the full vectors.

- A committed put is in the graph when put returns; the rows of one commit go in side by side, on the query workers and the committing thread. A delete leaves the graph once the commit can no longer be undone. A failed commit takes its inserts back.
- A search walks the graph, drops ids that are no longer live, and ranks on the stored vectors. There is no delta buffer.
- At 4, 2, and 1 bits, the background save thread checks for a shift in the live vectors after changes equal to a fifth of the live row count (at least 64 changes). It samples up to 1,024 rows across the index. For cosine it uses unit vectors. It checks whether the sample mean has moved farther from the training center than the current root mean square distance to the sample mean. A change in the spread alone can go undetected. The 8-bit codes skip the check.
- Before retraining, the thread confirms the shift on the proposed training sample and checks that at least 256 vectors are apart. For Euclidean distance it measures their separation relative to the new center, so a large offset alone cannot rule out the sample. The old graph serves searches until the replacement catches up, so both graphs must fit in memory.
- The replacement takes in new rows beside commits before a final catch-up under the commit lock. A flush, compaction, schema change, or catch-up timeout can cut the build short. A check that could not read the sample stays due for the next write or reopen. After a failed rebuild, another fifth of the live row count in changes (at least 64) or a reopen allows another attempt.
- An abrupt shift can exceed the old quantizer's range on the first insert. If an insert fails and the graph is discarded, the thread checks the committed rows immediately. The index can fall back to a scan while it has no graph.
- `nativeGraphDriftChecks` counts checks and `nativeGraphRetrained` counts successful automatic rebuilds. The saved graph includes the training center and outstanding change count for spherical codes. The first open of an older spherical graph rebuilds it on first use.
- On a replicated database every node builds, saves, and loads its own graph. The rows of another node's commit are noted as its pages are applied. Once the whole entry is there, the thread that takes out deleted rows puts them in the graph; until then, also while a build or a save keeps them waiting, a search ranks them beside what the graph answers.
- A commit only notes the rows it deletes. One background thread per index takes them out of the graph, a row at a time, so other writers get in between; a search drops them until then (`nativeGraphDeadRows` counts them). With more than 10,000 of them, and more than a fifth of the live rows, a commit takes its own share out itself, on several threads. A saved graph lists them, and a load hands them to the same thread.
- A search with a filter that lets at most 40,000 rows pass compares the codes of all of them, without the graph, so it misses none before the ranking. Above that it walks the graph with a beam that is wider the fewer rows pass, and compares codes after all when that finds too few. A `where` without an index for it is walked too, and tests only the rows the walk meets.
- `DOT_PRODUCT` works for rows of any length. Every row gets one more number that brings it to the length of the longest row of the sample, so the graph is one of rows on a sphere, as for cosine, and the nearest row to a query is exactly the one with the largest dot product. Links chosen by the dot product itself, the library's own mode for it, all go to long rows: with lengths from 1 to 16, 28% of 20,000 rows were on no path.
- A walk that ends with fewer than k live rows is followed by a scan.
- After a build, a rebuild, and a load, rows that no walk from the start point reaches get a link from a reached row near them (`nativeGraphRelinked` counts the links). With none lost it costs one walk over the graph. Single writes do not check, nor does the thread that takes out deleted rows, also those of a load.
- A search that meets a failed graph (a panic in the library) drops it and scans. A query's timeout stops a build once; the next build runs to its end, so a build longer than the timeout still ends.
- `arcadedb.vectorIndex.nativeMaxRAM` (MB) limits the memory that the graphs of all indexes take together, counted 4,096 rows at a time with 32 bytes a row for the map of ids. By default it is half of what the maximum heap leaves of the machine's or container's memory. An index whose graph would not fit gets none: a build stops before it begins, and searches scan until the index has a tenth fewer rows than it had then, or `REBUILD INDEX`, or a reopen. `REBUILD INDEX` holds two graphs for a while and fails, with the old one still in use, when they do not fit. A graph that finds no memory for one more row goes on: searches rank the rows it lacks beside its answers (`nativeGraphRowsOutside` counts them), and they are tried again every ten seconds at most, 1,024 at first. Not counted: what a search, a save, or a build holds while it runs.
- There is no graph, and searches scan, until 256 vectors apart from each other were seen (cosine distance above 0.0001; for Euclidean, squared distance above 0.0001 of the squared lengths), at every width: codes trained on vectors that do not differ make most of the graph unreachable, without an error. Writes are counted as they arrive, so a table of one vector gets its graph once others come. Euclidean data far from the origin and close together is scanned for that reason.
- The graph is saved beside the data file (`<data file>.diskann`: the quantizer, codes, links, id and record of every row, CRC) after a build, after a compaction, and at close, with commits kept out, and in the background when more rows changed since the last save than 10,000 and than a tenth of the live rows; always under a temporary name first. On first use after an open, or already at the open with `arcadedb.vectorIndex.nativeGraphLoadAtOpen` (in the background; a search waits for it), it is loaded and brought up to date from the pages. A missing or damaged file, or one of an earlier data file or other settings, means a build. `<data file>.diskann.mark` holds how far the data file was written when the graph was saved (page count and version of the last page). An open whose pages are behind that mark removes the graph before anything is written: a power cut took committed pages, and their ids will be given out again. Not covered: a power cut that loses record pages and keeps the index pages of the same commit.
- The background save keeps commits out only while it takes the row table (id and record of every row) and the highest id. Then it writes 4,096 slots at a time, sharing the graph's write lock with inserts and deletes. Rows inserted meanwhile are left out; rows deleted meanwhile may be in the file or not. The file is a picture of no single moment, so a link in it may point to a free slot (dropped by the load) or to another row than meant (a poor link), and the load brings the rows up to date from the pages. Its mark is read when the file is put in place, not when it began: an open behind the deletes the file has seen must not take it. A compaction, a rebuild, a save with commits kept out, or a close stops it. One runs at a time on an index.
- A build reads vectors on several threads, unless the calling thread holds the database lock (`CREATE INDEX`); writers wait meanwhile. `REBUILD INDEX` builds the graph anew.
- A grouped search asks for the nearest rows and offers them to the groups, and for four times as many while groups are open, up to 16 times the first number, like a JVector one, or up to every row of a table that is not much larger.
- Not there: a vector cache for ranking.

The start point is a copy of one row, the closest to the mean of 1,000 sampled rows. Deleting that row keeps the copy (never returned), so its code stays in memory until the graph is built anew. The made-up start points tried before failed on one shape of data each (the mean: rows unreachable; the zero vector: recall for queries unlike the data).

## Cypher

For a `Doc` vertex type with a 32-dimensional `vector` property and an integer `n`, select DiskANN3 in the index configuration. This example uses four bits per dimension.

```cypher
CREATE VECTOR INDEX `Doc[vector]` FOR (n:Doc) ON n.vector
OPTIONS {indexConfig: {`vector.dimensions`: 32, `vector.similarity_function`: 'cosine',
                       graphImplementation: 'diskann', graphCodeBits: 4}}
```

Pass a 32-element query vector as `$v`.

```cypher
CALL db.index.vector.queryNodes('Doc[vector]', 10, $v)
YIELD node AS hit, score RETURN hit.n AS n, score
```

For a relationship index, use `db.index.vector.queryRelationships` and yield `relationship`. The `createStatement` from `SHOW INDEXES` retains the graph implementation and code width.

## Follower resync

After a full snapshot install, the follower rebuilds its local graph from the replicated pages. `nativeGraphRows` counts live entries in the graph, independently of the size of their codes. The three-node resync test checks every remaining vector, then writes through both the leader and the restored follower. To run it with the native provider, set `JAR` to the absolute path of a module JAR containing the library for this platform. Run from the repository root on JDK 25.

```sh
./mvnw -pl ha-raft -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=VectorNativeGraphHATest#aFullFollowerResyncReplacesTheGraphAndReplicationContinues' \
  -Darcadedb.test.requireDiskAnn=true -Dmaven.test.additionalClasspath="$JAR"
```

## Code widths

`graphCodeBits` in the index metadata sets the bits per dimension of what the graph holds and walks: 32, 16, 8 (default), 4, 2, or 1.

At 32 bits that is the float32 vector itself: no codes, no centering, and nothing trained. At 16 bits it is the IEEE float16 numbers nearest to the vector's (a number beyond ±65,504 is kept as that), and a query is rounded the same way. For cosine both are taken of the row at unit length, and for cosine and Euclidean the graph is walked by squared L2, with the distance functions of `diskann-vector`, which picks the processor's instructions when it runs. For `DOT_PRODUCT` a row gets the one more number described above and is compared by its dot product; at 16 bits it also has 4 bytes for a factor, so that a row far longer than the sample's is scaled into float16 instead of clipped. The graph saves no quantizer and never retrains at these widths. Rescoring works as at the other widths (default factor 3); at 32 bits the walk's own distances are already those of the vectors, so `graphRerankFactor: 0` gives the same order without reading them.

Below 16 bits the codes come from a quantizer, every one `diskann-quantization`'s: MinMax at 8 bits, spherical (its RaBitQ variant) below. MinMax gives every row its own range, so codes stay good when the data moves away from the first rows; only a center and a scale are taken from the sample, once. Distances are summed exactly: the `f32` sums of the library can put another row before an equal one. A search then ranks `graphRerankFactor` rows per wanted row on the stored vectors; not set, the default, means 3, or 10 at 1 bit, and the `rerank` option of `vector.neighbors` sets it for one query. 0, in either place, turns rescoring off: the rows are ranked by their codes alone and returned with the distances the codes give, which are estimates, and no stored vector is read. Only a row that has no code yet (not in the graph, or not committed) is scored on its vector, and so are the rows of a search the graph cannot answer. `findNeighborsFromVectorApproximate` takes the value as its `rerankOversample` (the forms without it pass 0). A saved graph of another width is not loaded but built again.

recall@10 at search beam 96, factor 1 / default factor, and bytes per row in memory without the id map (100,000 rows, 500 queries, cosine; Cohere Wikipedia 768d and caselaw 1536d):

| bits | quantizer | factor | 768d | 1536d | bytes 768d | bytes 1536d |
| --- | --- | --- | --- | --- | --- | --- |
| 32 | none (float32) | 3 | not measured | not measured | 3213 | 6285 |
| 16 | none (float16) | 3 | not measured | not measured | 1677 | 3213 |
| 8 | scalar (replaced by MinMax since) | 3 | 0.971 / 0.980 | 0.982 / 0.987 | 925 | 1693 |
| 4 | spherical | 3 | 0.933 / 0.979 | 0.952 / 0.987 | 541 | 925 |
| 2 | spherical | 3 | 0.827 / 0.972 | 0.884 / 0.988 | 349 | 541 |
| 1 | spherical, 4-bit query | 10 | 0.676 / 0.976 | 0.788 / 0.986 | 253 | 349 |

Spherical 8-bit is not offered: at the pinned revision it fails to encode a 768d unit vector (a sum does not fit in 16 bits).

## Platforms

`native/build-platforms.sh <dir>` makes all of them on one Linux machine, with Zig as the linker; `LIBS=<dir> build.sh …` puts them into the jar.

The [platform workflow](../.github/workflows/diskann-platforms.yml) compares the packaged notices with the locked crates, then builds one test JAR with the production Java binding and the native libraries. The same JAR runs on Linux (glibc and Alpine, x86-64 and ARM), macOS ARM, and Windows x86-64. The smoke test checks library selection, inserts, deletes, saves, reopens, and checks the nearest row and saved metadata. Run the module tests separately for database behavior.

| folder in the jar | C library | tried |
| --- | --- | --- |
| `linux-x86_64` | glibc 2.28 or later | all tests |
| `linux-x86_64-musl` | musl (Alpine) | all tests |
| `linux-aarch64`, `linux-aarch64-simd` | glibc 2.28 or later | all tests of `-simd`, on an emulated processor |
| `linux-aarch64-musl`, `linux-aarch64-musl-simd` | musl (Alpine) | all tests of both, on an emulated processor |
| `macos-aarch64` | | built only |
| `windows-x86_64` | | built only |

On x86-64 the library is compiled for every processor and picks AVX2 or AVX-512 code when it runs. `diskann_vector`'s prefetch helpers do nothing in such a build (they need compile-time AVX2), so `store.rs` has its own. On ARM the crates pick their fast code only when they are compiled, with `neon`, `dotprod`, and `fhm`: a plain `aarch64` build scores with scalar code. So Linux on ARM has a second library, `-simd`, and the binding asks the system (`getauxval`) whether the processor has those instructions. Every Apple processor has them.

## Stored vector formats

`com.arcadedb.index.vector.VectorForms` writes and reads the blobs of HumemDB's vector columns (`float32`, `float16`, `int8`, `uint8`, `bit`, `sq8`, `sq4`, `sq2`), byte for byte, and makes bits as pgvector's `binary_quantize` does. It is a codec only: no property type, SQL function, schema, or index uses it. Its test, `VectorFormsTest`, needs no native library; `build.sh <out dir> test` runs it after the index tests, and `TEST=com.arcadedb.index.vector.VectorFormsTest` runs it alone.
