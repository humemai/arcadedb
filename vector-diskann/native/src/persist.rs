//! Save and load: one file, little endian. Adapted from humemai/tiervec (Apache-2.0), `adapters/diskann3-store/src/persist.rs` at 18444784: the
//! file also carries the caller's `tag` (which data file the ids belong to). See ../NOTICE.
//!
//! `magic, version, tag, dim, metric, R, max_degree, L_build, alpha, width, code_bytes, quantizer_len, quantizer, slots, then per slot: state,
//! id, code (only a live or the start slot), neighbor count, neighbors; the free slots; the length and bytes of the caller's `payload`; CRC-32 of every byte before it.`
//!
//! The file is written under a temporary name, synced, and renamed; the folder is synced after. A load checks the CRC of the whole file before it
//! reads anything into the index, and then every number against its bounds: a damaged file is an error, never an index with wrong answers.
//!
//! A save beside writes ([`save_beside`]) takes the slots a chunk at a time, so that inserts and deletes run beside it and a remap comes in between. Its file is a
//! picture taken over some time: a link may point to a slot that is free in the file, which a load drops, or that holds another row than the link
//! meant, which is only a poor link. Rows the file lacks or has too many are the caller's to put right from its own records.

use crate::codes::{self, Coder};
use crate::graph::Graph;
use crate::store::{CHUNK, FREE, FROZEN, LIVE, START, Store};
use diskann_vector::distance::Metric;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};

const MAGIC: &[u8; 8] = b"ADBDANN\0";
const VERSION: u32 = 4;

pub const MAX_TAG: usize = 4096;

/// The settings that are saved beside the graph.
#[derive(Clone, Copy)]
pub struct Settings {
    pub degree: usize,
    pub max_degree: usize,
    pub l_build: usize,
    pub alpha: f32,
}

struct Out<W: Write> {
    w: W,
    crc: crc32fast::Hasher,
}

impl<W: Write> Out<W> {
    fn bytes(&mut self, b: &[u8]) -> io::Result<()> {
        self.crc.update(b);
        self.w.write_all(b)
    }
    fn u8(&mut self, v: u8) -> io::Result<()> {
        self.bytes(&[v])
    }
    fn u32(&mut self, v: u32) -> io::Result<()> {
        self.bytes(&v.to_le_bytes())
    }
    fn u64(&mut self, v: u64) -> io::Result<()> {
        self.bytes(&v.to_le_bytes())
    }
    fn f32(&mut self, v: f32) -> io::Result<()> {
        self.bytes(&v.to_le_bytes())
    }
}

fn bad(what: impl std::fmt::Display) -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        format!("damaged index file: {what}"),
    )
}

/// A save beside writes: the highest id the caller's records held when it began, and where it learns that it has to stop.
pub struct Beside<'a> {
    pub highest: u64,
    pub stop: &'a AtomicU32,
}

/// With `beside`, takes the writes lock for one chunk of slots at a time; without, the caller holds it.
fn write(
    graph: &Graph,
    s: Settings,
    tag: &[u8],
    payload: &[u8],
    file: &File,
    beside: Option<&Beside>,
) -> io::Result<()> {
    let store = &graph.store;
    let mut o = Out {
        w: BufWriter::with_capacity(1 << 20, file),
        crc: crc32fast::Hasher::new(),
    };
    o.bytes(MAGIC)?;
    o.u32(VERSION)?;
    o.u32(tag.len() as u32)?;
    o.bytes(tag)?;
    o.u32(graph.coder.dim() as u32)?;
    o.u8(match graph.coder.similarity {
        Metric::Cosine => 1,
        Metric::InnerProduct => 2,
        _ => 0,
    })?;
    o.u32(s.degree as u32)?;
    o.u32(s.max_degree as u32)?;
    o.u32(s.l_build as u32)?;
    o.f32(s.alpha)?;
    o.u8(graph.coder.width as u8)?;
    o.u32(store.code_bytes as u32)?;
    let quantizer = graph.coder.save().map_err(bad)?;
    o.u32(quantizer.len() as u32)?;
    o.bytes(&quantizer)?;
    // the slots there are now: links to later ones are left out
    let slots = store.free.lock().minted as u32;
    o.u32(slots)?;
    let highest = beside.map_or(u64::MAX, |b| b.highest);
    let mut free = Vec::new();
    let mut list = Vec::new();
    let mut chunk = Vec::new();
    for first in (0..slots).step_by(CHUNK) {
        chunk.clear();
        {
            let _w = beside.map(|_| graph.writes.read());
            if beside.is_some_and(|b| b.stop.load(Ordering::SeqCst) != 0) {
                return Err(io::Error::other("the save was stopped"));
            }
            let _g = store.epochs.enter();
            for slot in first..slots.min(first + CHUNK as u32) {
                // no code: deleted, or a row that is still being written
                let row = store
                    .code(slot)
                    .filter(|_| slot == START || store.id(slot) <= highest);
                if let Some(code) = row {
                    chunk.push(if slot == START { FROZEN } else { LIVE });
                    chunk.extend_from_slice(&store.id(slot).to_le_bytes());
                    chunk.extend_from_slice(code);
                } else {
                    chunk.push(FREE);
                    free.push(slot);
                }
                store.links(slot, &mut list);
                list.retain(|&x| x < slots);
                chunk.extend_from_slice(&(list.len() as u32).to_le_bytes());
                for &x in &list {
                    chunk.extend_from_slice(&x.to_le_bytes());
                }
            }
        }
        // the checksum and the file with no lock held
        o.bytes(&chunk)?;
    }
    o.u32(free.len() as u32)?;
    for &x in &free {
        o.u32(x)?;
    }
    o.u64(payload.len() as u64)?;
    o.bytes(payload)?;
    let crc = o.crc.clone().finalize();
    o.w.write_all(&crc.to_le_bytes())?;
    o.w.flush()
}

