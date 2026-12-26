//! Copied, less what only its redo log and reclaim call used, from humemai/tiervec (Apache-2.0), `research/752-core-bakeoff/adapters/diskann3-store/src/store.rs` at commit 18444784; see ../NOTICE.
//!
//! The slot store: codes, links, slot states, external ids, the free list, and the reclaim of deleted slots.
//!
//! It grows while it is in use: slots lie in chunks of [`CHUNK`], and a chunk is allocated when every slot is handed out. A chunk never moves and is
//! never freed before the store, so nothing is copied and a reader's reference stays good while the store grows.
//!
//! A slot's code is written only while the slot is `WRITING`, and a slot is handed out again only when no reader that could have seen its old row is
//! left ([`Epochs`]). Readers read a code only after they saw `LIVE` or `FROZEN` with an acquire load, inside a [`Guard`]. That is the whole safety
//! argument for the `UnsafeCell` below.

use parking_lot::{Mutex, RwLock};
use std::alloc::Layout;
use std::cell::UnsafeCell;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicPtr, AtomicU8, AtomicU32, AtomicU64, AtomicUsize, Ordering};

pub const FREE: u8 = 0;
pub const LIVE: u8 = 1;
pub const RETIRED: u8 = 2;
pub const WRITING: u8 = 3;
pub const FROZEN: u8 = 4;

/// The start point's slot.
pub const START: u32 = 0;

const LOCK_GROUP: usize = 16;
/// 4,096 slots (3.9 MB at 768 dimensions and degree 32); small in the tests, so that they grow many times.
const CHUNK_BITS: u32 = if cfg!(test) { 6 } else { 12 };
pub const CHUNK: usize = 1 << CHUNK_BITS;
/// At most 134 million slots. The table is 8 bytes per chunk, zeroed and touched only as far as it is used.
const CHUNKS: usize = 1 << 15;

/// A type for which all zero bytes are a valid value.
///
/// # Safety
/// Only for types of which that is true.
unsafe trait Zeroed {}
// SAFETY: atomics of integers and arrays of bytes
unsafe impl Zeroed for AtomicU8 {}
// SAFETY: as above
unsafe impl Zeroed for AtomicU32 {}
// SAFETY: as above
unsafe impl Zeroed for AtomicU64 {}

// SAFETY: a null pointer
unsafe impl Zeroed for AtomicPtr<Chunk> {}

/// Codes are laid out in steps of this many bytes: a narrow code does not pay for a whole cache line.
const STEP: usize = 16;

/// [`STEP`] bytes of codes. Aligned to 16 only, so that `alloc_zeroed` is the allocator's `calloc`: pages that are never written are never resident
/// (above the allocator's own alignment it is an allocation and a `memset`). A chunk starts its codes at the first 64-byte boundary.
#[repr(C, align(16))]
struct Line(UnsafeCell<[u8; STEP]>);
// SAFETY: bytes; who may write them and when is the module's rule above
unsafe impl Zeroed for Line {}
// SAFETY: as above
unsafe impl Sync for Line {}

/// Zeroed memory from the allocator: pages that are never written are never resident, and a too large request is an error, not an abort.
fn zeroed<T: Zeroed>(n: usize) -> Result<Box<[T]>, String> {
    let layout = Layout::array::<T>(n).map_err(|e| e.to_string())?;
    if layout.size() == 0 {
        return Ok(Box::default());
    }
    // SAFETY: the layout has a non-zero size
    let p = unsafe { std::alloc::alloc_zeroed(layout) }.cast::<T>();
    if p.is_null() {
        return Err(format!("out of memory ({} bytes)", layout.size()));
    }
    // SAFETY: n values of T, all zero (valid by `Zeroed`), allocated by the global allocator with the layout of [T; n]
    Ok(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(p, n)) })
}

/// Two reader counters and an epoch number. A reader counts itself in the current epoch's counter; the epoch advances only when the other counter
/// is empty, so an item retired in epoch `e` is unseen by everybody once the epoch is `e + 2`.
#[derive(Default)]
pub struct Epochs {
    now: AtomicUsize,
    readers: [Padded; 2],
}

