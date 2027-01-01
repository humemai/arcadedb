//! Through the C interface, as Java calls it.

use super::*;
use std::collections::HashSet;
use std::ffi::CString;

const DIM: usize = 48;

/// Rows around 20 centres, from a fixed seed (xorshift): near enough to real embeddings for a graph to be tested on.
fn rows(n: usize, seed: u64) -> Vec<Vec<f32>> {
    let mut s = seed | 1;
    let mut next = move || {
        s ^= s << 13;
        s ^= s >> 7;
        s ^= s << 17;
        (s >> 40) as f32 / (1u64 << 24) as f32 - 0.5
    };
    let centres: Vec<Vec<f32>> = (0..20)
        .map(|_| (0..DIM).map(|_| next()).collect())
        .collect();
    (0..n)
        .map(|i| centres[i % 20].iter().map(|&c| c + 0.6 * next()).collect())
        .collect()
}

struct G(*mut Handle);

impl Drop for G {
    fn drop(&mut self) {
        // SAFETY: the handle of this test, closed once
        unsafe { dg_close(self.0) };
    }
}

// SAFETY: the interface is made for calls from many threads
unsafe impl Sync for G {}

impl G {
    fn new(data: &[Vec<f32>], metric: c_int) -> Self {
        Self::with_bits(data, metric, 8)
    }

    fn with_bits(data: &[Vec<f32>], metric: c_int, bits: u32) -> Self {
        let sample: Vec<f32> = data.iter().flatten().copied().collect();
        let mut h = std::ptr::null_mut();
        // SAFETY: the sample holds rows * DIM floats
        let code = unsafe {
            dg_create(
                DIM as u32,
                metric,
                28,
                32,
                100,
                1.2,
                bits,
                sample.as_ptr(),
                data.len() as u64,
                &mut h,
            )
        };
        assert_eq!(code, DG_OK);
        Self(h)
    }

    fn insert(&self, id: u64, v: &[f32]) -> c_int {
        // SAFETY: a live handle and a vector of DIM floats
        unsafe { dg_insert(self.0, id, v.as_ptr()) }
    }

    fn delete(&self, id: u64) -> c_int {
        // SAFETY: a live handle
        unsafe { dg_delete(self.0, id) }
    }

    fn search(&self, q: &[f32], k: usize, effort: u32) -> Vec<u64> {
        let (mut ids, mut d, mut n) = (vec![0u64; k], vec![0f32; k], 0u32);
        // SAFETY: a live handle, a query of DIM floats, outputs of k entries
        let code = unsafe {
            dg_search(
                self.0,
                q.as_ptr(),
                k as u32,
                effort,
                ids.as_mut_ptr(),
                d.as_mut_ptr(),
                &mut n,
            )
        };
        assert_eq!(code, DG_OK);
        ids.truncate(n as usize);
        ids
    }

    fn nearest_among(&self, q: &[f32], among: &[u64], k: usize) -> Vec<u64> {
        let (mut ids, mut d, mut n) = (vec![0u64; k], vec![0f32; k], 0u32);
        // SAFETY: a live handle, a query of DIM floats, a list with its length, outputs of k entries
        let code = unsafe {
            dg_nearest_among(
                self.0,
                q.as_ptr(),
                among.len() as u64,
                among.as_ptr(),
                k as u32,
                ids.as_mut_ptr(),
                d.as_mut_ptr(),
                &mut n,
            )
        };
        assert_eq!(code, DG_OK);
        assert!(d[..n as usize].is_sorted());
        ids.truncate(n as usize);
        ids
    }

    fn walk(&self) -> (u64, u64) {
        let (mut live, mut unreached) = (0, 0);
        // SAFETY: a live handle and two places
        assert_eq!(unsafe { dg_walk(self.0, &mut live, &mut unreached) }, DG_OK);
        (live, unreached)
    }

    /// The slots a search can return, whether or not the graph knows their ids.
    fn live_slots(&self) -> usize {
        // SAFETY: a live handle
        let store = unsafe { &(*self.0).graph.store };
        (0..store.slots() as u32)
            .filter(|&slot| store.state(slot) == crate::store::LIVE)
            .count()
    }

    fn save(&self, path: &Path, tag: &[u8]) -> c_int {
        let p = CString::new(path.to_str().unwrap()).unwrap();
        // SAFETY: a live handle, a C string, a tag with its length
        unsafe {
            dg_save(
                self.0,
                p.as_ptr(),
                tag.as_ptr(),
                tag.len() as u32,
                b"beside".as_ptr(),
                6,
            )
        }
    }
}

fn load(path: &Path, tag: &[u8]) -> Result<G, c_int> {
    load_as(path, tag, DG_METRIC_COSINE)
}

fn load_as(path: &Path, tag: &[u8], metric: c_int) -> Result<G, c_int> {
    let p = CString::new(path.to_str().unwrap()).unwrap();
    let mut h = std::ptr::null_mut();
    // SAFETY: a C string, a tag with its length, a place for the handle
    let code = unsafe {
        dg_load(
            p.as_ptr(),
            DIM as u32,
            metric,
            tag.as_ptr(),
            tag.len() as u32,
            &mut h,
        )
    };
    if code == DG_OK { Ok(G(h)) } else { Err(code) }
}

fn cosine(a: &[f32], b: &[f32]) -> f64 {
    let dot = |a: &[f32], b: &[f32]| -> f64 {
        let pairs = a.iter().zip(b);
        pairs.map(|(x, y)| f64::from(*x) * f64::from(*y)).sum()
    };
    let (dot, norm) = (dot(a, b), |v: &[f32]| dot(v, v).sqrt());
    1.0 - dot / (norm(a) * norm(b))
}