/// Holds the writes lock: nothing changes while the file is written; searches go on.
pub fn save(
    graph: &Graph,
    settings: Settings,
    tag: &[u8],
    payload: &[u8],
    path: &Path,
) -> io::Result<()> {
    let _w = graph.writes.write();
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let mut name = path.as_os_str().to_owned();
    name.push(format!(
        ".tmp.{}.{}",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    ));
    let tmp = PathBuf::from(name);
    let file = File::options().write(true).create_new(true).open(&tmp)?;
    let done = write(graph, settings, tag, payload, &file, None)
        .and_then(|()| file.sync_all())
        .and_then(|()| std::fs::rename(&tmp, path));
    if done.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return done;
    }
    // the file is in place from here on: an error says only that its name may not survive a power cut
    sync_name(path)
}

#[cfg(unix)]
fn sync_name(path: &Path) -> io::Result<()> {
    let dir = path.parent().filter(|p| !p.as_os_str().is_empty());
    File::open(dir.unwrap_or(Path::new("."))).and_then(|d| d.sync_all())
}

/// Windows opens no folder as a file, and offers no way to sync a name.
#[cfg(not(unix))]
fn sync_name(_: &Path) -> io::Result<()> {
    Ok(())
}

/// Writes and syncs `path` while writes go on; the caller renames it into place if it still wants it then. No file is left after an error.
pub fn save_beside(
    graph: &Graph,
    settings: Settings,
    tag: &[u8],
    payload: &[u8],
    path: &Path,
    beside: &Beside,
) -> io::Result<()> {
    let file = File::create(path)?;
    let done =
        write(graph, settings, tag, payload, &file, Some(beside)).and_then(|()| file.sync_all());
    if done.is_err() {
        let _ = std::fs::remove_file(path);
    }
    done
}

struct In<R: Read>(R);

impl<R: Read> In<R> {
    fn array<const N: usize>(&mut self) -> io::Result<[u8; N]> {
        let mut b = [0; N];
        self.0.read_exact(&mut b)?;
        Ok(b)
    }
    fn u8(&mut self) -> io::Result<u8> {
        Ok(self.array::<1>()?[0])
    }
    fn u32(&mut self) -> io::Result<u32> {
        Ok(u32::from_le_bytes(self.array()?))
    }
    fn u64(&mut self) -> io::Result<u64> {
        Ok(u64::from_le_bytes(self.array()?))
    }
    fn f32(&mut self) -> io::Result<f32> {
        let x = f32::from_le_bytes(self.array()?);
        if !x.is_finite() {
            return Err(bad("a number that is not finite"));
        }
        Ok(x)
    }
}

/// The whole file against its last four bytes. Leaves the file at its start.
fn check_crc(file: &mut File) -> io::Result<()> {
    let len = file.metadata()?.len();
    let mut left = len.checked_sub(4).ok_or_else(|| bad("too short"))?;
    let mut crc = crc32fast::Hasher::new();
    let mut buf = vec![0; 1 << 20];
    while left > 0 {
        let n = left.min(buf.len() as u64) as usize;
        file.read_exact(&mut buf[..n])?;
        crc.update(&buf[..n]);
        left -= n as u64;
    }
    let mut last = [0; 4];
    file.read_exact(&mut last)?;
    if crc.finalize() != u32::from_le_bytes(last) {
        return Err(bad("the checksum does not match"));
    }
    file.rewind()
}

pub struct Loaded {
    pub store: Store,
    pub coder: Coder,
    pub settings: Settings,
    pub ids: HashMap<u64, u32>,
    pub tag: Vec<u8>,
    pub payload: Vec<u8>,
}

pub enum LoadError {
    Io(io::Error),
    /// The file is good and is of another dimension or metric.
    Other(String),
    /// there is no memory for it
    Full(String),
}