#[derive(Default)]
#[repr(align(128))]
struct Padded(AtomicUsize);

pub struct Guard<'a>(&'a AtomicUsize);

impl Drop for Guard<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

impl Epochs {
    pub fn enter(&self) -> Guard<'_> {
        loop {
            let e = self.now.load(Ordering::SeqCst);
            let c = &self.readers[e & 1].0;
            c.fetch_add(1, Ordering::SeqCst);
            if self.now.load(Ordering::SeqCst) == e {
                return Guard(c);
            }
            c.fetch_sub(1, Ordering::SeqCst);
        }
    }
}

/// The slots that are not in use.
#[derive(Default)]
pub struct Free {
    pub queue: VecDeque<u32>,
    /// retired in the current epoch and in the one before
    pub current: Vec<u32>,
    pub previous: Vec<u32>,
    /// the lowest slot that was never handed out
    pub minted: usize,
}

/// The slots `n * CHUNK..(n + 1) * CHUNK`.
struct Chunk {
    /// 64 bytes more than the slots need: the codes start `lead` bytes in, at a 64-byte boundary
    codes: Box<[Line]>,
    lead: usize,
    /// `max_degree + 1` words per slot: the length, then the neighbors
    links: Box<[AtomicU32]>,
    state: Box<[AtomicU8; CHUNK]>,
    ids: Box<[AtomicU64; CHUNK]>,
    locks: Box<[RwLock<()>]>,
}

impl Chunk {
    fn new(lines_per_slot: usize, max_degree: usize) -> Result<Self, String> {
        let codes: Box<[Line]> = zeroed(CHUNK * lines_per_slot + 64 / STEP)?;
        Ok(Self {
            lead: codes.as_ptr().addr().wrapping_neg() % 64,
            codes,
            links: zeroed(CHUNK * (max_degree + 1))?,
            state: zeroed(CHUNK)?.try_into().expect("CHUNK values"),
            ids: zeroed(CHUNK)?.try_into().expect("CHUNK values"),
            locks: (0..CHUNK / LOCK_GROUP).map(|_| RwLock::new(())).collect(),
        })
    }
}

pub struct Store {
    pub code_bytes: usize,
    lines_per_slot: usize,
    pub max_degree: usize,
    /// null from the first chunk that is not there yet; an entry is set once, under the lock of `free`
    chunks: Box<[AtomicPtr<Chunk>]>,
    slots: AtomicUsize,
    pub epochs: Epochs,
    pub free: Mutex<Free>,
}

impl Drop for Store {
    fn drop(&mut self) {
        for c in &mut self.chunks[..*self.slots.get_mut() / CHUNK] {
            // SAFETY: from `Box::into_raw` in `grow`, and nobody else has the store any more
            drop(unsafe { Box::from_raw(*c.get_mut()) });
        }
    }
}

impl Store {
    /// A store with its first chunk, which holds the start point's slot.
    pub fn new(code_bytes: usize, max_degree: usize) -> Result<Self, String> {
        if code_bytes == 0 || max_degree == 0 {
            return Err("code size or degree out of range".into());
        }
        let s = Self {
            code_bytes,
            lines_per_slot: code_bytes.div_ceil(STEP),
            max_degree,
            chunks: zeroed(CHUNKS)?,
            slots: AtomicUsize::new(0),
            epochs: Epochs::default(),
            free: Mutex::new(Free {
                minted: START as usize + 1,
                ..Free::default()
            }),
        };
        s.grow(&mut s.free.lock())?;
        Ok(s)
    }

    /// One chunk more. The lock of `free` makes this the only thread that grows; readers go on.
    fn grow(&self, _free: &mut Free) -> Result<(), String> {
        let n = self.slots();
        let place = self.chunks.get(n / CHUNK).ok_or("every slot is used")?;
        let chunk = Box::new(Chunk::new(self.lines_per_slot, self.max_degree)?);
        place.store(Box::into_raw(chunk), Ordering::Release);
        self.slots.store(n + CHUNK, Ordering::Release);
        Ok(())
    }

