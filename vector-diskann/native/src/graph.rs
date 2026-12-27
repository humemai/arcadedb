//! Adapted from humemai/tiervec (Apache-2.0), `adapters/diskann3-store/src/graph.rs` at 18444784: the redo log and the change counts are gone,
//! a delete runs alone, and `remap` and `walk` are new. See ../NOTICE.
//!
//! The provider: the accessor traits of the crate `diskann` over [`Store`], and the three operations (insert, delete, search) with the library's own
//! algorithms. The shape of the accessors (which trait does what, the element wrapper of the prune view, the truncating append) follows
//! `diskann-inmem` of DiskANN (Copyright (c) Microsoft Corporation, MIT license, see ../NOTICE); the code here is written against the store
//! of this crate.

use crate::codes::{Coder, Query};
use crate::store::{FROZEN, LIVE, RETIRED, START, Store};
use diskann::graph::adjacencylist::Empty;
use diskann::graph::algorithms::{inplace_delete, insert};
use diskann::graph::glue::{self, HybridPredicate};
use diskann::graph::search::Knn;
use diskann::graph::search_output_buffer::IdDistance;
use diskann::graph::{self, AdjacencyList, SearchOutputBuffer, workingset};
use diskann::neighbor::Neighbor;
use diskann::{ANNError, ANNResult};
use diskann_utils::Reborrow;
use diskann_vector::DistanceFunction;
use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::num::NonZeroUsize;
use std::pin::pin;
use std::task::{Context, Poll, Waker};

/// How many codes ahead the beam expansion prefetches (the value of `diskann-inmem`).
const LOOKAHEAD: usize = 12;
/// Replacements of the in-place delete (the value of `diskann-inmem`).
const REPLACEMENTS: NonZeroUsize = NonZeroUsize::new(3).unwrap();
/// How many of the nearest rows are looked at for one that can take a link to a row that no walk reaches.
const NEAR: usize = 64;

/// How an insert ended.
#[derive(Debug, PartialEq, Eq)]
pub enum Insertion {
    Done,
    Exists,
    /// no memory for another chunk of slots
    Full,
}

/// The index: the store, the codes, the graph settings, and the map from the caller's id to the slot.
pub struct Graph {
    pub store: Store,
    pub coder: Coder,
    pub config: graph::Config,
    pub ids: parking_lot::Mutex<HashMap<u64, u32>>,
    /// Inserts and deletes hold it for reading (they run beside each other); a remap and a save hold it alone. Searches never take it.
    pub writes: parking_lot::RwLock<()>,
    /// An insert and a delete hold the one of their id: a delete that came while its row is still being inserted would retire a slot that the insert
    /// then makes live.
    pub turns: Turns,
    /// A search reads ids while it holds this; `remap` renames with no search in between.
    pub names: parking_lot::RwLock<()>,
}

/// A lock for each of many groups of ids: writes of two ids hardly ever meet in one.
pub struct Turns(Box<[parking_lot::Mutex<()>]>);

impl Default for Turns {
    fn default() -> Self {
        Self((0..1024).map(|_| parking_lot::Mutex::new(())).collect())
    }
}

impl Turns {
    fn of(&self, id: u64) -> parking_lot::MutexGuard<'_, ()> {
        self.0[id as usize % self.0.len()].lock()
    }
}

/// Every future of a provider that works in memory is ready at the first poll.
fn now<F: Future>(f: F) -> ANNResult<F::Output> {
    match pin!(f).poll(&mut Context::from_waker(Waker::noop())) {
        Poll::Ready(x) => Ok(x),
        Poll::Pending => Err(ANNError::message("an in-memory future was not ready")),
    }
}