/// recall@10 against all rows of `live`, compared on the floats.
fn recall(g: &G, data: &[Vec<f32>], live: &HashSet<u64>, queries: &[Vec<f32>]) -> f64 {
    recall_of(g, data, live, queries, 30, DG_METRIC_COSINE)
}

/// As [`recall`], with `candidates` rows from the graph compared again.
fn recall_of(
    g: &G,
    data: &[Vec<f32>],
    live: &HashSet<u64>,
    queries: &[Vec<f32>],
    candidates: usize,
    metric: c_int,
) -> f64 {
    let distance = |a: &[f32], b: &[f32]| -> f64 {
        let pairs = a.iter().zip(b);
        let pairs = pairs.map(|(x, y)| (f64::from(*x), f64::from(*y)));
        match metric {
            DG_METRIC_COSINE => cosine(a, b),
            DG_METRIC_DOT => -pairs.map(|(x, y)| x * y).sum::<f64>(),
            _ => pairs.map(|(x, y)| (x - y).powi(2)).sum(),
        }
    };
    let mut hit = 0;
    for q in queries {
        let mut all: Vec<(f64, u64)> = live
            .iter()
            .map(|&i| (distance(q, &data[i as usize]), i))
            .collect();
        all.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let truth: HashSet<u64> = all[..10].iter().map(|x| x.1).collect();
        let found = g.search(q, candidates, candidates.max(100) as u32);
        assert!(
            found.iter().all(|i| live.contains(i)),
            "a removed or unknown id came back"
        );
        let mut best: Vec<(f64, u64)> = found
            .iter()
            .map(|&i| (distance(q, &data[i as usize]), i))
            .collect();
        best.sort_by(|a, b| a.partial_cmp(b).unwrap());
        hit += best
            .iter()
            .take(10)
            .filter(|x| truth.contains(&x.1))
            .count();
    }
    hit as f64 / (10 * queries.len()) as f64
}

fn built(data: &[Vec<f32>]) -> (G, HashSet<u64>) {
    let g = G::new(data, DG_METRIC_COSINE);
    for (i, v) in data.iter().enumerate() {
        assert_eq!(g.insert(i as u64, v), DG_OK);
    }
    (g, (0..data.len() as u64).collect())
}

fn scratch(name: &str) -> std::path::PathBuf {
    let d = Path::new(concat!(env!("CARGO_MANIFEST_DIR"), "/target-test-tmp"));
    std::fs::create_dir_all(d).unwrap();
    d.join(format!("{name}.{}", std::process::id()))
}

#[test]
fn insert_search_delete_and_their_errors() {
    let data = rows(2000, 7);
    let (g, mut live) = built(&data);
    let queries = rows(50, 11);
    assert!(recall(&g, &data, &live, &queries) >= 0.95);
    assert_eq!(g.insert(5, &data[5]), DG_E_EXISTS);
    for id in (0..2000).step_by(3) {
        assert_eq!(g.delete(id), DG_OK);
        live.remove(&id);
    }
    assert_eq!(g.delete(0), DG_E_NOT_FOUND);
    assert!(recall(&g, &data, &live, &queries) >= 0.95);
    assert_eq!(g.insert(9000, &[0.0; DIM]), DG_E_ARG);
    assert_eq!(g.insert(9001, &[f32::NAN; DIM]), DG_E_ARG);
    // SAFETY: null is one of the accepted values
    assert_eq!(unsafe { dg_delete(std::ptr::null(), 1) }, DG_E_ARG);
}

/// The start point is a copy of one row. Deleting that row must leave the copy, and so every path, in place.
#[test]
fn deleting_the_row_the_start_point_copies_keeps_the_start_point() {
    let data = rows(2000, 3);
    let (g, mut live) = built(&data);
    // SAFETY: a live handle that only this thread uses
    let graph = unsafe { &(*g.0).graph };
    let start = graph.store.code(crate::store::START).unwrap().to_vec();
    let copied: Vec<u64> = (0..2000u64)
        .filter(|&i| {
            let mut code = vec![0u8; graph.coder.code_bytes()];
            let unit = prepared(Metric::Cosine, &data[i as usize]).unwrap();
            graph.coder.encode(&mut code, &unit).unwrap();
            code == start
        })
        .collect();
    assert_eq!(copied.len(), 1, "the start point is a copy of one row");
    let row = copied[0];

    assert_eq!(g.delete(row), DG_OK);
    live.remove(&row);
    assert_eq!(graph.store.code(crate::store::START).unwrap(), start);
    assert!(!g.search(&data[row as usize], 30, 100).contains(&row));
    let (walked, unreached) = g.walk();
    assert_eq!(walked, 1999);
    assert!(unreached <= 10, "{unreached} rows cannot be reached");
    assert!(recall(&g, &data, &live, &rows(50, 5)) >= 0.95);

    let path = scratch("start");
    assert_eq!(g.save(&path, b""), DG_OK);
    let loaded = load(&path, b"").ok().unwrap();
    assert!(recall(&loaded, &data, &live, &rows(50, 5)) >= 0.95);
    std::fs::remove_file(path).unwrap();
}