    /// The slots that have memory, the start point's included.
    pub fn slots(&self) -> usize {
        self.slots.load(Ordering::Acquire)
    }

    /// Makes room for a slot that a saved file or a log names. `Ok(false)`: it is past the next chunk. Slots are handed out in order, so no good file
    /// names one there.
    pub fn reach(&self, slot: u32) -> Result<bool, String> {
        let mut free = self.free.lock();
        if slot as usize >= self.slots() + CHUNK {
            return Ok(false);
        }
        if slot as usize >= self.slots() {
            self.grow(&mut free)?;
        }
        Ok(true)
    }

    /// The chunk of a slot, `None` if the store has not grown that far, and the slot's place in it.
    #[inline]
    fn at(&self, slot: u32) -> Option<(&Chunk, usize)> {
        let c = self.chunks.get(slot as usize >> CHUNK_BITS)?;
        // SAFETY: null, or a chunk that was complete before the release store and lives as long as the store
        let c = unsafe { c.load(Ordering::Acquire).as_ref() }?;
        Some((c, slot as usize % CHUNK))
    }

    /// As [`Store::at`], for a slot that was handed out or reached.
    fn own(&self, slot: u32) -> (&Chunk, usize) {
        self.at(slot).expect("a slot of the store")
    }

    /// `FREE` for a slot that the store does not have.
    #[inline]
    pub fn state(&self, slot: u32) -> u8 {
        self.at(slot)
            .map_or(FREE, |(c, i)| c.state[i].load(Ordering::Acquire))
    }

    pub fn set_state(&self, slot: u32, s: u8) {
        let (c, i) = self.own(slot);
        c.state[i].store(s, Ordering::Release);
    }

    pub fn readable(&self, slot: u32) -> bool {
        matches!(self.state(slot), LIVE | FROZEN)
    }

    pub fn id(&self, slot: u32) -> u64 {
        let (c, i) = self.own(slot);
        c.ids[i].load(Ordering::Relaxed)
    }

    pub fn set_id(&self, slot: u32, id: u64) {
        let (c, i) = self.own(slot);
        c.ids[i].store(id, Ordering::Relaxed);
    }

    #[inline]
    fn code_ptr(&self, c: &Chunk, i: usize) -> *mut u8 {
        debug_assert!((i + 1) * self.lines_per_slot + 64 / STEP <= c.codes.len());
        let base = c.codes.as_ptr().cast::<UnsafeCell<u8>>();
        // SAFETY: `i` is below CHUNK (from `at`), `lead` is below 64, and `Chunk::new` made 64 bytes more than CHUNK slots need
        UnsafeCell::raw_get(unsafe { base.add(c.lead + i * self.lines_per_slot * STEP) })
    }

    /// The code of a slot, `None` if it has none to read. The caller holds a [`Guard`] for as long as it uses the slice.
    #[inline]
    pub fn code(&self, slot: u32) -> Option<&[u8]> {
        let (c, i) = self.at(slot)?;
        if !matches!(c.state[i].load(Ordering::Acquire), LIVE | FROZEN) {
            return None;
        }
        // SAFETY: in bounds (a slot's lines are consecutive and hold `code_bytes`); published, and not rewritten while the caller's guard lives
        Some(unsafe { std::slice::from_raw_parts(self.code_ptr(c, i), self.code_bytes) })
    }

    /// # Safety
    /// The caller owns the slot: it is `WRITING` (from [`Store::acquire`]) or the store is not shared yet.
    #[allow(clippy::mut_from_ref)]
    pub unsafe fn code_mut(&self, slot: u32) -> &mut [u8] {
        let (c, i) = self.own(slot);
        let p = self.code_ptr(c, i);
        // SAFETY: in bounds; exclusive by the caller's contract
        unsafe { std::slice::from_raw_parts_mut(p, self.code_bytes) }
    }