impl Graph {
    fn search_accessor(&self, query: Query) -> Search<'_> {
        Search {
            ix: self,
            query,
            list: Vec::with_capacity(self.store.max_degree),
        }
    }

    /// `v` is prepared (unit length for cosine).
    pub fn insert(&self, id: u64, v: &[f32]) -> ANNResult<Insertion> {
        let _w = self.writes.read();
        let _t = self.turns.of(id);
        // before the guard: our own reader count would keep `acquire` from advancing the epoch
        let Some(slot) = self.store.acquire() else {
            return Ok(if self.ids.lock().contains_key(&id) {
                Insertion::Exists
            } else {
                Insertion::Full
            });
        };
        let _g = self.store.epochs.enter();
        // the id is taken here, under one lock, so that two inserts of one id cannot both pass
        match self.ids.lock().entry(id) {
            std::collections::hash_map::Entry::Occupied(_) => {
                self.store.set_state(slot, RETIRED);
                self.store.retire(slot);
                return Ok(Insertion::Exists);
            }
            std::collections::hash_map::Entry::Vacant(e) => e.insert(slot),
        };
        let done = (|| {
            // SAFETY: the slot came from `acquire` and is not published yet
            self.coder.encode(unsafe { self.store.code_mut(slot) }, v)?;
            self.store.set_id(slot, id);
            self.store.set_state(slot, LIVE);
            let mut access = Insert {
                search: self.search_accessor(self.coder.row(v)?),
                prune: Prune { ix: self },
            };
            now(insert::insert(&mut access, &self.config, slot))?
        })();
        if done.is_err() {
            self.ids.lock().remove(&id);
            self.store.set_state(slot, RETIRED);
            self.store.retire(slot);
        }
        done?;
        Ok(Insertion::Done)
    }

    /// The library's in-place delete (two hops, 3 replacements). `Ok(false)`: the id is not there.
    ///
    /// It repairs link lists beside other writes. The library reads a list, chooses, and writes it, so of two that repair one list at once the later
    /// wins, as with two inserts. What that costs was measured: no more rows are lost with four threads than with one.
    pub fn delete(&self, id: u64) -> ANNResult<bool> {
        let _w = self.writes.read();
        let _t = self.turns.of(id);
        let _g = self.store.epochs.enter();
        let Some(slot) = self.ids.lock().remove(&id) else {
            return Ok(false);
        };
        // not readable from here on: no search that starts now returns it, and the repair does not link to it
        self.store.set_state(slot, RETIRED);
        let mut access = Delete {
            prune: Prune { ix: self },
        };
        let kind = inplace_delete::TwoHopAndOneHop {
            replacements: REPLACEMENTS,
        };
        let mut workspace = inplace_delete::Workspace::new();
        let done = now(workspace.two_hop_and_one_hop(&mut access, &kind, &self.config, slot));
        self.store.retire(slot);
        done??;
        Ok(true)
    }

    /// Gives rows new ids, all at once (the host renumbers its ids when it rewrites its data file). An old id that is not there is left out.
    /// `Err`: a new id is taken twice; nothing has changed then.
    pub fn remap(&self, old: &[u64], new: &[u64]) -> Result<(), String> {
        let _w = self.writes.write();
        let _n = self.names.write();
        let mut ids = self.ids.lock();
        let mut moved = Vec::with_capacity(old.len());
        let mut left = ids.clone();
        for (&o, &n) in old.iter().zip(new) {
            if let Some(slot) = left.remove(&o) {
                moved.push((n, slot));
            }
        }
        for &(n, slot) in &moved {
            if left.insert(n, slot).is_some() {
                return Err(format!("remap: id {n} is taken twice"));
            }
        }
        for &(n, slot) in &moved {
            self.store.set_id(slot, n);
        }
        *ids = left;
        Ok(())
    }

    /// Returns the live rows, and those of them that no path from the start point reaches: a search can never return these, whatever its effort,
    /// and its recall does not show which they are.
    pub fn walk(&self) -> (usize, usize) {
        let _w = self.writes.write();
        let _g = self.store.epochs.enter();
        let reached = Reached::new(&self.store);
        let found = (0..)
            .zip(&reached.seen)
            .filter(|&(slot, &seen)| seen && self.store.state(slot) == LIVE)
            .count();
        let live = self.ids.lock().len();
        (live, live - found)
    }

    /// Gives every row that no path reaches a link from one that is reached. Returns how many links that took; with none lost, which is the
    /// normal case, one walk over the graph is all it does.
    pub fn link_lost(&self) -> usize {
        let _w = self.writes.write();
        let _g = self.store.epochs.enter();
        let mut reached = Reached::new(&self.store);
        let mut linked = 0;
        for slot in 0..reached.seen.len() as u32 {
            // one linked before may have led here
            if !reached.seen[slot as usize] && self.store.state(slot) == LIVE {
                self.link(slot);
                reached.from(slot);
                linked += 1;
            }
        }
        linked
    }

    /// A link to `lost` from a reached row near it.
    fn link(&self, lost: u32) {
        let near = self.near(lost);
        let mut links = Vec::new();
        for &from in &near {
            self.live_links(from, &mut links);
            // a link to a deleted row is room too
            if links.len() < self.store.max_degree {
                links.push(lost);
                self.store.write_links(from, &links, true);
                return;
            }
        }
        // all of them are full: the nearest gives one of its links to `lost`, so that the way to that row now leads through `lost`
        let from = near[0];
        self.live_links(from, &mut links);
        let moved = links.pop().expect("a full list");
        links.push(lost);
        self.store.write_links(from, &links, true);
        self.live_links(lost, &mut links);
        if !links.contains(&moved) {
            // no reached row depends on a link of `lost`, which was not reached
            links.truncate(self.store.max_degree - 1);
            links.push(moved);
            self.store.write_links(lost, &links, true);
        }
    }

    fn live_links(&self, slot: u32, out: &mut Vec<u32>) {
        self.store.links(slot, out);
        out.retain(|&x| self.store.readable(x));
    }

    /// The rows nearest to `slot` by their codes that a walk from the start point meets, nearest first; all of them are reached ones.
    fn near(&self, slot: u32) -> Vec<u32> {
        let code = self.store.code(slot);
        let distance = |to: u32| {
            let pair = code.zip(self.store.code(to));
            pair.and_then(|(a, b)| self.coder.between(a, b))
                .unwrap_or(f32::MAX)
        };
        // (distance, slot, its links were followed)
        let mut beam = vec![(distance(START), START, false)];
        let mut met = HashSet::from([START]);
        let mut links = Vec::new();
        while let Some(next) = beam.iter_mut().find(|x| !x.2) {
            next.2 = true;
            let from = next.1;
            self.live_links(from, &mut links);
            for &to in &links {
                if met.insert(to) {
                    let d = distance(to);
                    let at = beam.partition_point(|x| x.0 <= d);
                    beam.insert(at, (d, to, false));
                }
            }
            beam.truncate(NEAR);
        }
        beam.into_iter().map(|x| x.1).collect()
    }

    pub fn search(&self, v: &[f32], knn: Knn, ids: &mut [u64], d: &mut [f32]) -> ANNResult<usize> {
        let _n = self.names.read();
        let _g = self.store.epochs.enter();
        let mut accessor = self.search_accessor(self.coder.query(v)?);
        let mut out = IdDistance::new(ids, d);
        now(<Knn as graph::Search<u32>>::search(
            knn,
            &mut accessor,
            Translate,
            &mut out,
        ))??;
        Ok(out.current_len())
    }
}