#[test]
fn walk_counts_a_row_that_was_cut_off() {
    let data = rows(500, 13);
    let (g, _) = built(&data);
    assert_eq!(g.walk(), (500, 0));
    // cut every link into one row
    // SAFETY: a live handle that only this thread uses
    let h = unsafe { &*g.0 };
    let victim = h.graph.ids.lock()[&42];
    let mut list = Vec::new();
    for slot in 0..h.graph.store.slots() as u32 {
        h.graph.store.links(slot, &mut list);
        if list.contains(&victim) {
            list.retain(|&x| x != victim);
            h.graph.store.write_links(slot, &list, true);
        }
    }
    assert_eq!(g.walk(), (500, 1));
    assert!(
        !g.search(&data[42], 10, 500).contains(&42),
        "a search cannot show it"
    );
}

fn relink(g: &G) -> u64 {
    let mut linked = 0;
    // SAFETY: a live handle and a place
    assert_eq!(unsafe { dg_relink(g.0, &mut linked) }, DG_OK);
    linked
}

/// Takes every link from a row outside `lost` to a row in it, and, with `full`, fills every other list with rows outside `lost`.
fn cut_off(g: &G, lost: &[u64], full: bool) {
    // SAFETY: a live handle that only this thread uses
    let graph = unsafe { &(*g.0).graph };
    let victims: HashSet<u32> = lost.iter().map(|id| graph.ids.lock()[id]).collect();
    let all: Vec<u32> = graph.ids.lock().values().copied().collect();
    let mut others: Vec<u32> = all.into_iter().filter(|x| !victims.contains(x)).collect();
    others.sort_unstable();
    let mut list = Vec::new();
    for slot in others.iter().copied().chain([crate::store::START]) {
        graph.store.links(slot, &mut list);
        list.retain(|x| !victims.contains(x));
        if full {
            // the next rows first, so that all of them stay on a path
            let at = others.partition_point(|&x| x <= slot);
            let ring = others[at..].iter().chain(&others).copied();
            let next: Vec<u32> = ring.filter(|&x| x != slot).take(32).collect();
            list.retain(|x| !next.contains(x));
            list.splice(0..0, next);
            list.truncate(32);
        }
        graph.store.write_links(slot, &list, true);
    }
}

#[test]
fn rows_that_no_walk_reaches_get_a_link() {
    let data = rows(500, 13);
    let lost: Vec<u64> = (100..160).collect();
    for full in [false, true] {
        let (g, _) = built(&data);
        assert_eq!(relink(&g), 0, "nothing is lost");
        cut_off(&g, &lost, full);
        assert_eq!(g.walk(), (500, 60), "full: {full}");
        let linked = relink(&g);
        assert!((1..=60).contains(&linked), "{linked} links, full: {full}");
        assert_eq!(g.walk(), (500, 0), "no reached row was lost, full: {full}");
        for &id in &lost {
            let found = g.search(&data[id as usize], 10, 500);
            assert!(found.contains(&id), "row {id}, full: {full}");
        }
    }
}

#[test]
fn a_saved_graph_loads_and_answers_the_same_and_a_damaged_file_is_refused() {
    let data = rows(1500, 17);
    let (g, _) = built(&data);
    for id in 0..200 {
        assert_eq!(g.delete(id), DG_OK);
    }
    let path = scratch("saved");
    assert_eq!(g.save(&path, b"file-7"), DG_OK);
    let again = load(&path, b"file-7").unwrap();
    for q in rows(20, 19) {
        assert_eq!(g.search(&q, 10, 64), again.search(&q, 10, 64));
    }
    assert_eq!(again.insert(7000, &data[1]), DG_OK);
    assert_eq!(again.walk(), (1301, 0));
    assert_eq!(load(&path, b"file-8").err(), Some(DG_E_ARG));
    let mut bytes = std::fs::read(&path).unwrap();
    let middle = bytes.len() / 2;
    bytes[middle] ^= 1;
    std::fs::write(&path, bytes).unwrap();
    assert_eq!(load(&path, b"file-7").err(), Some(DG_E_IO));
    std::fs::remove_file(path).unwrap();
}

fn save_beside(g: &G, path: &Path, highest: u64, stop: u32) -> c_int {
    let p = CString::new(path.to_str().unwrap()).unwrap();
    // SAFETY: a live handle, a C string, a tag with its length, a number that nobody writes
    unsafe {
        dg_save_beside(
            g.0,
            p.as_ptr(),
            b"t".as_ptr(),
            1,
            std::ptr::null(),
            0,
            highest,
            &stop,
        )
    }
}

#[test]
fn a_full_snapshot_preserves_neighbor_order_before_catching_up() {
    let data = rows(600, 29);
    let (g, _) = built(&data[..400]);
    let path = scratch("full-snapshot");
    assert_eq!(save_beside(&g, &path, 399, 0), DG_OK);
    let loaded = load(&path, b"t").unwrap();
    std::fs::remove_file(path).unwrap();
    // SAFETY: both handles are live and only this thread uses them.
    let (before, after) = unsafe { (&(*g.0).graph.store, &(*loaded.0).graph.store) };
    let mut original = Vec::new();
    let mut restored = Vec::new();
    for slot in 0..=400 {
        before.links(slot, &mut original);
        after.links(slot, &mut restored);
        assert_eq!(original, restored, "slot {slot}");
    }
    for id in 400..600 {
        assert_eq!(loaded.insert(id, &data[id as usize]), DG_OK);
    }
    relink(&loaded);
    assert_eq!(loaded.walk(), (600, 0));
    assert!(loaded.search(&data[599], 10, 500).contains(&599));
}

