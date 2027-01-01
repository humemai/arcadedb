//! DiskANN3 as a graph that ArcadeDB's vector index can sit on, behind a small C interface that Java calls through FFM.
//!
//! The graph holds codes (the rows themselves at 32 and 16 bits) and links in memory and knows rows by the caller's `u64` id only. The vectors stay with the caller, who reads them
//! again to rank a search's answer exactly.
//!
//! Every export returns a code (`DG_OK` or a negative one) and runs inside `catch_unwind`. After a panic the handle answers `DG_E_INTERNAL` to
//! everything but `dg_close`: a `parking_lot` lock does not mark the state it guarded, so nothing of it is trusted again.
//!
//! Threads: none are started here. Inserts and deletes run beside each other and beside searches; remap, walk, relink, and save run alone among writes;
//! searches never wait for a writer's lock. `dg_save_beside` shares the writes lock with inserts and deletes, for a chunk of slots at a time. `dg_close` must run alone.

mod codes;
mod graph;
mod persist;
mod store;

#[cfg(test)]
mod tests;

use codes::Coder;
use diskann::graph::search::Knn;
use diskann_utils::views::rowmajor;
use diskann_vector::distance::Metric;
use graph::{Graph, Insertion, freeze_start};
use persist::{Beside, LoadError, MAX_TAG, Settings};
use std::cell::RefCell;
use std::collections::HashMap;
use std::ffi::{CStr, c_char, c_int};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use store::Store;

pub const DG_ABI_VERSION: u32 = 9;
pub const DG_OK: c_int = 0;
pub const DG_E_ARG: c_int = -1;
pub const DG_E_NOT_FOUND: c_int = -2;
pub const DG_E_EXISTS: c_int = -3;
pub const DG_E_IO: c_int = -6;
pub const DG_E_FULL: c_int = -7;
pub const DG_E_INTERNAL: c_int = -8;

pub const DG_METRIC_L2: c_int = 0;
pub const DG_METRIC_COSINE: c_int = 1;
pub const DG_METRIC_DOT: c_int = 2;

fn similarity(metric: c_int) -> Option<Metric> {
    match metric {
        DG_METRIC_L2 => Some(Metric::L2),
        DG_METRIC_COSINE => Some(Metric::Cosine),
        DG_METRIC_DOT => Some(Metric::InnerProduct),
        _ => None,
    }
}

type R<T> = Result<T, (c_int, String)>;

fn arg<T>(m: impl Into<String>) -> R<T> {
    Err((DG_E_ARG, m.into()))
}

fn internal(m: impl std::fmt::Display) -> (c_int, String) {
    (DG_E_INTERNAL, m.to_string())
}

thread_local! {
    static LAST_ERROR: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) };
}

/// The one place where results and panics become codes.
fn guard(poisoned: Option<&AtomicBool>, f: impl FnOnce() -> R<()>) -> c_int {
    if poisoned.is_some_and(|p| p.load(Ordering::SeqCst)) {
        return fail(
            DG_E_INTERNAL,
            "an earlier call panicked: only dg_close works on this graph",
        );
    }
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(())) => DG_OK,
        Ok(Err((code, message))) => fail(code, &message),
        Err(panic) => {
            if let Some(p) = poisoned {
                p.store(true, Ordering::SeqCst);
            }
            let what = panic
                .downcast_ref::<&str>()
                .copied()
                .or_else(|| panic.downcast_ref::<String>().map(String::as_str));
            fail(
                DG_E_INTERNAL,
                &format!("panic: {}", what.unwrap_or("unknown")),
            )
        }
    }
}

fn fail(code: c_int, message: &str) -> c_int {
    LAST_ERROR.with_borrow_mut(|e| {
        e.clear();
        e.extend(message.bytes().filter(|&b| b != 0));
        e.push(0);
    });
    code
}

pub struct Handle {
    graph: Graph,
    settings: Settings,
    poisoned: AtomicBool,
    /// what the caller saved beside a loaded graph, until it takes it
    payload: parking_lot::Mutex<Vec<u8>>,
}