impl Graph {
    /// The nearest of the rows `among`, by their codes and without the graph: at most `ids.len()` of them, nearest first. An id that is not there
    /// is left out.
    pub fn nearest_among(
        &self,
        v: &[f32],
        among: &[u64],
        ids: &mut [u64],
        d: &mut [f32],
    ) -> ANNResult<usize> {
        let _n = self.names.read();
        let _g = self.store.epochs.enter();
        let accessor = self.search_accessor(self.coder.query(v)?);
        let mut slots = Vec::with_capacity(among.len());
        // in parts, so that writers get the lock in between
        for part in among.chunks(512) {
            let map = self.ids.lock();
            for slot in part.iter().filter_map(|id| map.get(id)) {
                slots.push(*slot);
            }
        }
        // in the order they lie in
        slots.sort_unstable();
        slots.dedup();
        let mut near: Vec<(f32, u32)> = Vec::with_capacity(slots.len());
        for (i, &slot) in slots.iter().enumerate() {
            if let Some(&ahead) = slots.get(i + LOOKAHEAD) {
                self.store.prefetch(ahead);
            }
            if let Some(d) = accessor.distance(slot) {
                near.push((d, slot));
            }
        }
        let order = |a: &(f32, u32), b: &(f32, u32)| a.0.total_cmp(&b.0).then(a.1.cmp(&b.1));
        let k = ids.len().min(near.len());
        if k < near.len() {
            near.select_nth_unstable_by(k, order);
            near.truncate(k);
        }
        near.sort_unstable_by(order);
        for (i, &(distance, slot)) in near.iter().enumerate() {
            (ids[i], d[i]) = (self.store.id(slot), distance);
        }
        Ok(k)
    }
}

/// The slots that a walk from the start point reaches: it follows links only to readable slots, as a search does.
struct Reached<'a> {
    store: &'a Store,
    seen: Vec<bool>,
}

impl<'a> Reached<'a> {
    fn new(store: &'a Store) -> Self {
        let mut reached = Self {
            store,
            seen: vec![false; store.slots()],
        };
        reached.from(START);
        reached
    }

