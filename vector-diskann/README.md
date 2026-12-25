# arcadedb-vector-diskann (prototype)

A DiskANN3 graph beside ArcadeDB's `LSM_VECTOR` index, to measure it. Not a part of the build: no `pom.xml`, and the index's write path does not use it.

- `native/`: a Rust library with a small C interface over the DiskANN3 crates (`diskann`, pinned and unmodified). The graph and 8-bit codes live in native memory and can be saved to a file and loaded.
- `src/main/java`: the FFM binding (Java 22 or later), a builder that reads an index's live vectors and reranks from the stored ones, and `Bench`, the measuring program.
- `build.sh <out dir> [test]`: builds without Maven. `kit/make-kit.sh` puts a build into a folder a host can run (`kit/run_ab.sh`).

The start point is a copy of one row, the closest to the mean of 1,000 sampled rows. Deleting that row keeps the copy (never returned), so its 8-bit code stays in memory and in saved files until the graph is built anew. The made-up start points tried before failed on one shape of data each (the mean: rows unreachable; the zero vector: recall for queries unlike the data).

Linux x86-64 with AVX2 only.