impl Handle {
    fn prepared<'a>(&self, v: &'a [f32]) -> R<std::borrow::Cow<'a, [f32]>> {
        prepared(self.graph.coder.similarity, v)
    }
}

fn length_of(v: &[f32]) -> f64 {
    v.iter().map(|x| f64::from(*x).powi(2)).sum::<f64>().sqrt()
}

/// Unit length for cosine; every component finite.
fn prepared(similarity: Metric, v: &[f32]) -> R<std::borrow::Cow<'_, [f32]>> {
    if v.iter().any(|x| !x.is_finite()) {
        return arg("a vector component is not finite");
    }
    if similarity != Metric::Cosine {
        return Ok(v.into());
    }
    let norm = v.iter().map(|x| f64::from(*x).powi(2)).sum::<f64>().sqrt();
    if norm == 0.0 {
        return arg("a zero vector has no cosine");
    }
    Ok(v.iter()
        .map(|x| (f64::from(*x) / norm) as f32)
        .collect::<Vec<_>>()
        .into())
}

fn graph_config(s: Settings, metric: Metric) -> R<diskann::graph::Config> {
    use diskann::graph::config::{Builder, MaxDegree};
    if s.max_degree > 4096 || s.degree == 0 || s.degree > s.max_degree || s.l_build == 0 {
        return arg("degree, max_degree, or l_build out of range");
    }
    let mut b = Builder::new(
        s.degree,
        MaxDegree::new(s.max_degree),
        s.l_build,
        metric.into(),
    );
    b.alpha(s.alpha);
    // without it, rows of one kind occlude each other: of many equal vectors most are on no path after deletes
    b.saturate_after_prune(true);
    b.build()
        .map_err(|e| (DG_E_ARG, format!("graph config: {e}")))
}

fn assemble(
    store: Store,
    coder: Coder,
    settings: Settings,
    ids: HashMap<u64, u32>,
) -> R<Box<Handle>> {
    let config = graph_config(settings, coder.metric())?;
    Ok(Box::new(Handle {
        graph: Graph {
            store,
            coder,
            config,
            ids: parking_lot::Mutex::new(ids),
            writes: parking_lot::RwLock::new(()),
            turns: Default::default(),
            names: parking_lot::RwLock::new(()),
        },
        settings,
        poisoned: AtomicBool::new(false),
        payload: parking_lot::Mutex::default(),
    }))
}

/// Rows the start point is chosen from.
const START_SAMPLE: usize = 1000;

/// Makes the quantizer from the sample, and the start point: a copy of one sampled row, the one closest to the mean of up to
/// [`START_SAMPLE`] of them. A copy in a slot of its own, never a result: deleting that row leaves the start point, and every path from it, in
/// place, but the row's code then stays in memory and in saved files until the graph is built anew.
///
/// A real row, because both made-up points failed on one shape of data. The mean is close to every row of embeddings that share a direction,
/// so pruning drops real links in favour of it (768d text embeddings: about 4% of rows unreachable). The zero vector is equally far from all
/// rows, and lost recall for queries unlike the data.
fn create(
    dim: usize,
    similarity: Metric,
    settings: Settings,
    width: u32,
    sample: &[f32],
) -> R<Box<Handle>> {
    let rows = sample.len() / dim;
    let mut unit = Vec::with_capacity(sample.len());
    for row in sample.chunks_exact(dim) {
        unit.extend_from_slice(&prepared(similarity, row)?);
    }
    let view = rowmajor::Ref::try_from_data(&unit, rows, dim)
        .map_err(|e| (DG_E_ARG, format!("sample: {e}")))?;
    let Some(kind) = codes::kind(width) else {
        return arg("a code width is 32, 16, 8, 4, 2, or 1 bits");
    };
    let coder = Coder::train(kind, similarity, view).map_err(internal)?;
    // pseudo-random with a fixed seed, not every n-th row: data with a period would give a sample of one kind
    let mut x: u64 = 0x9E37_79B9_7F4A_7C15;
    let mut order: Vec<usize> = (0..rows).collect();
    let take = rows.min(START_SAMPLE);
    for i in 0..take {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        order.swap(i, i + (x % (rows - i) as u64) as usize);
    }
    let row = |i: usize| &unit[i * dim..(i + 1) * dim];
    let mut mean = vec![0.0f32; dim];
    for &i in &order[..take] {
        mean.iter_mut()
            .zip(row(i))
            .for_each(|(m, &v)| *m += v / take as f32);
    }
    // cosine: the largest dot product with the mean; else the smallest distance to it, for dot products too: a row far out is on the way to
    // few others
    let score = |r: &[f32]| -> f32 {
        let pairs = r.iter().zip(&mean);
        if similarity == Metric::Cosine {
            pairs.map(|(a, b)| a * b).sum()
        } else {
            -pairs.map(|(a, b)| (a - b) * (a - b)).sum::<f32>()
        }
    };
    let Some(best) = order[..take]
        .iter()
        .max_by(|&&a, &&b| score(row(a)).total_cmp(&score(row(b))))
    else {
        return arg("the sample holds no row");
    };
    let start = row(*best).to_vec();
    let store = Store::new(coder.code_bytes(), settings.max_degree).map_err(|e| (DG_E_FULL, e))?;
    let handle = assemble(store, coder, settings, HashMap::new())?;
    freeze_start(&handle.graph, &start).map_err(internal)?;
    Ok(handle)
}