    /// Marks `slot` and all that is reached from it.
    fn from(&mut self, slot: u32) {
        if std::mem::replace(&mut self.seen[slot as usize], true) {
            return;
        }
        let mut todo = vec![slot];
        let mut links = Vec::new();
        while let Some(slot) = todo.pop() {
            self.store.links(slot, &mut links);
            for &next in &links {
                if self.store.readable(next)
                    && let Some(seen) = self.seen.get_mut(next as usize)
                    && !std::mem::replace(seen, true)
                {
                    todo.push(next);
                }
            }
        }
    }
}

pub struct Search<'a> {
    ix: &'a Graph,
    query: Query,
    list: Vec<u32>,
}

impl Search<'_> {
    #[inline]
    fn distance(&self, slot: u32) -> Option<f32> {
        self.ix
            .coder
            .distance(&self.query, self.ix.store.code(slot)?)
    }

    fn expand<I, P, F>(&mut self, ids: I, pred: &mut P, mut found: F)
    where
        I: Iterator<Item = u32>,
        P: HybridPredicate<u32>,
        F: FnMut(u32, f32),
    {
        let store = &self.ix.store;
        let mut list = std::mem::take(&mut self.list);
        for i in ids {
            store.links(i, &mut list);
            list.retain(|x| pred.eval_mut(x));
            for &ahead in list.iter().take(LOOKAHEAD) {
                store.prefetch(ahead);
            }
            for (j, &x) in list.iter().enumerate() {
                if let Some(&ahead) = list.get(j + LOOKAHEAD) {
                    store.prefetch(ahead);
                }
                if let Some(d) = self.distance(x) {
                    found(x, d);
                }
            }
        }
        self.list = list;
    }
}

impl diskann::HasId for Search<'_> {
    type Id = u32;
}

impl glue::SearchAccessor for Search<'_> {
    fn starting_points(&mut self) -> impl Future<Output = ANNResult<Vec<u32>>> + Send {
        std::future::ready(Ok(vec![START]))
    }

    fn start_point_distances<F>(&mut self, mut f: F) -> impl Future<Output = ANNResult<()>> + Send
    where
        F: FnMut(u32, f32) + Send,
    {
        let r = match self.distance(START) {
            Some(d) => {
                f(START, d);
                Ok(())
            }
            None => Err(ANNError::message("no start point")),
        };
        std::future::ready(r)
    }

    fn expand_beam<Itr, P, F>(
        &mut self,
        ids: Itr,
        mut pred: P,
        on_neighbors: F,
    ) -> impl Future<Output = ANNResult<()>> + Send
    where
        Itr: Iterator<Item = u32> + Send,
        P: HybridPredicate<u32> + Send + Sync,
        F: FnMut(u32, f32) + Send,
    {
        self.expand(ids, &mut pred, on_neighbors);
        std::future::ready(Ok(()))
    }

    fn max_degree_hint(&self) -> Option<NonZeroUsize> {
        NonZeroUsize::new(self.ix.store.max_degree)
    }
}

/// From slots to the caller's ids: the start point and deleted slots are left out.
#[derive(Clone, Copy)]
struct Translate;

impl<'a> glue::SearchPostProcess<Search<'a>, u64> for Translate {
    type Error = ANNError;

    fn post_process<I, B>(
        &self,
        accessor: &mut Search<'a>,
        candidates: I,
        output: &mut B,
    ) -> impl Future<Output = ANNResult<usize>> + Send
    where
        I: Iterator<Item = Neighbor<u32>> + Send,
        B: SearchOutputBuffer<u64> + Send + ?Sized,
    {
        let store = &accessor.ix.store;
        let before = output.current_len();
        for n in candidates {
            let slot = *n.id();
            if store.state(slot) != LIVE {
                continue;
            }
            if !output
                .push(Neighbor::new(store.id(slot), *n.distance()))
                .is_available()
            {
                break;
            }
        }
        std::future::ready(Ok(output.current_len() - before))
    }
}

pub struct Prune<'a> {
    ix: &'a Graph,
}

/// A code, as the prune view hands it out.
#[derive(Clone, Copy)]
pub struct Element<'a>(&'a [u8]);

impl<'a> Reborrow<'a> for Element<'_> {
    type Target = Element<'a>;
    fn reborrow(&'a self) -> Self::Target {
        Element(self.0)
    }
}

pub struct Between<'a>(&'a Coder);