impl From<io::Error> for LoadError {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

pub fn load(path: &Path, dim: usize, similarity: Metric) -> Result<Loaded, LoadError> {
    let mut file = File::open(path)?;
    check_crc(&mut file)?;
    let file_len = file.metadata()?.len();
    let mut i = In(BufReader::with_capacity(1 << 20, file));
    if &i.array::<8>()? != MAGIC {
        return Err(bad("not an index file").into());
    }
    let version = i.u32()?;
    if version != VERSION {
        return Err(bad(format!("version {version}, this program reads {VERSION}")).into());
    }
    let tag_len = i.u32()? as usize;
    if tag_len > MAX_TAG {
        return Err(bad("a tag too long").into());
    }
    let mut tag = vec![0; tag_len];
    i.0.read_exact(&mut tag)?;
    let (file_dim, metric) = (i.u32()? as usize, i.u8()?);
    let saved_similarity = match metric {
        0 => Metric::L2,
        1 => Metric::Cosine,
        2 => Metric::InnerProduct,
        _ => return Err(bad("unknown metric").into()),
    };
    if file_dim != dim || saved_similarity != similarity {
        return Err(LoadError::Other(format!(
            "the file holds dimension {file_dim}, metric {metric}"
        )));
    }
    let settings = Settings {
        degree: i.u32()? as usize,
        max_degree: i.u32()? as usize,
        l_build: i.u32()? as usize,
        alpha: i.f32()?,
    };
    let width = u32::from(i.u8()?);
    let saved_bytes = i.u32()? as usize;
    let len = i.u32()? as usize;
    // a shift and a few numbers: floats, one per dimension, and a little more
    if len > 1024 + 16 * dim {
        return Err(bad("a quantizer too long").into());
    }
    let mut saved = vec![0; len];
    i.0.read_exact(&mut saved)?;
    let kind = codes::kind(width).ok_or_else(|| bad("unknown code width"))?;
    let coder = Coder::load(kind, similarity, dim, &saved).map_err(bad)?;
    if saved_bytes != coder.code_bytes() {
        return Err(bad("a code size that does not fit the dimension").into());
    }
    let slots = i.u32()? as usize;
    if slots == 0 {
        return Err(bad("no start point").into());
    }
    let no_room = |e| LoadError::Full(format!("room for {slots} slots: {e}"));
    let store = Store::new(saved_bytes, settings.max_degree).map_err(no_room)?;
    let mut ids = HashMap::new();
    let mut free_slots = HashSet::new();
    // a row that was deleted and inserted again while a save went on beside is in the file at both places; which one stays is all the same, as the
    // caller compares the rows with its records
    let mut second = Vec::new();
    let mut list = Vec::new();
    for slot in 0..slots as u32 {
        let state = i.u8()?;
        // slot by slot: a wrong count ends at the end of the file, before it takes memory
        store.reach(slot).map_err(no_room)?;
        match state {
            FREE if slot != START => {
                free_slots.insert(slot);
            }
            LIVE | FROZEN if (state == FROZEN) == (slot == START) => {
                let id = i.u64()?;
                // SAFETY: the store is not shared yet
                i.0.read_exact(unsafe { store.code_mut(slot) })?;
                store.set_id(slot, id);
                if state == LIVE && id >= 1 << 63 {
                    return Err(bad("an id out of range").into());
                }
                if state == LIVE && *ids.entry(id).or_insert(slot) != slot {
                    second.push(slot);
                } else {
                    store.set_state(slot, state);
                }
            }
            _ => return Err(bad("a slot state out of place").into()),
        }
        let n = i.u32()? as usize;
        if n > settings.max_degree {
            return Err(bad("an adjacency list longer than the degree").into());
        }
        list.clear();
        for _ in 0..n {
            list.push(i.u32()?);
        }
        let twice = (1..list.len()).any(|j| list[..j].contains(&list[j]));
        if twice || list.iter().any(|&x| x as usize >= slots) {
            return Err(bad("a link out of range or twice").into());
        }
        store.restore_links(slot, &list);
    }
    let has_free_slots = !free_slots.is_empty() || !second.is_empty();
    {
        let mut free = store.free.lock();
        free.minted = slots;
        let n = i.u32()? as usize;
        if n != free_slots.len() {
            return Err(bad("the free list does not match the slots").into());
        }
        for _ in 0..n {
            let x = i.u32()?;
            if !free_slots.remove(&x) {
                return Err(bad("the free list does not match the slots").into());
            }
            free.queue.push_back(x);
        }
        free.queue.extend(second);
    }
    // links to free slots, which a save beside writes and deletes in general leave: the rows that take these slots are others
    if has_free_slots {
        for slot in 0..slots as u32 {
            store.links(slot, &mut list);
            let n = list.len();
            list.retain(|&x| store.state(x) != FREE);
            if list.len() < n {
                store.restore_links(slot, &list);
            }
        }
    }
    let payload_len = i.u64()?;
    if payload_len > file_len {
        return Err(bad("a payload longer than the file").into());
    }
    let mut payload = vec![0; payload_len as usize];
    i.0.read_exact(&mut payload)?;
    // the four bytes of the checksum, and no more
    let mut rest = Vec::new();
    i.0.read_to_end(&mut rest)?;
    if rest.len() != 4 {
        return Err(bad("bytes after the end").into());
    }
    Ok(Loaded {
        store,
        coder,
        settings,
        ids,
        tag,
        payload,
    })
}