/// # Safety
/// `p` is null or points to `n` values that live for the call.
unsafe fn slice<'a, T>(p: *const T, n: usize) -> R<&'a [T]> {
    if p.is_null() {
        return if n == 0 { Ok(&[]) } else { arg("null pointer") };
    }
    // SAFETY: by the contract above
    Ok(unsafe { std::slice::from_raw_parts(p, n) })
}

/// # Safety
/// `p` is null or a NUL-terminated string that lives for the call.
unsafe fn path<'a>(p: *const c_char) -> R<&'a Path> {
    if p.is_null() {
        return arg("null path");
    }
    // SAFETY: by the contract above
    let s = unsafe { CStr::from_ptr(p) };
    s.to_str()
        .map(Path::new)
        .or_else(|_| arg("a path that is not UTF-8"))
}

/// # Safety
/// `h` is null or a handle from `dg_create` or `dg_load` that is not closed.
unsafe fn with(h: *const Handle, f: impl FnOnce(&Handle) -> R<()>) -> c_int {
    // SAFETY: by the contract above
    let h = unsafe { h.as_ref() };
    guard(h.map(|h| &h.poisoned), || match h {
        Some(h) => f(h),
        None => arg("null graph"),
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn dg_abi_version() -> u32 {
    DG_ABI_VERSION
}

/// The memory that all graphs of the process may take, in bytes: their slots and maps of ids. Above it an insert, a load, or a new graph is
/// `DG_E_FULL`; what is there stays.
#[unsafe(no_mangle)]
pub extern "C" fn dg_limit(bytes: u64) {
    store::ALL.limit(usize::try_from(bytes).unwrap_or(usize::MAX));
}

/// `DG_E_FULL` when so many rows more would not fit into the memory of [`dg_limit`] now. It keeps no place for them.
///
/// # Safety
/// `h` is a live handle.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_room(h: *const Handle, rows: u64) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            let rows = usize::try_from(rows).unwrap_or(usize::MAX);
            h.graph
                .store
                .room(rows)
                .map_err(|e| (DG_E_FULL, format!("room for {rows} rows: {e}")))
        })
    }
}

/// The text of the last error on the calling thread; valid until the next failing call on it.
#[unsafe(no_mangle)]
pub extern "C" fn dg_last_error() -> *const c_char {
    catch_unwind(|| {
        LAST_ERROR.with_borrow(|e| {
            if e.is_empty() {
                c"".as_ptr()
            } else {
                e.as_ptr().cast()
            }
        })
    })
    .unwrap_or(c"".as_ptr())
}