#[test]
fn a_save_beside_writes_leaves_out_later_rows_and_stops_when_told() {
    let data = rows(600, 29);
    let (g, _) = built(&data);
    let path = scratch("beside");
    assert_eq!(save_beside(&g, &path, 399, 0), DG_OK);
    let loaded = load(&path, b"t").unwrap();
    assert_eq!(loaded.walk().0, 400);
    // SAFETY: a live handle that only this thread uses
    let graph = unsafe { &(*loaded.0).graph };
    let mut list = Vec::new();
    for slot in 0..graph.store.slots() as u32 {
        graph.store.links(slot, &mut list);
        assert!(
            list.iter()
                .all(|&x| graph.store.state(x) != crate::store::FREE),
            "a link to a slot that was free in the file"
        );
    }
    // the rows left out are free slots, which take rows again
    for id in 400..600 {
        assert_eq!(loaded.insert(id, &data[id as usize]), DG_OK);
    }
    relink(&loaded);
    assert_eq!(loaded.walk(), (600, 0));

    std::fs::remove_file(&path).unwrap();
    assert_eq!(save_beside(&g, &path, 599, 1), DG_E_IO);
    assert!(!path.exists());
}

/// What a save beside writes leaves when a row is deleted and inserted again meanwhile.
#[test]
fn a_file_with_a_row_twice_loads_with_the_row_once() {
    let data = rows(300, 29);
    let (g, _) = built(&data);
    // SAFETY: a live handle that only this thread uses
    let graph = unsafe { &(*g.0).graph };
    let slot = graph.ids.lock()[&7];
    graph.store.set_id(slot, 3);
    // The later copy is the only free slot. Keep an edge to both copies in the file
    // so the test cannot pass just because the graph happened to omit the later copy.
    let other = graph.ids.lock()[&3];
    let source = graph.ids.lock()[&8];
    graph.store.write_links(source, &[slot, other], true);
    let path = scratch("twice");
    assert_eq!(g.save(&path, b"t"), DG_OK);
    let loaded = load(&path, b"t").unwrap();
    std::fs::remove_file(&path).unwrap();
    assert_eq!((loaded.walk().0, loaded.live_slots()), (299, 299));
    // SAFETY: the loaded handle lives through the read and is private to this test.
    let restored = unsafe { &(*loaded.0).graph.store };
    let mut list = Vec::new();
    restored.links(source, &mut list);
    assert_eq!(list, [slot.min(other)]);
    assert_eq!(loaded.insert(7, &data[7]), DG_OK);
    assert_eq!(loaded.delete(3), DG_OK);
    assert_eq!(loaded.insert(3, &data[3]), DG_OK);
    assert_eq!(loaded.delete(3), DG_OK);
    assert_eq!((loaded.walk().0, loaded.live_slots()), (299, 299));
}

#[test]
fn saves_beside_inserts_and_deletes_load() {
    for seed in [31, 37, 41] {
        let data = rows(3000, seed);
        let (g, _) = built(&data[..1000]);
        let path = scratch(&format!("beside-{seed}"));
        let done = AtomicBool::new(false);
        let mut saves = 0;
        std::thread::scope(|s| {
            s.spawn(|| {
                for i in 1000..3000u64 {
                    assert_eq!(g.insert(i, &data[i as usize]), DG_OK);
                    if i % 2 == 0 {
                        assert_eq!(g.delete((i - 1000) / 2), DG_OK);
                    }
                }
                done.store(true, Ordering::SeqCst);
            });
            while !done.load(Ordering::SeqCst) || saves == 0 {
                assert_eq!(save_beside(&g, &path, 1999, 0), DG_OK);
                let loaded = load(&path, b"t").expect("a file that loads");
                let (live, _) = loaded.walk();
                assert!(live <= 2000);
                for q in rows(5, 43) {
                    assert!(loaded.search(&q, 10, 64).iter().all(|&id| id <= 1999));
                }
                saves += 1;
            }
        });
        std::fs::remove_file(path).unwrap();
    }
}

#[test]
fn remap_renames_rows() {
    let data = rows(300, 23);
    let (g, _) = built(&data);
    let remap = |old: &[u64], new: &[u64]| {
        // SAFETY: a live handle and two arrays of the given length
        unsafe { dg_remap(g.0, old.len() as u64, old.as_ptr(), new.as_ptr()) }
    };
    // an old id that is not there is left out
    assert_eq!(remap(&[1, 9999], &[500, 501]), DG_OK);
    assert_eq!(g.search(&data[1], 1, 64), vec![500]);
    assert_eq!(remap(&[500], &[1]), DG_OK);
    assert_eq!(remap(&[1, 2], &[500, 3]), DG_E_ARG);
    assert_eq!(g.search(&data[1], 1, 64), vec![1]);
    // the new ids of a compaction overlap the old ones
    assert_eq!(remap(&[1, 2], &[7, 7]), DG_E_ARG);
    assert_eq!(remap(&[1, 2], &[2, 1]), DG_OK);
    assert_eq!(g.search(&data[1], 1, 64), vec![2]);
    assert_eq!(g.search(&data[2], 1, 64), vec![1]);
}

#[test]
fn inserts_beside_inserts_and_searches() {
    let data = rows(3000, 29);
    let g = G::new(&data, DG_METRIC_COSINE);
    std::thread::scope(|s| {
        for t in 0..4 {
            let (g, data) = (&g, &data);
            s.spawn(move || {
                for i in (t..3000).step_by(4) {
                    assert_eq!(g.insert(i as u64, &data[i]), DG_OK);
                    g.search(&data[i], 10, 32);
                }
            });
        }
    });
    let live = (0..3000).collect();
    assert!(recall(&g, &data, &live, &rows(30, 31)) >= 0.95);
}