    #[inline]
    pub fn prefetch(&self, slot: u32) {
        let Some((c, i)) = self.at(slot) else {
            return;
        };
        let p = self.code_ptr(c, i);
        // every cache line the code touches: it need not start on one
        let skew = p.addr() % 64;
        for at in (0..skew + self.code_bytes).step_by(64) {
            let line = p.wrapping_add(at).wrapping_sub(skew);
            // SAFETY: a prefetch hint reads nothing
            unsafe { diskann_vector::prefetch_cache_line(line.cast::<i8>()) };
        }
    }

    pub fn links(&self, slot: u32, out: &mut Vec<u32>) {
        let (row, lock) = self.row(slot);
        let _g = lock.read();
        let n = (row[0].load(Ordering::Relaxed) as usize).min(self.max_degree);
        out.clear();
        out.extend(row[1..=n].iter().map(|x| x.load(Ordering::Relaxed)));
    }

    fn row(&self, slot: u32) -> (&[AtomicU32], &RwLock<()>) {
        let (c, i) = self.own(slot);
        let w = self.max_degree + 1;
        (&c.links[i * w..][..w], &c.locks[i / LOCK_GROUP])
    }

    /// Read, change and write one adjacency list under its write lock: `new` is appended to the stored list, or takes its place (`replace`).
    pub fn write_links(&self, slot: u32, new: &[u32], replace: bool) {
        let (row, lock) = self.row(slot);
        let _g = lock.write();
        let old = (row[0].load(Ordering::Relaxed) as usize).min(self.max_degree);
        let mut n = if replace { 0 } else { old };
        // never a neighbor twice (an appended back edge can be there already, a stale link to a reused slot): a load refuses such a list
        for &v in new {
            if n == self.max_degree {
                break;
            }
            if row[1..=n].iter().any(|w| w.load(Ordering::Relaxed) == v) {
                continue;
            }
            row[1 + n].store(v, Ordering::Relaxed);
            n += 1;
        }
        row[0].store(n as u32, Ordering::Relaxed);
    }

    /// A slot to write into, in state `WRITING`: a reclaimed one first, else a new one, for which the store grows if it must. It never waits for a
    /// reader. `None`: no memory for another chunk, or all [`CHUNKS`] are used.
    pub fn acquire(&self) -> Option<u32> {
        let mut free = self.free.lock();
        // removed slots come back without a call of `Graph::reclaim`, or a store without a limit would grow where it could reuse
        if free.queue.is_empty() && !(free.current.is_empty() && free.previous.is_empty()) {
            self.advance(&mut free);
        }
        let s = match free.queue.pop_front() {
            Some(s) => s,
            None => {
                if free.minted == self.slots() {
                    self.grow(&mut free).ok()?;
                }
                free.minted += 1;
                free.minted as u32 - 1
            }
        };
        self.set_state(s, WRITING);
        Some(s)
    }

    /// A retired slot waits here until no reader can hold it.
    pub fn retire(&self, slot: u32) {
        self.free.lock().current.push(slot);
    }

    /// Advances the epoch if it can; returns the number of slots that became free.
    pub fn advance(&self, free: &mut Free) -> usize {
        let e = self.epochs.now.load(Ordering::SeqCst);
        if self.epochs.readers[(e + 1) & 1].0.load(Ordering::SeqCst) != 0 {
            return 0;
        }
        let ripe = std::mem::replace(&mut free.previous, std::mem::take(&mut free.current));
        for &s in &ripe {
            self.set_state(s, FREE);
            free.queue.push_back(s);
        }
        self.epochs.now.store(e + 1, Ordering::SeqCst);
        ripe.len()
    }

    /// The bytes of the slots that were handed out: codes, links, state and id.
    pub fn bytes_used(&self) -> usize {
        let n = self.free.lock().minted;
        n * (self.lines_per_slot * STEP + (self.max_degree + 1) * 4 + 1 + 8)
    }
}