/// An empty graph. `sample` is `rows` vectors of `dim` floats that the codes, of `code_bits` bits per
/// dimension (32, 16, 8, 4, 2, or 1), and the start point are made from. At 32 and 16 bits a code is the row itself and only the start point
/// (and, for dot products, the longest row) comes from the sample.
///
/// # Safety
/// `sample` holds `rows * dim` floats; `out` is a place for one pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_create(
    dim: u32,
    metric: c_int,
    degree: u32,
    max_degree: u32,
    l_build: u32,
    alpha: f32,
    code_bits: u32,
    sample: *const f32,
    rows: u64,
    out: *mut *mut Handle,
) -> c_int {
    guard(None, || {
        let dim = dim as usize;
        if dim == 0 || dim > 1 << 16 || rows == 0 || rows > 1 << 24 || out.is_null() {
            return arg("dg_create: dim, rows, or out out of range");
        }
        let Some(similarity) = similarity(metric) else {
            return arg("dg_create: unknown metric");
        };
        if !alpha.is_finite() {
            return arg("dg_create: alpha out of range");
        }
        let settings = Settings {
            degree: degree as usize,
            max_degree: max_degree as usize,
            l_build: l_build as usize,
            alpha,
        };
        // SAFETY: by this function's contract
        let sample = unsafe { slice(sample, rows as usize * dim) }?;
        let handle = create(dim, similarity, settings, code_bits, sample)?;
        // SAFETY: not null, and a place for a pointer by this function's contract
        unsafe { out.write(Box::into_raw(handle)) };
        Ok(())
    })
}

/// # Safety
/// `h` is a live handle and `vector` holds the graph's dimension of floats.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_insert(h: *const Handle, id: u64, vector: *const f32) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            let v = slice(vector, h.graph.coder.dim())?;
            if id > i64::MAX as u64 {
                return arg("dg_insert: an id of 2^63 or more");
            }
            match h.graph.insert(id, &h.prepared(v)?).map_err(internal)? {
                Insertion::Done => Ok(()),
                Insertion::Exists => Err((DG_E_EXISTS, format!("id {id} is in the graph"))),
                Insertion::Full => Err((DG_E_FULL, "no memory for more slots".into())),
            }
        })
    }
}

/// # Safety
/// `h` is a live handle.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_delete(h: *const Handle, id: u64) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| match h.graph.delete(id).map_err(internal)? {
            true => Ok(()),
            false => Err((DG_E_NOT_FOUND, format!("id {id} is not in the graph"))),
        })
    }
}

/// The nearest rows by their codes, nearest first: at most `k`, and `*n` of them. The distances are the codes' estimates of the database's:
/// squared L2, `1 - cosine`, or `-(1 + dot) / 2`.
///
/// # Safety
/// `h` is a live handle; `query` holds the dimension of floats; `ids` and `distances` have room for `k`; `n` is a place for one number.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_search(
    h: *const Handle,
    query: *const f32,
    k: u32,
    effort: u32,
    ids: *mut u64,
    distances: *mut f32,
    n: *mut u32,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if k == 0 || ids.is_null() || distances.is_null() || n.is_null() {
                return arg("dg_search: k or an output is missing");
            }
            let q = slice(query, h.graph.coder.dim())?;
            let length = length_of(q);
            let q = h.prepared(q)?;
            // no answer is longer than the graph, so larger numbers only allocate
            let slots = h.graph.store.slots();
            let (k_in, effort) = ((k as usize).min(slots), (effort as usize).min(slots));
            let knn = Knn::new(effort.max(k_in), Some(1))
                .map_err(|e| (DG_E_ARG, format!("search: {e}")))?;
            let ids = std::slice::from_raw_parts_mut(ids, k as usize);
            let distances = std::slice::from_raw_parts_mut(distances, k as usize);
            let found = h
                .graph
                .search(&q, knn, &mut ids[..k_in], &mut distances[..k_in])
                .map_err(internal)?;
            for d in &mut distances[..found] {
                *d = h.graph.coder.in_database_scale(length, *d);
            }
            n.write(found as u32);
            Ok(())
        })
    }
}