#[test]
fn a_panic_is_an_error_and_poisons_the_graph() {
    let data = rows(100, 37);
    let (g, _) = built(&data);
    // SAFETY: a live handle
    let h = unsafe { &*g.0 };
    assert_eq!(
        guard(Some(&h.poisoned), || panic!("on purpose")),
        DG_E_INTERNAL
    );
    assert_eq!(g.insert(500, &data[0]), DG_E_INTERNAL);
}

/// A saved file refuses such an id, so the graph must not take it.
#[test]
fn an_id_past_the_signed_range_is_refused() {
    let data = rows(100, 9);
    let (g, _) = built(&data);
    assert_eq!(g.insert(1 << 63, &data[0]), DG_E_ARG);
    let (old, new) = ([1u64], [u64::MAX]);
    // SAFETY: a live handle and one id each
    let code = unsafe { dg_remap(g.0, 1, old.as_ptr(), new.as_ptr()) };
    assert_eq!(code, DG_E_ARG);
}

/// Embeddings often share a direction (their mean has a length near 1). A start point at that mean is close to every row, so pruning drops
/// real links in favour of it, and rows become unreachable.
#[test]
fn rows_around_a_common_direction_stay_reachable() {
    let mut s = 5u64;
    let mut next = move || {
        s ^= s << 13;
        s ^= s >> 7;
        s ^= s << 17;
        (s >> 40) as f32 / (1u64 << 24) as f32 - 0.5
    };
    let data: Vec<Vec<f32>> = (0..4000)
        .map(|_| (0..DIM).map(|_| 0.47 + next()).collect())
        .collect();
    let (g, _) = built(&data);
    let (live, unreached) = g.walk();
    assert_eq!(live, 4000);
    assert!(
        unreached <= 20,
        "{unreached} of {live} rows cannot be reached"
    );
}

#[test]
fn every_width_searches_deletes_saves_and_loads() {
    let data = rows(2000, 41);
    let queries = rows(50, 43);
    // fewer bits order the candidates worse, so more of them are compared again
    for (bits, candidates) in [(32, 30), (16, 30), (8, 30), (4, 30), (2, 60), (1, 300)] {
        for metric in [DG_METRIC_COSINE, DG_METRIC_L2, DG_METRIC_DOT] {
            let g = G::with_bits(&data, metric, bits);
            std::thread::scope(|s| {
                for t in 0..4 {
                    let (g, data) = (&g, &data);
                    s.spawn(move || {
                        for i in (t..2000).step_by(4) {
                            assert_eq!(g.insert(i as u64, &data[i]), DG_OK);
                        }
                    });
                }
            });
            let mut live: HashSet<u64> = (0..2000).collect();
            for id in (0..2000).step_by(3) {
                assert_eq!(g.delete(id), DG_OK);
                live.remove(&id);
            }
            let (walked, unreached) = g.walk();
            assert_eq!(walked, live.len() as u64, "{bits} bits");
            assert!(
                unreached <= 10,
                "{bits} bits: {unreached} rows cannot be reached"
            );
            // rows of other lengths differ in one more number
            let candidates = candidates * if metric == DG_METRIC_DOT { 2 } else { 1 };
            let found = recall_of(&g, &data, &live, &queries, candidates, metric);
            assert!(
                found >= 0.95,
                "{bits} bits, metric {metric}: recall {found}"
            );
            if metric == DG_METRIC_L2 {
                continue;
            }
            let path = scratch("width");
            assert_eq!(g.save(&path, b"w"), DG_OK);
            let again = load_as(&path, b"w", metric).unwrap();
            for q in &queries {
                assert_eq!(g.search(q, 10, 64), again.search(q, 10, 64), "{bits} bits");
            }
            assert_eq!(again.insert(9000, &data[1]), DG_OK);
            std::fs::remove_file(path).unwrap();
        }
    }
}

/// `n` rows of lengths from 1 to `longest`: half of them of each, or spread evenly.
fn uneven(n: usize, seed: u64, longest: f32, half: bool) -> Vec<Vec<f32>> {
    let mut data = rows(n, seed);
    for (i, v) in data.iter_mut().enumerate() {
        let part = (i * 7919 % 1009) as f32 / 1008.0;
        let part = if half { part.round() } else { part };
        let length = v.iter().map(|x| x * x).sum::<f32>().sqrt();
        let to = 1.0 + (longest - 1.0) * part;
        v.iter_mut().for_each(|x| *x *= to / length);
    }
    data
}

#[test]
fn dot_products_of_rows_of_any_length() {
    for (longest, half) in [(1.0, false), (4.0, false), (16.0, true), (100.0, false)] {
        let mut data = uneven(5100, 41, longest, half);
        let queries = data.split_off(5000);
        // the codes are made from rows that are not among the longest
        let mut sample = data.clone();
        sample.sort_by_key(|v| v.iter().map(|x| x * x).sum::<f32>().to_bits());
        for bits in [32, 16, 8] {
            dot_products_of(&data, &queries, &sample[..4900], bits, longest);
        }
    }
}