impl DistanceFunction<Element<'_>, Element<'_>, f32> for Between<'_> {
    #[inline]
    fn evaluate_similarity(&self, x: Element<'_>, y: Element<'_>) -> f32 {
        let c = self.0;
        c.between(x.0, y.0).unwrap_or(f32::MAX)
    }
}

impl diskann::HasId for Prune<'_> {
    type Id = u32;
}

impl glue::PruneAccessor for Prune<'_> {
    type Neighbors<'a>
        = Self
    where
        Self: 'a;
    type ElementRef<'a> = Element<'a>;
    type View<'a>
        = &'a Self
    where
        Self: 'a;
    type Distance<'a>
        = Between<'a>
    where
        Self: 'a;

    fn neighbors(&mut self) -> impl std::borrow::BorrowMut<Self> + Send {
        self
    }

    async fn fill<'a, Itr>(&'a mut self, _itr: Itr) -> ANNResult<(&'a Self, Between<'a>)>
    where
        Itr: ExactSizeIterator<Item = u32> + Clone + Send + Sync,
    {
        let coder = &self.ix.coder;
        Ok((self, Between(coder)))
    }
}

impl workingset::View<u32> for &Prune<'_> {
    type ElementRef<'a> = Element<'a>;
    type Element<'a>
        = Element<'a>
    where
        Self: 'a;

    fn get(&self, id: u32) -> Option<Element<'_>> {
        self.ix.store.code(id).map(Element)
    }
}

impl glue::NeighborAccessor for Prune<'_> {
    fn get_neighbors(
        &mut self,
        id: u32,
        neighbors: Empty<'_, u32>,
    ) -> impl Future<Output = ANNResult<()>> + Send {
        let mut list = Vec::new();
        self.ix.store.links(id, &mut list);
        let out = neighbors.take();
        let mut to = out.resize(list.len());
        to.copy_from_slice(&list);
        to.finish(list.len());
        std::future::ready(Ok(()))
    }
}

impl glue::NeighborAccessorMut for Prune<'_> {
    fn set_neighbors(
        &mut self,
        id: u32,
        neighbors: &[u32],
    ) -> impl Future<Output = ANNResult<()>> + Send {
        self.ix.store.write_links(id, neighbors, true);
        std::future::ready(Ok(()))
    }

    /// Appends what fits: the list can have changed since the library read it.
    fn append_vector(
        &mut self,
        id: u32,
        neighbors: &[u32],
    ) -> impl Future<Output = ANNResult<()>> + Send {
        self.ix.store.write_links(id, neighbors, false);
        std::future::ready(Ok(()))
    }
}

struct Insert<'a> {
    search: Search<'a>,
    prune: Prune<'a>,
}

impl diskann::HasId for Insert<'_> {
    type Id = u32;
}

impl<'a> insert::Access for Insert<'a> {
    type SearchAccessor<'x>
        = Search<'a>
    where
        Self: 'x;
    type PruneAccessor<'x>
        = Prune<'a>
    where
        Self: 'x;

    fn search_accessor(&mut self) -> impl std::borrow::BorrowMut<Search<'a>> + Send {
        &mut self.search
    }

    fn prune_accessor(&mut self) -> impl std::borrow::BorrowMut<Prune<'a>> + Send {
        &mut self.prune
    }
}

struct Delete<'a> {
    prune: Prune<'a>,
}

impl diskann::HasId for Delete<'_> {
    type Id = u32;
}

impl<'a> inplace_delete::Access for Delete<'a> {
    type PruneAccessor<'x>
        = Prune<'a>
    where
        Self: 'x;

    fn prune_accessor(&mut self) -> impl std::borrow::BorrowMut<Prune<'a>> + Send {
        &mut self.prune
    }

    fn keep_live(
        &mut self,
        ids: &mut AdjacencyList<u32>,
    ) -> impl Future<Output = ANNResult<()>> + Send {
        let store = &self.prune.ix.store;
        ids.retain(|i| store.readable(*i));
        // the library reads the lists of all of them next
        ids.iter().for_each(|i| store.prefetch_links(*i));
        std::future::ready(Ok(()))
    }
}

/// The start point is never a result and never a slot to reclaim.
pub fn freeze_start(graph: &Graph, v: &[f32]) -> ANNResult<()> {
    // SAFETY: the graph is not shared yet
    graph
        .coder
        .encode(unsafe { graph.store.code_mut(START) }, v)?;
    graph.store.set_state(START, FROZEN);
    Ok(())
}