/// The nearest of the `count` rows `among` by their codes, nearest first, each compared: at most `k`, and `*n` of them. For a filter that few rows
/// pass, where a walk of the graph would meet hardly any.
///
/// # Safety
/// As [`dg_search`]; `among` holds `count` ids.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_nearest_among(
    h: *const Handle,
    query: *const f32,
    count: u64,
    among: *const u64,
    k: u32,
    ids: *mut u64,
    distances: *mut f32,
    n: *mut u32,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if k == 0 || ids.is_null() || distances.is_null() || n.is_null() {
                return arg("dg_nearest_among: k or an output is missing");
            }
            let q = slice(query, h.graph.coder.dim())?;
            let length = length_of(q);
            let q = h.prepared(q)?;
            let among = slice(among, count as usize)?;
            let k = (k as usize).min(among.len());
            let ids = std::slice::from_raw_parts_mut(ids, k);
            let distances = std::slice::from_raw_parts_mut(distances, k);
            let found = h
                .graph
                .nearest_among(&q, among, ids, distances)
                .map_err(internal)?;
            for d in &mut distances[..found] {
                *d = h.graph.coder.in_database_scale(length, *d);
            }
            n.write(found as u32);
            Ok(())
        })
    }
}

/// # Safety
/// `h` is a live handle; `old` and `new` hold `count` ids each.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_remap(
    h: *const Handle,
    count: u64,
    old: *const u64,
    new: *const u64,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            let old = slice(old, count as usize)?;
            let new = slice(new, count as usize)?;
            if new.iter().any(|&id| id > i64::MAX as u64) {
                return arg("dg_remap: an id of 2^63 or more");
            }
            h.graph.remap(old, new).map_err(|m| (DG_E_ARG, m))
        })
    }
}

/// The live rows, and those of them that no path from the start point reaches.
///
/// # Safety
/// `h` is a live handle; `live` and `unreached` are places for one number each.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_walk(h: *const Handle, live: *mut u64, unreached: *mut u64) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if live.is_null() || unreached.is_null() {
                return arg("dg_walk: an output is missing");
            }
            let (l, u) = h.graph.walk();
            live.write(l as u64);
            unreached.write(u as u64);
            Ok(())
        })
    }
}

/// Gives the rows that no path from the start point reaches a link; `*linked` is how many links that took.
///
/// # Safety
/// `h` is a live handle; `linked` is a place for one number.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_relink(h: *const Handle, linked: *mut u64) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if linked.is_null() {
                return arg("dg_relink: an output is missing");
            }
            linked.write(h.graph.link_lost() as u64);
            Ok(())
        })
    }
}

/// Live rows, and the bytes of codes, links, states, and ids of the slots in use (the id map is not counted).
///
/// # Safety
/// `h` is a live handle; `live` and `bytes` are places for one number each.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_stats(h: *const Handle, live: *mut u64, bytes: *mut u64) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if live.is_null() || bytes.is_null() {
                return arg("dg_stats: an output is missing");
            }
            live.write(h.graph.ids.lock().len() as u64);
            bytes.write(h.graph.store.bytes_used() as u64);
            Ok(())
        })
    }
}

/// Writes the graph to `file` (temporary name, sync, rename), with the caller's `tag` in it.
///
/// # Safety
/// `h` is a live handle; `file` is a NUL-terminated path; `tag` holds `tag_len` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_save(
    h: *const Handle,
    file: *const c_char,
    tag: *const u8,
    tag_len: u32,
    payload: *const u8,
    payload_len: u64,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            let file = path(file)?;
            let payload = slice(payload, payload_len as usize)?;
            let tag = slice(tag, tag_len as usize)?;
            if tag.len() > MAX_TAG {
                return arg("dg_save: the tag is too long");
            }
            persist::save(&h.graph, h.settings, tag, payload, file)
                .map_err(|e| (DG_E_IO, format!("{}: {e}", file.display())))
        })
    }
}