fn dot_products_of(
    data: &[Vec<f32>],
    queries: &[Vec<f32>],
    sample: &[Vec<f32>],
    bits: u32,
    longest: f32,
) {
    let g = G::with_bits(sample, DG_METRIC_DOT, bits);
    for (i, v) in data.iter().enumerate() {
        assert_eq!(g.insert(i as u64, v), DG_OK);
    }
    let mut live: HashSet<u64> = (0..data.len() as u64).collect();
    for again in [false, true] {
        // short rows are on a path as well as long ones
        assert_eq!(
            g.walk(),
            (live.len() as u64, 0),
            "{bits}, 1 to {longest}, {again}"
        );
        let found = recall_of(&g, data, &live, queries, 30, DG_METRIC_DOT);
        assert!(
            found >= 0.95,
            "{bits}, 1 to {longest}, {again}: recall {found}"
        );
        for id in (0..data.len() as u64).step_by(3) {
            if live.remove(&id) {
                assert_eq!(g.delete(id), DG_OK);
            }
        }
    }
}

/// Deletes beside deletes, inserts, and searches: no search that starts after a delete finds the row, no row is lost, and the graph stays good.
#[test]
fn deletes_beside_deletes_inserts_and_searches() {
    const THREADS: usize = 4;
    let n = 3000usize;
    let data = rows(3 * n, 41);
    for bits in [32, 16, 8, 1] {
        let g = G::with_bits(&data[..n], DG_METRIC_COSINE, bits);
        (0..n).for_each(|i| assert_eq!(g.insert(i as u64, &data[i]), DG_OK));
        for round in 0..2 {
            let (gone, fresh) = (round * n, (round + 1) * n);
            std::thread::scope(|s| {
                for t in 0..THREADS {
                    let (g, data) = (&g, &data);
                    s.spawn(move || {
                        for i in (t..n).step_by(THREADS) {
                            // all but every tenth row goes, and as many come
                            if i % 10 != 0 {
                                assert_eq!(g.delete((gone + i) as u64), DG_OK);
                                assert_eq!(g.insert((fresh + i) as u64, &data[fresh + i]), DG_OK);
                                let found = g.search(&data[gone + i], 10, 50);
                                assert!(!found.contains(&((gone + i) as u64)));
                                assert!(!found.is_empty());
                            }
                        }
                        for i in (t..n).step_by(THREADS).filter(|i| i % 10 == 0) {
                            assert_eq!(g.insert((fresh + i) as u64, &data[fresh + i]), DG_OK);
                            assert_eq!(g.delete((gone + i) as u64), DG_OK);
                        }
                    });
                }
            });
        }
        let live: HashSet<u64> = (2 * n as u64..3 * n as u64).collect();
        let (rows, lost) = g.walk();
        assert_eq!(rows, n as u64);
        assert!(lost < 10, "{lost} rows are lost at {bits} bits");
        let found = recall(&g, &data, &live, &data[2 * n..2 * n + 200]);
        assert!(
            found > if bits >= 8 { 0.95 } else { 0.6 },
            "{bits} bits: {found}"
        );
    }
}

/// A delete that comes while its row is being inserted: after both, either the graph has the row and its id, or neither. A row without an id would
/// stay in the answers until its slot is used again.
#[test]
fn a_delete_waits_for_the_insert_of_its_row() {
    let data = rows(100, 47);
    let g = G::with_bits(&data, DG_METRIC_COSINE, 8);
    (1..100).for_each(|i| assert_eq!(g.insert(i as u64, &data[i]), DG_OK));
    let both = std::sync::Barrier::new(2);
    // counted, as a thread that panics would leave the other at the barrier
    let mut wrong = 0;
    std::thread::scope(|s| {
        s.spawn(|| {
            for round in 0..20_000 {
                both.wait();
                // at another moment of the insert each time
                (0..round % 200).for_each(|_| std::hint::spin_loop());
                g.delete(0);
                both.wait();
            }
        });
        for _ in 0..20_000 {
            both.wait();
            wrong += (g.insert(0, &data[0]) != DG_OK) as usize;
            both.wait();
            // the other thread waits for the next round
            let live = g.live_slots();
            let known = g.delete(0) == DG_OK;
            wrong += (live != 99 + known as usize) as usize;
        }
    });
    assert_eq!(wrong, 0);
}

#[test]
fn another_width_than_the_six_is_refused() {
    let sample = [1.0f32; DIM];
    for bits in [0, 3, 12, 24, 64] {
        let mut h = std::ptr::null_mut();
        // SAFETY: the sample holds one row
        let code = unsafe {
            dg_create(
                DIM as u32,
                DG_METRIC_COSINE,
                28,
                32,
                100,
                1.2,
                bits,
                sample.as_ptr(),
                1,
                &mut h,
            )
        };
        assert_eq!(code, DG_E_ARG);
    }
}

