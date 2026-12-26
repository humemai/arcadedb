//! Save and load: one file, little endian. Adapted from humemai/tiervec (Apache-2.0), `adapters/diskann3-store/src/persist.rs` at 18444784: the
//! file also carries the caller's `tag` (which data file the ids belong to). See ../NOTICE.
//!
//! `magic, version, tag, dim, metric, R, max_degree, L_build, alpha, code_bytes, scale, mean_norm, shift[dim], slots, then per slot: state,
//! id, code (only a live or the start slot), neighbor count, neighbors; the free list; the length and bytes of the caller's `payload`; CRC-32 of every byte before it.`
//!
//! The file is written under a temporary name, synced, and renamed; the folder is synced after. A load checks the CRC of the whole file before it
//! reads anything into the index, and then every number against its bounds: a damaged file is an error, never an index with wrong answers.

use crate::graph::{Coder, Graph, code_bytes};
use crate::store::{FREE, FROZEN, LIVE, START, Store};
use diskann_quantization::scalar::ScalarQuantizer;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

const MAGIC: &[u8; 8] = b"ADBDANN\0";
const VERSION: u32 = 2;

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

fn write(
    graph: &Graph,
    s: Settings,
    tag: &[u8],
    payload: &[u8],
    file: &File,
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
    o.u8(u8::from(graph.coder.cosine))?;
    o.u32(s.degree as u32)?;
    o.u32(s.max_degree as u32)?;
    o.u32(s.l_build as u32)?;
    o.f32(s.alpha)?;
    o.u32(store.code_bytes as u32)?;
    o.f32(graph.coder.quantizer.scale())?;
    let mean_norm = graph.coder.quantizer.mean_norm();
    o.u8(u8::from(mean_norm.is_some()))?;
    o.f32(mean_norm.unwrap_or(0.0))?;
    for &x in graph.coder.quantizer.shift() {
        o.f32(x)?;
    }
    let free = store.free.lock();
    let slots = free.minted;
    o.u32(slots as u32)?;
    let mut list = Vec::new();
    for slot in 0..slots as u32 {
        // no writer is running: a slot is live, the start point, or deleted (free, or waiting for readers: free to a loaded index)
        let state = match store.state(slot) {
            x @ (LIVE | FROZEN) => x,
            _ => FREE,
        };
        o.u8(state)?;
        if state != FREE {
            o.u64(store.id(slot))?;
            o.bytes(
                store
                    .code(slot)
                    .ok_or_else(|| bad("a live slot without a code"))?,
            )?;
        }
        store.links(slot, &mut list);
        o.u32(list.len() as u32)?;
        for &x in &list {
            o.u32(x)?;
        }
    }
    let waiting = free.queue.iter().chain(&free.previous).chain(&free.current);
    o.u32((free.queue.len() + free.previous.len() + free.current.len()) as u32)?;
    for &x in waiting {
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
    let done = write(graph, settings, tag, payload, &file)
        .and_then(|()| file.sync_all())
        .and_then(|()| std::fs::rename(&tmp, path));
    if done.is_err() {
        let _ = std::fs::remove_file(&tmp);
        return done;
    }
    let dir = path.parent().filter(|p| !p.as_os_str().is_empty());
    // the file is in place from here on: an error says only that its name may not survive a power cut
    File::open(dir.unwrap_or(Path::new("."))).and_then(|d| d.sync_all())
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
}

impl From<io::Error> for LoadError {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

pub fn load(path: &Path, dim: usize, cosine: bool) -> Result<Loaded, LoadError> {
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
    if metric > 1 {
        return Err(bad("unknown metric").into());
    }
    if file_dim != dim || (metric == 1) != cosine {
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
    let saved_bytes = i.u32()? as usize;
    if saved_bytes != code_bytes(dim)
        || settings.max_degree == 0
        || settings.max_degree > 4096
        || settings.degree > settings.max_degree
    {
        return Err(bad("settings out of range").into());
    }
    let scale = i.f32()?;
    let has_mean_norm = i.u8()?;
    let mean_norm = i.f32()?;
    if scale <= 0.0 || has_mean_norm > 1 {
        return Err(bad("quantizer out of range").into());
    }
    let shift = (0..dim).map(|_| i.f32()).collect::<io::Result<Vec<_>>>()?;
    let quantizer = ScalarQuantizer::new(scale, shift, (has_mean_norm == 1).then_some(mean_norm));
    let slots = i.u32()? as usize;
    if slots == 0 {
        return Err(bad("no start point").into());
    }
    let no_room = |e| LoadError::Other(format!("room for {slots} slots: {e}"));
    let store = Store::new(saved_bytes, settings.max_degree).map_err(no_room)?;
    let mut ids = HashMap::new();
    let mut free_slots = HashSet::new();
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
                if state == LIVE && (id >= 1 << 63 || ids.insert(id, slot).is_some()) {
                    return Err(bad("an id twice or out of range").into());
                }
                store.set_state(slot, state);
            }
            _ => return Err(bad("a slot state out of place").into()),
        }
        let n = i.u32()? as usize;
        if n > settings.max_degree {
            return Err(bad("an adjacency list longer than the degree").into());
        }
        let list = (0..n).map(|_| i.u32()).collect::<io::Result<Vec<_>>>()?;
        let twice = (1..list.len()).any(|j| list[..j].contains(&list[j]));
        if twice || list.iter().any(|&x| x as usize >= slots) {
            return Err(bad("a link out of range or twice").into());
        }
        store.write_links(slot, &list, true);
    }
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
        coder: Coder::new(quantizer, cosine),
        settings,
        ids,
        tag,
        payload,
    })
}