/// Writes the graph to `file` while inserts go on and deletes come in between, and syncs it; the caller renames it into place. Rows with an id
/// above `highest` are left out. It gives up (`DG_E_IO`) once `*stop` is not zero. After an error there is no file.
///
/// # Safety
/// As [`dg_save`]; `stop` points to an aligned number that lives for the call and is only written atomically.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_save_beside(
    h: *const Handle,
    file: *const c_char,
    tag: *const u8,
    tag_len: u32,
    payload: *const u8,
    payload_len: u64,
    highest: u64,
    stop: *const u32,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            let file = path(file)?;
            let payload = slice(payload, payload_len as usize)?;
            let tag = slice(tag, tag_len as usize)?;
            if tag.len() > MAX_TAG || stop.is_null() {
                return arg("dg_save_beside: the tag is too long, or stop is missing");
            }
            let beside = Beside {
                highest,
                stop: AtomicU32::from_ptr(stop.cast_mut()),
            };
            persist::save_beside(&h.graph, h.settings, tag, payload, file, &beside)
                .map_err(|e| (DG_E_IO, format!("{}: {e}", file.display())))
        })
    }
}

/// The graph that `dg_save` wrote. A damaged file is `DG_E_IO`; a file of another dimension, metric, or tag is `DG_E_ARG`;
/// one there is no memory for is `DG_E_FULL`.
///
/// # Safety
/// `file` is a NUL-terminated path; `tag` holds `tag_len` bytes; `out` is a place for one pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_load(
    file: *const c_char,
    dim: u32,
    metric: c_int,
    tag: *const u8,
    tag_len: u32,
    out: *mut *mut Handle,
) -> c_int {
    guard(None, || {
        // SAFETY: by this function's contract
        let (file, tag) = unsafe { (path(file)?, slice(tag, tag_len as usize)?) };
        let Some(similarity) = similarity(metric) else {
            return arg("dg_load: unknown metric");
        };
        if out.is_null() || dim == 0 {
            return arg("dg_load: dim or out out of range");
        }
        let loaded = persist::load(file, dim as usize, similarity).map_err(|e| match e {
            LoadError::Io(e) => (DG_E_IO, format!("{}: {e}", file.display())),
            LoadError::Other(m) => (DG_E_ARG, m),
            LoadError::Full(m) => (DG_E_FULL, m),
        })?;
        if loaded.tag != tag {
            return arg("dg_load: the file belongs to another tag");
        }
        let handle = assemble(loaded.store, loaded.coder, loaded.settings, loaded.ids)?;
        *handle.payload.lock() = loaded.payload;
        // SAFETY: not null, and a place for a pointer by this function's contract
        unsafe { out.write(Box::into_raw(handle)) };
        Ok(())
    })
}

/// The length of the payload of a loaded graph into `len`; when `cap` holds it, its bytes into `out`, and the graph lets go of them.
///
/// # Safety
/// `h` is a live handle; `out` has room for `cap` bytes; `len` is a place for one number.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_payload(
    h: *const Handle,
    out: *mut u8,
    cap: u64,
    len: *mut u64,
) -> c_int {
    // SAFETY: by this function's contract
    unsafe {
        with(h, |h| {
            if len.is_null() {
                return arg("dg_payload: an output is missing");
            }
            let mut payload = h.payload.lock();
            len.write(payload.len() as u64);
            if !out.is_null() && cap >= payload.len() as u64 {
                std::ptr::copy_nonoverlapping(payload.as_ptr(), out, payload.len());
                *payload = Vec::new();
            }
            Ok(())
        })
    }
}

/// Frees the graph. Null is fine.
///
/// # Safety
/// `h` is null or a handle that is not closed, and no other call runs on it.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dg_close(h: *mut Handle) -> c_int {
    guard(None, || {
        if !h.is_null() {
            // SAFETY: from `Box::into_raw`, once, by this function's contract
            drop(unsafe { Box::from_raw(h) });
        }
        Ok(())
    })
}