/// recall@10 of a walk alone, nothing compared again, and the distances it reports, against the exact ones.
#[test]
fn full_and_half_codes_rank_without_a_second_look() {
    let data = rows(3000, 41);
    let queries = rows(50, 43);
    for metric in [DG_METRIC_COSINE, DG_METRIC_L2] {
        for (bits, least, close) in [(32, 0.98, 1e-5), (16, 0.98, 2e-3)] {
            let g = G::with_bits(&data, metric, bits);
            for (i, v) in data.iter().enumerate() {
                assert_eq!(g.insert(i as u64, v), DG_OK);
            }
            let exact = |a: &[f32], b: &[f32]| -> f64 {
                if metric == DG_METRIC_COSINE {
                    cosine(a, b)
                } else {
                    let pairs = a.iter().zip(b);
                    pairs.map(|(x, y)| f64::from(x - y).powi(2)).sum()
                }
            };
            let mut hit = 0;
            for q in &queries {
                let mut all: Vec<(f64, u64)> =
                    (0..3000).map(|i| (exact(q, &data[i]), i as u64)).collect();
                all.sort_by(|a, b| a.partial_cmp(b).unwrap());
                let (mut ids, mut d, mut n) = ([0u64; 10], [0f32; 10], 0u32);
                // SAFETY: a live handle, a query of DIM floats, outputs of 10 entries
                let code = unsafe {
                    dg_search(
                        g.0,
                        q.as_ptr(),
                        10,
                        100,
                        ids.as_mut_ptr(),
                        d.as_mut_ptr(),
                        &mut n,
                    )
                };
                assert_eq!((code, n), (DG_OK, 10));
                for (id, d) in ids.iter().zip(d) {
                    let e = exact(q, &data[*id as usize]);
                    assert!(
                        (f64::from(d) - e).abs() <= close * e.max(0.1),
                        "{bits}: {d} {e}"
                    );
                }
                hit += all[..10].iter().filter(|x| ids.contains(&x.1)).count();
            }
            let found = hit as f64 / 500.0;
            assert!(
                found >= least,
                "{bits} bits, metric {metric}: recall {found}"
            );
        }
    }
}

#[test]
fn a_row_takes_its_code_its_links_and_nine_bytes() {
    let data = rows(300, 41);
    // 48 dimensions; codes lie in steps of 16 bytes; 32 links and their count; 9 bytes of state and id. The start point has a slot too
    for (bits, code) in [(32, 192), (16, 96), (8, 64), (4, 48), (2, 16), (1, 16)] {
        for metric in [DG_METRIC_COSINE, DG_METRIC_L2] {
            let g = G::with_bits(&data, metric, bits);
            for (i, v) in data.iter().enumerate() {
                assert_eq!(g.insert(i as u64, v), DG_OK);
            }
            let (mut live, mut bytes) = (0, 0);
            // SAFETY: a live handle and two places
            assert_eq!(unsafe { dg_stats(g.0, &mut live, &mut bytes) }, DG_OK);
            if bits >= 8 {
                assert_eq!(
                    (live, bytes),
                    (300, 301 * (code + 33 * 4 + 9)),
                    "{bits} bits"
                );
            } else {
                assert!(
                    bytes <= 301 * (code * 3 + 33 * 4 + 9),
                    "{bits} bits: {bytes}"
                );
            }
        }
    }
}

/// A window of 1,000 rows that moves on, the oldest row deleted for each new one: at 8 bits the graph stays as good as one that is built anew
/// from the rows of that moment, whose codes know them.
#[test]
fn eight_bit_codes_stay_good_while_the_data_moves() {
    const WINDOW: usize = 1000;
    let base = rows(4000, 5);
    // the spread of one value of `rows` is about 0.34
    let way = |d: usize| if d.is_multiple_of(2) { 0.34f32 } else { -0.34 };
    for metric in [DG_METRIC_L2, DG_METRIC_COSINE] {
        for (mode, far) in [("steady", 0.004f32), ("jump", 40.0)] {
            let data: Vec<Vec<f32>> = (0..4000)
                .map(|i| {
                    let moved = match mode {
                        "steady" => far * i as f32,
                        _ if i >= 2000 => far,
                        _ => 0.0,
                    };
                    let v = base[i].iter().enumerate();
                    v.map(|(d, x)| x + moved * way(d)).collect()
                })
                .collect();
            let g = G::with_bits(&data[..WINDOW], metric, 8);
            for (i, v) in data.iter().enumerate() {
                assert_eq!(g.insert(i as u64, v), DG_OK);
                if i >= WINDOW {
                    assert_eq!(g.delete((i - WINDOW) as u64), DG_OK);
                }
            }
            let first = data.len() - WINDOW;
            let fresh = G::with_bits(&data[first..], metric, 8);
            for (i, v) in data.iter().enumerate().skip(first) {
                assert_eq!(fresh.insert(i as u64, v), DG_OK);
            }
            let live: HashSet<u64> = (first as u64..data.len() as u64).collect();
            let queries: Vec<Vec<f32>> = (0..60)
                .map(|q| {
                    let (x, y) = (
                        &data[data.len() - 1 - q * 3],
                        &data[data.len() - 21 - q * 3],
                    );
                    x.iter().zip(y).map(|(x, y)| 0.6 * x + 0.4 * y).collect()
                })
                .collect();
            let old = recall_of(&g, &data, &live, &queries, 30, metric);
            let new = recall_of(&fresh, &data, &live, &queries, 30, metric);
            assert!(
                old >= new - 0.02 && old >= 0.95,
                "metric {metric}, {mode}: recall {old}, of a new graph {new}"
            );
        }
    }
}

/// Rows from the smallest to the largest numbers of a float: each finds itself, and the ordinary rows are found beside them.
#[test]
fn rows_of_any_size_live_side_by_side() {
    let mut data = rows(1000, 77);
    for (i, x) in [1e-45f32, 1e-30, 1e18, 1e20, 3e38].into_iter().enumerate() {
        data[100 + i] = (0..DIM).map(|d| if d % 5 == i { x } else { -x }).collect();
    }
    let queries = rows(50, 79);
    for metric in [DG_METRIC_L2, DG_METRIC_COSINE] {
        let g = G::with_bits(&data, metric, 8);
        for (i, v) in data.iter().enumerate() {
            assert_eq!(g.insert(i as u64, v), DG_OK, "row {i}");
        }
        let live: HashSet<u64> = (0..data.len() as u64).collect();
        assert_eq!(g.walk(), (1000, 0), "metric {metric}");
        let found = recall_of(&g, &data, &live, &queries, 30, metric);
        assert!(found >= 0.95, "metric {metric}: recall {found}");
        for i in 0..5u64 {
            // for l2 the rows of tiny numbers are both zero to a code, as they are to any distance in f32
            let near = g.search(&data[100 + i as usize], 30, 64);
            assert!(
                near.contains(&(100 + i)),
                "metric {metric}, row {i}: {near:?}"
            );
        }
    }
}

/// Data that moves away from the rows the codes were trained on: a window of 1,000 rows, each new row a bit further, the oldest deleted.
/// Prints recall@10 of the graph beside a new one trained on the rows of that moment.
#[test]
#[ignore = "a measurement"]
fn moving_data() {
    const WINDOW: usize = 1000;
    let bits: u32 = std::env::var("DRIFT_BITS").unwrap().parse().unwrap();
    let base = rows(9000, 5);
    let at = |mode: &str, i: usize| -> Vec<f32> {
        // the spread of one value of `rows` is about 0.34
        let t = i as f32 / WINDOW as f32;
        base[i]
            .iter()
            .enumerate()
            .map(|(d, &v)| {
                let a = if d % 2 == 0 { 0.34 } else { -0.34 };
                let b = if d % 3 == 0 { 0.34 } else { -0.34 };
                v + match mode {
                    "still" => 0.0,
                    "line 0.25" => 0.25 * t * a,
                    "line 1" => t * a,
                    "line 4" => 4.0 * t * a,
                    // a common direction of fixed length that turns into another one
                    _ => 2.0 * (a * (1.0 - t / 8.0) + b * t / 8.0),
                }
            })
            .collect()
    };
    for metric in [DG_METRIC_L2, DG_METRIC_COSINE] {
        for mode in ["still", "line 0.25", "line 1", "line 4", "turn"] {
            let data: Vec<Vec<f32>> = (0..9000).map(|i| at(mode, i)).collect();
            let g = G::with_bits(&data[..WINDOW], metric, bits);
            let mut live: HashSet<u64> = HashSet::new();
            let mut line = String::new();
            for i in 0..9000 {
                assert_eq!(g.insert(i as u64, &data[i]), DG_OK);
                live.insert(i as u64);
                if i >= WINDOW {
                    assert_eq!(g.delete((i - WINDOW) as u64), DG_OK);
                    live.remove(&((i - WINDOW) as u64));
                }
                if [999, 1999, 2999, 4999, 8999].contains(&i) {
                    // queries like the rows of now, none of them a row
                    let queries: Vec<Vec<f32>> = (0..60)
                        .map(|q| {
                            let (x, y) = (&data[i - q * 3], &data[i - q * 3 - 20]);
                            x.iter().zip(y).map(|(x, y)| 0.6 * x + 0.4 * y).collect()
                        })
                        .collect();
                    let old = recall_of(&g, &data, &live, &queries, 30, metric);
                    let now: Vec<Vec<f32>> = (0..WINDOW)
                        .map(|j| data[i + 1 - WINDOW + j].clone())
                        .collect();
                    let f = G::with_bits(&now, metric, bits);
                    for (j, v) in now.iter().enumerate() {
                        assert_eq!(f.insert((i + 1 - WINDOW + j) as u64, v), DG_OK);
                    }
                    let new = recall_of(&f, &data, &live, &queries, 30, metric);
                    line += &format!(" {old:.3}/{new:.3} ({} cut off)", g.walk().1);
                }
            }
            let m = if metric == DG_METRIC_L2 {
                "l2"
            } else {
                "cosine"
            };
            println!("RES {bits} bit | {m} | {mode} |{line}");
        }
    }
}

#[test]
fn the_nearest_among_some_rows_are_found_without_the_graph() {
    let data = rows(2_000, 11);
    for bits in [32, 16, 8, 4, 2, 1] {
        let g = G::with_bits(&data, DG_METRIC_COSINE, bits);
        for (i, v) in data.iter().enumerate() {
            assert_eq!(g.insert(i as u64, v), DG_OK);
        }
        assert_eq!(g.delete(30), DG_OK);
        // one row in ten, one of them twice, one that is deleted, and one that never was
        let mut among: Vec<u64> = (0..2_000).step_by(10).collect();
        among.extend([40, 1_000_000]);
        // as many as a search ranks for 10
        let asked = if bits == 1 { 100 } else { 30 };
        let (mut hits, mut wanted) = (0, 0);
        for q in rows(20, 12) {
            let mut exact: Vec<u64> = among[..200].iter().copied().filter(|i| *i != 30).collect();
            exact.sort_by(|a, b| {
                cosine(&data[*a as usize], &q).total_cmp(&cosine(&data[*b as usize], &q))
            });
            let found = g.nearest_among(&q, &among, asked);
            assert_eq!(found.iter().collect::<HashSet<_>>().len(), asked);
            assert!(found.iter().all(|i| *i != 30 && among.contains(i)));
            hits += exact[..10].iter().filter(|i| found.contains(i)).count();
            wanted += 10;
        }
        // at 48 dimensions a code of 2 bits tells little
        let least = if bits == 2 { 90 } else { 95 };
        assert!(
            hits * 100 >= wanted * least,
            "{bits} bits: {hits} of {wanted}"
        );
        assert_eq!(g.nearest_among(&data[0], &among, 1_000).len(), 199);
        assert!(g.nearest_among(&data[0], &[], 5).is_empty());
    }
}
