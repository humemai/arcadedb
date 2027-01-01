//! The codes the graph keeps in memory, one [`Coder`] per graph, and the distances on them.
//!
//! At 32 and 16 bits there is no quantizer: a code is the row itself, as float32 or float16, compared by `diskann-vector`'s distances.
//! Every quantizer here is `diskann-quantization`'s: minmax (each row with a range of its own) at 8 bits, and spherical (the crate's RaBitQ
//! variant) below. This module picks one per width. The spherical ones are trained on the first rows.

use diskann::{ANNError, ANNResult};
use diskann_quantization::algorithms::transforms::{
    NullTransform, TargetDim, Transform, TransformKind,
};
use diskann_quantization::alloc::{GlobalAllocator, Poly, ScopedAllocator};
use diskann_quantization::minmax::{Data, DataMutRef, MinMaxQuantizer};
use diskann_quantization::spherical::{PreScale, SphericalQuantizer, SupportedMetric, iface};
use diskann_quantization::{CompressInto, num::Positive};
use diskann_utils::ReborrowMut;
use diskann_utils::views::rowmajor::{self, Matrix};
use diskann_vector::conversion::SliceCast;
use diskann_vector::distance::{self, Distance, Metric};
use diskann_vector::{Half, MathematicalValue, PreprocessedDistanceFunction, UnalignedSlice};
use diskann_wide::{Architecture, arch::Target2};
use rand::SeedableRng;
use std::num::NonZeroUsize;

/// Seed of the spherical quantizer's random signs: the same rows give the same codes.
const SEED: u64 = 0x4172_6361_6465;

/// Which quantizer, and for the spherical one its width and what the query is turned into.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// no quantizer: the float32 numbers of the row
    Full,
    /// no quantizer: the float16 numbers nearest to the row's
    Half,
    PerRow8,
    Spherical(u32, iface::QueryLayout),
}

/// What a code of each width a graph can be built with is. 32 and 16 bits keep the row as it is; the quantizers of the others were chosen by
/// measurement on 768d and 1536d text embeddings (README.md): minmax at 8 bits, spherical below. A 1-bit code is compared with a query of 4 bits, which costs no recall after reranking.
pub fn kind(width: u32) -> Option<Kind> {
    use iface::QueryLayout::{FourBitTransposed, FullPrecision};
    match width {
        32 => Some(Kind::Full),
        16 => Some(Kind::Half),
        8 => Some(Kind::PerRow8),
        4 => Some(Kind::Spherical(4, FullPrecision)),
        2 => Some(Kind::Spherical(2, FullPrecision)),
        1 => Some(Kind::Spherical(1, FourBitTransposed)),
        _ => None,
    }
}

/// The rows around the middle of the sample whose mean is the center.
const AROUND: usize = 8;
/// The largest number, up or down, that is coded: a distance is the square of two of them, once for each dimension, in `f32`.
const LARGEST: f64 = 1e15;

/// 8 bits per dimension, each row with a range of its own: a row far from the first ones is coded as well as they are, so the codes stay
/// good while the data moves, and nothing is ever trained again.
///
/// The code is of the row minus `center`, a point in the middle of the first rows, times `scale`, which makes the usual distance from it 1: a
/// range that takes in the way to zero leaves few steps for what rows far from it differ in, and the library tells no numbers apart that are
/// within 1e-8. Both are chosen once, when the graph is made. A row more than [`LARGEST`] times as
/// far out as is usual is coded as one that is not so far.
///
/// Cosine is l2 here: for rows of length 1 the squared distance is twice the cosine distance, so the order is the same.
///
/// Adapted from HumemDB (`crates/humemdb-vector/src/graph.rs`, Apache-2.0).
pub struct PerRow8 {
    quantizer: MinMaxQuantizer,
    center: Vec<f32>,
    scale: f64,
}

impl PerRow8 {
    fn new(center: Vec<f32>, scale: f64) -> Result<Self, String> {
        let dim = NonZeroUsize::new(center.len()).ok_or("no dimensions")?;
        if !(scale > 0.0 && scale.is_finite()) || center.iter().any(|x| !x.is_finite()) {
            return Err("quantizer out of range".into());
        }
        // the whole range of a row is coded, and the row is not turned: neither is needed at 8 bits
        let grid = Positive::new(1.0).map_err(|e| e.to_string())?;
        Ok(Self {
            quantizer: MinMaxQuantizer::new(Transform::Null(NullTransform::new(dim)), grid),
            center,
            scale,
        })
    }

    /// The center is the mean of the rows [`AROUND`] the middle of the sample, where the middle is that of each dimension by itself, so that a
    /// row far from the rest does not move it.
    fn of(sample: rowmajor::Ref<'_, f32>) -> Result<Self, String> {
        let (rows, dim) = (sample.nrows(), sample.ncols());
        if rows == 0 {
            return Err("no sample".into());
        }
        let mut column = vec![0.0f32; rows];
        let middle: Vec<f32> = (0..dim)
            .map(|d| {
                for (x, row) in column.iter_mut().zip(sample.rows()) {
                    *x = row[d];
                }
                *column.select_nth_unstable_by(rows / 2, f32::total_cmp).1
            })
            .collect();
        let off = |row: &[f32], from: &[f32]| -> f64 {
            let pairs = row.iter().zip(from);
            pairs
                .map(|(x, m)| (f64::from(*x) - f64::from(*m)).powi(2))
                .sum()
        };
        let mut near: Vec<(f64, &[f32])> = sample.rows().map(|r| (off(r, &middle), r)).collect();
        near.sort_by(|a, b| a.0.total_cmp(&b.0));
        let around = &near[..AROUND.min(rows)];
        let center: Vec<f32> = (0..dim)
            .map(|d| {
                let sum: f64 = around.iter().map(|(_, r)| f64::from(r[d])).sum();
                (sum / around.len() as f64) as f32
            })
            .collect();
        let mut far: Vec<f64> = near.iter().map(|(_, r)| off(r, &center)).collect();
        let usual = far
            .select_nth_unstable_by(rows / 2, f64::total_cmp)
            .1
            .sqrt();
        // rows that are all alike have no usual distance
        Self::new(center, if usual > 0.0 { 1.0 / usual } else { 1.0 })
    }

    fn code_bytes(&self) -> usize {
        Head::BYTES + self.center.len()
    }

    fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        let v: Vec<f32> = v
            .iter()
            .zip(&self.center)
            .map(|(x, c)| {
                let x = (f64::from(*x) - f64::from(*c)) * self.scale;
                x.clamp(-LARGEST, LARGEST) as f32
            })
            .collect();
        // the library's own form: its sums, then the steps
        let mut coded = vec![0; Data::<8>::canonical_bytes(v.len())];
        let mut row =
            DataMutRef::<8>::from_canonical_front_mut(&mut coded, v.len()).map_err(err)?;
        self.quantizer
            .compress_into(v.as_slice(), row.reborrow_mut())
            .map_err(err)?;
        let meta = row.meta();
        let (head, steps) = out
            .split_first_chunk_mut::<{ Head::BYTES }>()
            .ok_or_else(|| err("no room for a code"))?;
        if steps.len() != v.len() {
            return Err(err("wrong length of a code"));
        }
        steps.copy_from_slice(&coded[coded.len() - v.len()..]);
        *head = Head::of(meta.b, meta.a, steps).to_bytes();
        Ok(())
    }

    /// The squared length, scaled, of the row that a code stands for. Of that one and not of the row itself: what the code gets wrong is then
    /// in the distance and in the length alike, and falls out of [`Coder::distance`].
    fn squared_length(&self, code: &[u8]) -> Option<f64> {
        let (head, steps) = code.split_first_chunk::<{ Head::BYTES }>()?;
        let head = Head::read(head);
        let pairs = self.center.iter().zip(steps);
        Some(
            pairs
                .map(|(c, x)| {
                    let x = f64::from(head.low) + f64::from(head.step) * f64::from(*x);
                    (f64::from(*c) * self.scale + x).powi(2)
                })
                .sum(),
        )
    }

    #[inline]
    fn between(&self, x: &[u8], y: &[u8]) -> Option<f64> {
        // the instructions of the CPU this runs on
        between(self.center.len(), x, y, |x, y| {
            diskann_wide::arch::dispatch2(Product, x, y)
        })
    }
}

/// In front of the steps of a row: a number is `low + step * its u8`. The library keeps `f32` sums of these instead, too coarse to tell a row
/// from one that is close to it: at 3,072 dimensions it can put another row before the equal one, or give a squared distance below zero.
#[derive(Clone, Copy)]
struct Head {
    low: f32,
    step: f32,
    /// of the `u8`s, and of their squares, which fit for the 65,536 dimensions a graph can have
    sum: u32,
    squares: u32,
}

impl Head {
    const BYTES: usize = 16;

    fn of(low: f32, step: f32, steps: &[u8]) -> Self {
        Self {
            low,
            step,
            sum: steps.iter().map(|x| u32::from(*x)).sum(),
            squares: steps.iter().map(|x| u32::from(*x).pow(2)).sum(),
        }
    }

    fn to_bytes(self) -> [u8; Self::BYTES] {
        let words = [
            self.low.to_bits(),
            self.step.to_bits(),
            self.sum,
            self.squares,
        ];
        let mut out = [0; Self::BYTES];
        for (to, word) in out.as_chunks_mut::<4>().0.iter_mut().zip(words) {
            *to = word.to_le_bytes();
        }
        out
    }

    #[inline]
    fn read(bytes: &[u8; Self::BYTES]) -> Self {
        let words = bytes.as_chunks::<4>().0;
        let word = |i: usize| u32::from_le_bytes(words[i]);
        Self {
            low: f32::from_bits(word(0)),
            step: f32::from_bits(word(1)),
            sum: word(2),
            squares: word(3),
        }
    }
}

/// The sum of the products of two rows of `u8`, exact. The library's own is an `f32`, which is exact up to 2^24.
struct Product;

impl Product {
    /// 256 * 255 * 255 is less than 2^24
    const EXACT: usize = 256;
}

impl<A> Target2<A, u64, &[u8], &[u8]> for Product
where
    A: Architecture,
    distance::InnerProduct: for<'a> Target2<A, MathematicalValue<f32>, &'a [u8], &'a [u8]>,
{
    #[inline(always)]
    fn run(self, arch: A, x: &[u8], y: &[u8]) -> u64 {
        // a loop and no closures, which the compiler may leave outside of the code that has the instructions of `arch`
        let mut sum = 0;
        for (x, y) in x.chunks(Self::EXACT).zip(y.chunks(Self::EXACT)) {
            sum += distance::InnerProduct {}.run(arch, x, y).into_inner() as u64;
        }
        sum
    }
}

/// The squared distance of the rows that two codes stand for.
#[inline]
fn between(
    dim: usize,
    x: &[u8],
    y: &[u8],
    product: impl FnOnce(&[u8], &[u8]) -> u64,
) -> Option<f64> {
    let (a, x) = x.split_first_chunk::<{ Head::BYTES }>()?;
    let (b, y) = y.split_first_chunk::<{ Head::BYTES }>()?;
    if x.len() != dim || y.len() != dim {
        return None;
    }
    let (a, b) = (Head::read(a), Head::read(b));
    let low = f64::from(a.low) - f64::from(b.low);
    let (s, t) = (f64::from(a.step), f64::from(b.step));
    // the sum over the dimensions of (low + s * x - t * y) squared
    let squares = s * s * f64::from(a.squares) + t * t * f64::from(b.squares)
        - 2.0 * s * t * product(x, y) as f64;
    let sums = 2.0 * low * (s * f64::from(a.sum) - t * f64::from(b.sum));
    Some((squares + sums + low * low * dim as f64).max(0.0))
}

/// The largest float16. A number further out is kept as this one, not as an infinity, which has no distance to another infinity.
const LARGEST_HALF: f32 = 65504.0;

/// 32 and 16 bits: a code is the numbers of the row, with nothing taken off them (no center, no scale) and nothing trained, so there is
/// nothing to save either. Cosine rows come at unit length, and are walked by squared L2 like the 8-bit ones.
///
/// For dot products the row is the one of [`Sphere`], compared by the library's inner product: the query has the length 1, so the order is the
/// one of the dot products for rows longer than the longest of the sample too. A search ranks by `-dot` as it is; pruning and inserts take
/// `1 - dot`, the distance of rows on a sphere (added to a search's, the 1 would make ties of small dot products).
///
/// At 16 bits a dot product row has a float32 in front: what its numbers were divided by to fit into float16. It is 1 unless the row is more
/// than [`LARGEST_HALF`] times as long as the longest of the sample.
struct Plain {
    /// the numbers in a code
    len: usize,
    dot: bool,
    distance: PlainDistance,
}

enum PlainDistance {
    Full(Distance<f32, f32>),
    Half(Distance<Half, Half>),
}

impl Plain {
    fn new(half: bool, dim: usize, dot: bool) -> Self {
        let len = dim + usize::from(dot);
        let metric = if dot {
            Metric::InnerProduct
        } else {
            Metric::L2
        };
        // the library picks the instructions of the CPU this runs on
        let distance = if half {
            PlainDistance::Half(Distance::new(metric, Some(len)))
        } else {
            PlainDistance::Full(Distance::new(metric, Some(len)))
        };
        Self { len, dot, distance }
    }

    /// The bytes of the factor in front of the numbers.
    fn head(&self) -> usize {
        match self.distance {
            PlainDistance::Half(_) if self.dot => size_of::<f32>(),
            _ => 0,
        }
    }

    fn code_bytes(&self) -> usize {
        let size = match self.distance {
            PlainDistance::Full(_) => size_of::<f32>(),
            PlainDistance::Half(_) => size_of::<Half>(),
        };
        self.head() + self.len * size
    }

    fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        if v.len() != self.len || out.len() != self.code_bytes() {
            return Err(err("wrong length of a code"));
        }
        let (head, out) = out.split_at_mut(self.head());
        match self.distance {
            PlainDistance::Full(_) => {
                for (to, x) in out.as_chunks_mut::<4>().0.iter_mut().zip(v) {
                    *to = x.to_le_bytes();
                }
            }
            PlainDistance::Half(_) => {
                let factor = if head.is_empty() {
                    1.0
                } else {
                    let most = v.iter().fold(0.0f32, |most, x| most.max(x.abs()));
                    let factor = (most / LARGEST_HALF).max(1.0);
                    head.copy_from_slice(&factor.to_le_bytes());
                    factor
                };
                let v: Vec<f32> = v
                    .iter()
                    .map(|x| (x / factor).clamp(-LARGEST_HALF, LARGEST_HALF))
                    .collect();
                let mut half = vec![Half::default(); v.len()];
                diskann_wide::arch::dispatch2(
                    SliceCast::<Half, f32>::new(),
                    half.as_mut_slice(),
                    v.as_slice(),
                );
                for (to, x) in out.as_chunks_mut::<2>().0.iter_mut().zip(half) {
                    *to = x.to_le_bytes();
                }
            }
        }
        Ok(())
    }

    /// Squared L2, or `-dot`: what a search ranks by.
    #[inline]
    fn ranked(&self, x: &[u8], y: &[u8]) -> Option<f32> {
        if x.len() != self.code_bytes() || y.len() != self.code_bytes() {
            return None;
        }
        let (a, x) = x.split_at(self.head());
        let (b, y) = y.split_at(self.head());
        // SAFETY (both arms): each code holds `len` numbers of that size (checked above), which need not be aligned, and any bytes are a number.
        // The targets are all little-endian, as the codes are.
        let d = match &self.distance {
            PlainDistance::Full(f) => {
                let [x, y] =
                    [x, y].map(|c| unsafe { UnalignedSlice::new(c.as_ptr().cast(), self.len) });
                f.call_unaligned(x, y)
            }
            PlainDistance::Half(f) => {
                let [x, y] =
                    [x, y].map(|c| unsafe { UnalignedSlice::new(c.as_ptr().cast(), self.len) });
                f.call_unaligned(x, y)
            }
        };
        if !self.dot {
            return Some(d);
        }
        let factor = |head: &[u8]| {
            head.first_chunk()
                .map_or(1.0, |b| f64::from(f32::from_le_bytes(*b)))
        };
        // the library's inner product is minus the dot product. Rows far longer than the sample's can add up to infinities of both signs
        let d = f64::from(d) * factor(a) * factor(b);
        Some(if d.is_nan() {
            f32::MAX
        } else {
            d.clamp(f64::from(f32::MIN), f64::from(f32::MAX)) as f32
        })
    }

    /// Squared L2, or `1 - dot`: the distance the graph is built with.
    #[inline]
    fn between(&self, x: &[u8], y: &[u8]) -> Option<f32> {
        let d = self.ranked(x, y)?;
        Some(if self.dot { (1.0 + d).min(f32::MAX) } else { d })
    }
}

enum Inner {
    Plain(Plain),
    PerRow(PerRow8),
    Spherical(Poly<dyn iface::Quantizer>, iface::QueryLayout),
}

/// A search's (or an insert's) vector, ready to be compared with codes.
pub enum Query {
    /// coded like a row: the library has no fast distance from floats to 8-bit codes, and a 16-bit graph compares float16 with float16
    Code(Vec<u8>),
    /// coded like a row, to order rows by their dot product with it
    Dot(Vec<u8>),
    Spherical(iface::QueryComputer),
}

/// Dot products: how a graph of distances orders rows by them.
///
/// Each row gets one more number, that brings its length to that of the longest row of the sample; the query gets a zero there and that same
/// length. Then |q - x|² = 2 * longest² - 2 * q·x, so the nearest row is the one with the largest dot product, and the graph is one of rows on a
/// sphere, as for cosine: the way to a short row is as good as to a long one. (Links chosen by the dot product itself all go to long rows: of
/// rows with lengths from 1 to 16, 28% were on no path.)
///
/// A row that is longer than the longest of the sample would need the root of a number below zero. Between rows it has a zero there. A query
/// takes the number itself, so its order is right for these rows as well.
#[derive(Clone, Copy)]
struct Sphere {
    longest: f64,
}

impl Sphere {
    /// of the number at the end of an 8-bit code
    const BYTES: usize = 8;

    fn of(sample: rowmajor::Ref<'_, f32>) -> Self {
        let longest = sample.rows().map(squared_length).fold(0.0, f64::max).sqrt();
        // rows that are all zero have any length
        Self {
            longest: if longest > 0.0 { longest } else { 1.0 },
        }
    }

    /// The number that a row of this squared length gets, in units of 1 / `scale`; below zero for a row that is too long.
    fn number(&self, squared_length: f64, scale: f64) -> f64 {
        let missing = (self.longest * scale).powi(2) - squared_length;
        missing.abs().sqrt() * missing.signum()
    }

    /// A query with the length of the longest row.
    fn query(&self, v: &[f32], length: f64) -> Vec<f32> {
        let own = squared_length(v).sqrt();
        let factor = if own > 0.0 { length / own } else { 1.0 };
        v.iter().map(|x| (f64::from(*x) * factor) as f32).collect()
    }

    /// A row with its number behind it, all divided by the length of the longest one.
    fn row(&self, v: &[f32]) -> Vec<f32> {
        let number = self
            .number(squared_length(v) / self.longest.powi(2), 1.0 / self.longest)
            .max(0.0) as f32;
        let most = f64::from(f32::MAX);
        let scaled = v.iter().map(|x| f64::from(*x) / self.longest);
        let scaled = scaled.map(|x| x.clamp(-most, most) as f32);
        scaled.chain([number]).collect()
    }
}

fn squared_length(v: &[f32]) -> f64 {
    v.iter().map(|x| f64::from(*x).powi(2)).sum()
}

/// An 8-bit code and the number of [`Sphere`] behind it. An `f64`: for a row much longer than the others the distance from a query is a small
/// difference of large squares.
#[inline]
fn split(code: &[u8]) -> Option<(&[u8], f64)> {
    let (code, number) = code.split_last_chunk::<{ Sphere::BYTES }>()?;
    Some((code, f64::from_le_bytes(*number)))
}

pub struct Coder {
    inner: Inner,
    pub width: u32,
    /// what rows are compared by: [`Metric::L2`], [`Metric::Cosine`], or [`Metric::InnerProduct`]
    pub similarity: Metric,
    /// for dot products only
    sphere: Option<Sphere>,
    dim: usize,
    /// what a spherical quantizer multiplies rows of squared L2 by before it codes them, and so its distances by the square of; else 1
    pre_scale: f32,
}

fn err<E: std::fmt::Display>(e: E) -> ANNError {
    ANNError::message(e.to_string())
}

impl Coder {
    /// The quantizer of `kind` for the rows of `sample` (prepared: unit length for cosine), the first of the graph.
    pub fn train(
        kind: Kind,
        similarity: Metric,
        sample: rowmajor::Ref<'_, f32>,
    ) -> Result<Self, String> {
        let dim = sample.ncols();
        let sphere = (similarity == Metric::InnerProduct).then(|| Sphere::of(sample));
        let mut pre_scale = 1.0;
        let dot = sphere.is_some();
        let (width, inner) = match kind {
            Kind::Full => (32, Inner::Plain(Plain::new(false, dim, dot))),
            Kind::Half => (16, Inner::Plain(Plain::new(true, dim, dot))),
            Kind::PerRow8 => (8, Inner::PerRow(PerRow8::of(sample)?)),
            Kind::Spherical(width, layout) => {
                let metric = SupportedMetric::try_from(similarity).map_err(|e| e.to_string())?;
                let longer: Vec<f32>;
                let sample = match sphere {
                    Some(s) => {
                        longer = sample.rows().flat_map(|v| s.row(v)).collect();
                        rowmajor::Ref::try_from_data(&longer, sample.nrows(), dim + 1)
                            .map_err(|e| e.to_string())?
                    }
                    None => sample,
                };
                let q = SphericalQuantizer::train(
                    sample,
                    // Hadamard rotations over the head and the tail: any dimension, and the code keeps it
                    TransformKind::DoubleHadamard {
                        target_dim: TargetDim::Same,
                    },
                    metric,
                    // on the sphere every row has the length 1
                    match sphere {
                        Some(_) => PreScale::None,
                        None => PreScale::ReciprocalMeanNorm,
                    },
                    &mut rand::rngs::StdRng::seed_from_u64(SEED),
                    GlobalAllocator,
                )
                .map_err(|e| e.to_string())?;
                if similarity == Metric::L2 {
                    pre_scale = q.pre_scale().into_inner();
                }
                let q = match width {
                    4 => q.as_quantizer::<4>(),
                    2 => q.as_quantizer::<2>(),
                    1 => q.as_quantizer::<1>(),
                    w => return Err(format!("no spherical quantizer of {w} bits")),
                }
                .map_err(|e| e.to_string())?;
                (width, Inner::Spherical(q, layout))
            }
        };
        Ok(Self {
            inner,
            width,
            similarity,
            sphere,
            dim,
            pre_scale,
        })
    }

    pub fn dim(&self) -> usize {
        self.dim
    }

    /// The metric of [`Coder::between`] and [`Coder::distance`], which decides how the graph is pruned.
    pub fn metric(&self) -> Metric {
        match (&self.inner, self.similarity) {
            (Inner::Spherical(..), Metric::Cosine | Metric::InnerProduct) => {
                Metric::CosineNormalized
            }
            (Inner::Plain(_), Metric::InnerProduct) => Metric::CosineNormalized,
            _ => Metric::L2,
        }
    }

    pub fn code_bytes(&self) -> usize {
        match &self.inner {
            Inner::Plain(p) => p.code_bytes(),
            Inner::PerRow(p) => p.code_bytes() + self.sphere.map_or(0, |_| Sphere::BYTES),
            Inner::Spherical(q, _) => q.bytes(),
        }
    }

    pub fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        match (&self.inner, self.sphere) {
            (Inner::Plain(p), None) => p.encode(out, v),
            (Inner::Plain(p), Some(s)) => p.encode(out, &s.row(v)),
            (Inner::PerRow(p), None) => p.encode(out, v),
            (Inner::PerRow(p), Some(s)) => {
                let no_room = || err("no room for a code");
                let (code, number) = out
                    .split_last_chunk_mut::<{ Sphere::BYTES }>()
                    .ok_or_else(no_room)?;
                p.encode(code, v)?;
                let length = p.squared_length(code).ok_or_else(no_room)?;
                *number = s.number(length, p.scale).to_le_bytes();
                Ok(())
            }
            (Inner::Spherical(q, _), Some(s)) => q
                .compress(
                    &s.row(v),
                    iface::OpaqueMut::new(out),
                    ScopedAllocator::global(),
                )
                .map_err(err),
            (Inner::Spherical(q, _), None) => q
                .compress(v, iface::OpaqueMut::new(out), ScopedAllocator::global())
                .map_err(err),
        }
    }

    /// A vector to find the nearest rows of.
    pub fn query(&self, v: &[f32]) -> ANNResult<Query> {
        let Some(s) = self.sphere else {
            return self.row(v);
        };
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        match &self.inner {
            Inner::Plain(p) => {
                let mut v = s.query(v, 1.0);
                v.push(0.0);
                let mut code = vec![0; p.code_bytes()];
                p.encode(&mut code, &v)?;
                Ok(Query::Dot(code))
            }
            Inner::PerRow(p) => {
                let mut code = vec![0; p.code_bytes()];
                p.encode(&mut code, &s.query(v, s.longest))?;
                Ok(Query::Dot(code))
            }
            Inner::Spherical(..) => {
                let mut v = s.query(v, 1.0);
                v.push(0.0);
                self.spherical(&v)
            }
        }
    }

    /// A row that is on its way into the graph, to find the nearest other rows of.
    pub fn row(&self, v: &[f32]) -> ANNResult<Query> {
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        match (&self.inner, self.sphere) {
            (Inner::Plain(_) | Inner::PerRow(_), _) => {
                let mut code = vec![0; self.code_bytes()];
                self.encode(&mut code, v)?;
                Ok(Query::Code(code))
            }
            (Inner::Spherical(..), Some(s)) => self.spherical(&s.row(v)),
            (Inner::Spherical(..), None) => self.spherical(v),
        }
    }

    fn spherical(&self, v: &[f32]) -> ANNResult<Query> {
        Ok(match &self.inner {
            Inner::Plain(_) | Inner::PerRow(_) => {
                return Err(ANNError::message("not a spherical quantizer"));
            }
            Inner::Spherical(q, layout) => Query::Spherical(
                q.fused_query_computer(
                    v,
                    *layout,
                    false,
                    GlobalAllocator,
                    ScopedAllocator::global(),
                )
                .map_err(err)?,
            ),
        })
    }

    /// From a query to a code. A code that does not have the layout of one has no distance (codes are checked at load and written by
    /// [`Coder::encode`]).
    #[inline]
    pub fn distance(&self, query: &Query, code: &[u8]) -> Option<f32> {
        match (&self.inner, query) {
            (Inner::Plain(_) | Inner::PerRow(_), Query::Code(q)) => self.between(q, code),
            (Inner::Plain(p), Query::Dot(q)) => p.ranked(q, code),
            (Inner::PerRow(p), Query::Dot(q)) => {
                let (code, number) = split(code)?;
                Some((p.between(q, code)? + number * number.abs()) as f32)
            }
            (Inner::Spherical(..), Query::Spherical(q)) => {
                let d = q.evaluate_similarity(iface::Opaque::new(code)).ok()?;
                Some(self.sphere.map_or(d, |_| 1.0 + d))
            }
            _ => None,
        }
    }

    /// What [`Coder::distance`] gave a [`Coder::query`], as the distance the database reports: squared L2, `1 - cosine`, or `-(1 + dot) / 2`.
    /// A squared L2 beyond float32 is `f32::MAX`, as the database's own is. It keeps the order. `length` is the query's, which a dot product needs.
    pub fn in_database_scale(&self, length: f64, d: f32) -> f32 {
        let d = f64::from(d);
        let scaled = match &self.inner {
            Inner::Plain(_) => 1.0,
            Inner::PerRow(p) => p.scale * p.scale,
            Inner::Spherical(..) => f64::from(self.pre_scale).powi(2),
        };
        let out = match (self.sphere, self.similarity) {
            (Some(s), _) => {
                let dot = match &self.inner {
                    // d = scaled * (2 longest^2 - 2 longest / length * dot)
                    Inner::PerRow(_) => {
                        (2.0 * s.longest * s.longest - d / scaled) * length / (2.0 * s.longest)
                    }
                    // d = -dot / (length * longest)
                    Inner::Plain(_) => -d * length * s.longest,
                    // d = 1 - dot / (length * longest)
                    Inner::Spherical(..) => (1.0 - d) * length * s.longest,
                };
                -(1.0 + dot) / 2.0
            }
            // the squared distance of unit rows is twice 1 - cosine
            (None, Metric::Cosine) => match &self.inner {
                Inner::Plain(_) | Inner::PerRow(_) => d / scaled / 2.0,
                Inner::Spherical(..) => d,
            },
            (None, _) => (d / scaled).min(f64::from(f32::MAX)),
        };
        out as f32
    }

    /// From a code to a code.
    #[inline]
    pub fn between(&self, x: &[u8], y: &[u8]) -> Option<f32> {
        match (&self.inner, self.sphere) {
            (Inner::Plain(p), _) => p.between(x, y),
            (Inner::PerRow(p), None) => Some(p.between(x, y)? as f32),
            (Inner::PerRow(p), Some(_)) => {
                let ((x, a), (y, b)) = (split(x)?, split(y)?);
                Some((p.between(x, y)? + (a.max(0.0) - b.max(0.0)).powi(2)) as f32)
            }
            (Inner::Spherical(q, _), sphere) => {
                let d = q
                    .distance_computer_ref()
                    .evaluate(iface::Opaque::new(x), iface::Opaque::new(y))
                    .ok()?;
                // of unit rows, minus the dot product: what the library calls normalized cosine is one more
                Some(sphere.map_or(d, |_| 1.0 + d))
            }
        }
    }

    /// The quantizer, for a saved graph.
    pub fn save(&self) -> Result<Vec<u8>, String> {
        let mut out = Vec::new();
        if let Some(s) = self.sphere {
            out.extend_from_slice(&s.longest.to_le_bytes());
        }
        match &self.inner {
            Inner::Plain(_) => {}
            Inner::PerRow(p) => {
                out.extend_from_slice(&p.scale.to_le_bytes());
                p.center
                    .iter()
                    .for_each(|x| out.extend_from_slice(&x.to_le_bytes()));
            }
            Inner::Spherical(q, _) => {
                if self.similarity == Metric::L2 {
                    out.extend_from_slice(&self.pre_scale.to_le_bytes());
                }
                out.extend_from_slice(&q.serialize(GlobalAllocator).map_err(|e| e.to_string())?);
            }
        }
        Ok(out)
    }

    /// What [`Coder::save`] wrote, for a graph of the same kind, metric and dimension.
    pub fn load(kind: Kind, similarity: Metric, dim: usize, saved: &[u8]) -> Result<Self, String> {
        let bad = || "quantizer out of range".to_string();
        let (sphere, saved) = if similarity == Metric::InnerProduct {
            let (longest, saved) = saved.split_first_chunk::<8>().ok_or_else(bad)?;
            let longest = f64::from_le_bytes(*longest);
            if !(longest > 0.0 && longest.is_finite()) {
                return Err(bad());
            }
            (Some(Sphere { longest }), saved)
        } else {
            (None, saved)
        };
        let mut pre_scale = 1.0;
        let dot = sphere.is_some();
        let (width, inner) = match kind {
            Kind::Full | Kind::Half => {
                if !saved.is_empty() {
                    return Err(bad());
                }
                let half = kind == Kind::Half;
                let width = if half { 16 } else { 32 };
                (width, Inner::Plain(Plain::new(half, dim, dot)))
            }
            Kind::PerRow8 => {
                let Some((scale, center)) = saved.split_first_chunk::<8>() else {
                    return Err(bad());
                };
                if center.len() != 4 * dim {
                    return Err(bad());
                }
                let center = center.as_chunks::<4>().0;
                let center = center.iter().map(|b| f32::from_le_bytes(*b)).collect();
                let p = PerRow8::new(center, f64::from_le_bytes(*scale))?;
                (8, Inner::PerRow(p))
            }
            Kind::Spherical(width, layout) => {
                let saved = if similarity == Metric::L2 {
                    let (scale, rest) = saved.split_first_chunk::<4>().ok_or_else(bad)?;
                    pre_scale = f32::from_le_bytes(*scale);
                    if !(pre_scale > 0.0 && pre_scale.is_finite()) {
                        return Err(bad());
                    }
                    rest
                } else {
                    saved
                };
                let q = iface::try_deserialize::<GlobalAllocator, _>(saved, GlobalAllocator)
                    .map_err(|e| e.to_string())?;
                let metric = SupportedMetric::try_from(similarity).map_err(|e| e.to_string())?;
                let dim = dim + usize::from(sphere.is_some());
                if q.nbits() != width as usize || q.full_dim() != dim || q.metric() != metric {
                    return Err(bad());
                }
                (width, Inner::Spherical(q, layout))
            }
        };
        Ok(Self {
            inner,
            width,
            similarity,
            sphere,
            dim,
            pre_scale,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use diskann_wide::arch::Scalar;

    fn row(r: usize, dim: usize) -> Vec<f32> {
        let x = |d: usize| ((r * 7919 + d * 104_729) % 1009) as f32 / 500.0 - 1.0;
        (0..dim).map(x).collect()
    }

    fn code(p: &PerRow8, v: &[f32]) -> Vec<u8> {
        let mut c = vec![0; p.code_bytes()];
        p.encode(&mut c, v).unwrap();
        c
    }

    /// The squared distance of the rows that two codes stand for, dimension by dimension.
    fn of_the_decoded(x: &[u8], y: &[u8]) -> f64 {
        let decoded = |c: &[u8]| -> Vec<f64> {
            let (head, steps) = c.split_first_chunk().unwrap();
            let h = Head::read(head);
            let number = |x: &u8| f64::from(h.low) + f64::from(h.step) * f64::from(*x);
            steps.iter().map(number).collect()
        };
        let (x, y) = (decoded(x), decoded(y));
        x.iter().zip(&y).map(|(x, y)| (x - y).powi(2)).sum()
    }

    #[test]
    fn a_distance_is_the_one_of_the_decoded_rows_on_every_cpu() {
        for dim in [1, 7, 31, 32, 33, 256, 257, 384, 768, 1536, 3072] {
            let p = PerRow8::new(vec![0.0; dim], 1.0).unwrap();
            let codes: Vec<_> = (0..20).map(|r| code(&p, &row(r, dim))).collect();
            for x in &codes {
                for y in &codes {
                    let d = p.between(x, y).unwrap();
                    let plain = between(dim, x, y, |x, y| Scalar::new().run2(Product, x, y));
                    assert_eq!(Some(d), plain, "{dim}");
                    let decoded = of_the_decoded(x, y);
                    assert!(
                        (d - decoded).abs() <= 1e-6 * decoded + 1e-9,
                        "{dim}: {d} {decoded}"
                    );
                }
            }
        }
    }

    /// The coded distance from a query is 2 * longest² - 2 * (query with the length of the longest row)·row, for rows that are longer as well.
    #[test]
    fn the_order_of_a_dot_query_is_the_one_of_the_dot_products() {
        for dim in [1, 7, 32, 257, 768, 3072] {
            // far from zero and of very different lengths
            let rows: Vec<Vec<f32>> = (0..40)
                .map(|r| {
                    let length = (r % 8 + 1) as f32;
                    row(r, dim).iter().map(|x| (x + 0.5) * length).collect()
                })
                .collect();
            let of = |rows: &[Vec<f32>], width: u32| {
                let sample = rows.concat();
                let sample = rowmajor::Ref::try_from_data(&sample, rows.len(), dim).unwrap();
                Coder::train(kind(width).unwrap(), Metric::InnerProduct, sample).unwrap()
            };
            // with all rows in the sample, and with the short ones only
            for (width, coder) in [
                (32, of(&rows, 32)),
                (32, of(&rows[..3], 32)),
                (16, of(&rows[..3], 16)),
                (8, of(&rows, 8)),
                (8, of(&rows[..3], 8)),
                (4, of(&rows, 4)),
            ] {
                let longest = coder.sphere.unwrap().longest;
                let scale = match &coder.inner {
                    Inner::PerRow(p) => p.scale,
                    Inner::Plain(_) | Inner::Spherical(..) => 1.0 / longest,
                };
                let query = row(77, dim);
                let asked = coder.query(&query).unwrap();
                for v in &rows {
                    let mut code = vec![0; coder.code_bytes()];
                    coder.encode(&mut code, v).unwrap();
                    let d = f64::from(coder.distance(&asked, &code).unwrap());
                    let pairs = query.iter().zip(v);
                    let dot: f64 = pairs.map(|(x, y)| f64::from(*x) * f64::from(*y)).sum();
                    let cos = dot / squared_length(&query).sqrt() / longest;
                    // the spherical one is half of it
                    let exact = match width {
                        8 => 2.0 * (longest * scale).powi(2) * (1.0 - cos),
                        32 | 16 => -cos,
                        _ => 1.0 - cos,
                    };
                    // the turned codes hold the number behind the row too, so a short row is no more exact there
                    let near = match width {
                        8 => 0.02 * squared_length(v).sqrt() * longest * scale.powi(2),
                        // rows up to eight times as long as the sample's
                        32 => 1e-4,
                        16 => 1e-2,
                        _ => 1.0 / (dim as f64).sqrt(),
                    };
                    assert!(
                        (d - exact).abs() <= near,
                        "{dim} {width}: {d} {exact} {near}"
                    );
                }
            }
        }
    }

    #[test]
    fn rows_far_longer_than_the_sample_keep_their_order() {
        let sample: Vec<f32> = (0..10).flat_map(|r| row(r, 32)).collect();
        let sample = rowmajor::Ref::try_from_data(&sample, 10, 32).unwrap();
        let coder = Coder::train(Kind::PerRow8, Metric::InnerProduct, sample).unwrap();
        let query = row(77, 32);
        let asked = coder.query(&query).unwrap();
        for power in [10, 20, 30, 40] {
            let long = 2f32.powi(power);
            // toward the query, and away from it
            let d = [1.0, 0.1, -0.1, -1.0].map(|x| {
                let v: Vec<f32> = query.iter().map(|q| q * x * long).collect();
                let mut code = vec![0; coder.code_bytes()];
                coder.encode(&mut code, &v).unwrap();
                coder.distance(&asked, &code).unwrap()
            });
            assert!(d.is_sorted_by(|a, b| a < b), "2^{power}: {d:?}");
        }
    }

    #[test]
    fn a_dot_product_of_any_size_has_a_distance() {
        for width in [32, 16, 8, 4, 1] {
            for x in [1e-30f32, 1e18, 3e38] {
                let sample: Vec<f32> = (0..32).map(|d| if d % 5 == 0 { x } else { 0.0 }).collect();
                let sample = rowmajor::Ref::try_from_data(&sample, 4, 8).unwrap();
                let coder =
                    Coder::train(kind(width).unwrap(), Metric::InnerProduct, sample).unwrap();
                for v in [[x; 8], [-x; 8], [0.0; 8]] {
                    let mut code = vec![0; coder.code_bytes()];
                    coder.encode(&mut code, &v).unwrap();
                    for w in [[x; 8], [f32::MIN; 8], [0.0; 8]] {
                        let d = coder.distance(&coder.query(&w).unwrap(), &code).unwrap();
                        assert!(d.is_finite(), "{width} bits, {x}: {d}");
                    }
                    let d = coder.between(&code, &code).unwrap();
                    assert!(d.is_finite(), "{width} bits, {x}: {d}");
                }
            }
        }
    }

    fn trained(rows: &[f32], dim: usize, width: u32, similarity: Metric) -> Coder {
        let sample = rowmajor::Ref::try_from_data(rows, rows.len() / dim, dim).unwrap();
        Coder::train(kind(width).unwrap(), similarity, sample).unwrap()
    }

    fn coded(coder: &Coder, v: &[f32]) -> Vec<u8> {
        let mut c = vec![0; coder.code_bytes()];
        coder.encode(&mut c, v).unwrap();
        c
    }

    #[test]
    fn a_32_or_16_bit_code_is_the_row_itself_and_its_distance_the_squared_l2() {
        // with and without a remainder of any SIMD width
        for dim in [1, 7, 15, 31, 32, 33, 257, 768, 1536, 3072] {
            // far from zero: nothing is taken off a row
            let rows: Vec<Vec<f32>> = (0..6)
                .map(|r| row(r, dim).iter().map(|x| x + 3.0).collect())
                .collect();
            for width in [32, 16] {
                let coder = trained(&rows.concat(), dim, width, Metric::L2);
                assert_eq!(coder.code_bytes(), dim * width as usize / 8);
                assert!(coder.save().unwrap().is_empty());
                let stored = |v: &[f32]| -> Vec<u8> {
                    match width {
                        32 => v.iter().flat_map(|x| x.to_le_bytes()).collect(),
                        _ => v
                            .iter()
                            .flat_map(|x| Half::from_f32(*x).to_le_bytes())
                            .collect(),
                    }
                };
                let decoded = |v: &[f32]| -> Vec<f64> {
                    v.iter()
                        .map(|x| match width {
                            32 => f64::from(*x),
                            _ => f64::from(Half::from_f32(*x).to_f32()),
                        })
                        .collect()
                };
                for x in &rows {
                    assert_eq!(coded(&coder, x), stored(x), "{dim} {width}");
                    for y in &rows {
                        let pairs = decoded(x).into_iter().zip(decoded(y));
                        let exact: f64 = pairs.map(|(a, b)| (a - b).powi(2)).sum();
                        let (a, b) = (coded(&coder, x), coded(&coder, y));
                        let d = f64::from(coder.between(&a, &b).unwrap());
                        let q = coder.query(x).unwrap();
                        assert_eq!(coder.distance(&q, &b), coder.between(&a, &b));
                        assert!(
                            (d - exact).abs() <= 1e-5 * exact,
                            "{dim} {width}: {d} {exact}"
                        );
                        assert_eq!(coder.in_database_scale(1.0, d as f32), d as f32);
                    }
                }
                // no code of another length has a distance
                assert!(coder.between(&[0; 3], &coded(&coder, &rows[0])).is_none());
            }
        }
    }

    /// Rows whose dot products differ, and what the database is told about them.
    fn reported(coder: &Coder, query: &[f32], rows: [&[f32]; 2]) -> [f32; 2] {
        let asked = coder.query(query).unwrap();
        let length = squared_length(query).sqrt();
        rows.map(|v| {
            let d = coder.distance(&asked, &coded(coder, v)).unwrap();
            coder.in_database_scale(length, d)
        })
    }

    #[test]
    fn small_dot_products_are_no_ties() {
        let coder = trained(&[1.0, 0.0, 0.0, 1.0], 2, 32, Metric::InnerProduct);
        let d = reported(&coder, &[1e9, 0.0], [&[1e-8, 1.0], &[2e-8, 1.0]]);
        for (d, exact) in d.into_iter().zip([-5.5f32, -10.5]) {
            assert!((d - exact).abs() < 1e-4, "{d} {exact}");
        }
    }

    #[test]
    fn a_dot_product_row_far_longer_than_the_sample_is_not_clipped_at_16_bits() {
        let coder = trained(&[1e-6, 0.0, 0.0, 1e-6], 2, 16, Metric::InnerProduct);
        // two numbers, the one of the sphere, and the factor
        assert_eq!(coder.code_bytes(), 4 + 3 * 2);
        let d = reported(&coder, &[1.0, 0.0], [&[1.0, 0.0], &[2.0, 0.0]]);
        for (d, exact) in d.into_iter().zip([-1.0f32, -1.5]) {
            assert!((d - exact).abs() < 1e-3, "{d} {exact}");
        }
        // between rows the factors of both count: dot / longest^2 = 2e12
        let (a, b) = (coded(&coder, &[1.0, 0.0]), coded(&coder, &[2.0, 0.0]));
        let between = coder.between(&a, &b).unwrap();
        assert!((between / -2e12 - 1.0).abs() < 1e-3, "{between}");
    }

    #[test]
    fn a_squared_l2_past_float32_is_its_largest_as_in_the_database() {
        for width in [32, 8] {
            let coder = trained(&[0.0, 1.0, 2.0, 3.0], 1, width, Metric::L2);
            let d = reported(&coder, &[0.0], [&[2e19], &[1.0]]);
            assert!(d[0] <= f32::MAX && d[0] > d[1], "{width}: {d:?}");
            if width == 32 {
                assert_eq!(d[0], f32::MAX);
            }
        }
    }

    #[test]
    fn numbers_past_float16_are_kept_as_its_largest() {
        let v = [
            3e38, -3e38, 65504.0, 65520.0, -1e9, 1e-45, 1.0, 0.0, 70000.0,
        ];
        let coder = trained(&v, v.len(), 16, Metric::L2);
        let code = coded(&coder, &v);
        let back: Vec<f32> = code
            .as_chunks::<2>()
            .0
            .iter()
            .map(|b| Half::from_le_bytes(*b).to_f32())
            .collect();
        let m = 65504.0;
        assert_eq!(back, [m, -m, m, m, -m, 0.0, 1.0, 0.0, m]);
        assert_eq!(coder.between(&code, &code), Some(0.0));
    }

    #[test]
    fn a_row_is_closer_to_itself_than_to_one_that_is_almost_the_same() {
        let dim = 3072;
        let p = PerRow8::new(vec![0.0; dim], 1.0).unwrap();
        let v = |second: f32| {
            let mut v = vec![0.0; dim];
            (v[0], v[1]) = (-1.0, second / 255.0);
            code(&p, &v)
        };
        let (x, y) = (v(-1.0), v(-5.0));
        assert!(p.between(&x, &x).unwrap() < 1e-9);
        assert!(p.between(&x, &y).unwrap() > 1e-4);
    }

    #[test]
    fn the_largest_sums_fit() {
        let dim = 65_536;
        let p = PerRow8::new(vec![0.0; dim], 1.0).unwrap();
        // all but one of the numbers have the largest code
        let mut v = vec![0.0; dim];
        v[0] = -1.0;
        let x = code(&p, &v);
        assert_eq!(p.between(&x, &x), Some(0.0));
        v[1] = -1.0;
        let d = p.between(&x, &code(&p, &v)).unwrap();
        assert!((d - 1.0).abs() < 1e-3, "{d}");
    }

    #[test]
    fn rows_of_any_size_have_an_order() {
        for x in [1e-44f32, 1e-30, 1.0, 1e18, 1e20, 1e38] {
            for dim in [2, 1024] {
                let v = |n: f32| -> Vec<f32> {
                    (0..dim).map(|d| if d == 1 { n * x } else { 0.0 }).collect()
                };
                let sample: Vec<f32> = [0.0, 1.0, 2.0, 3.0].iter().flat_map(|n| v(*n)).collect();
                let p =
                    PerRow8::of(rowmajor::Ref::try_from_data(&sample, 4, dim).unwrap()).unwrap();
                let c = [0.0, 1.0, 2.0, 3.0].map(|n| code(&p, &v(n)));
                let d = [0, 1, 2, 3].map(|i| p.between(&c[3], &c[i]).unwrap());
                assert!(
                    d[0] > d[1] && d[1] > d[2] && d[2] > d[3],
                    "{x} {dim}: {d:?}"
                );
            }
        }
    }

    #[test]
    fn a_row_far_out_has_a_distance_and_does_not_move_the_center() {
        let mut sample: Vec<f32> = (0..100).flat_map(|r| row(r, 8)).collect();
        sample[..8].fill(3e38);
        let p = PerRow8::of(rowmajor::Ref::try_from_data(&sample, 100, 8).unwrap()).unwrap();
        assert!(p.center.iter().all(|x| x.abs() < 1.0), "{:?}", p.center);
        let (far, near, other) = (
            code(&p, &sample[..8]),
            code(&p, &row(1, 8)),
            code(&p, &row(2, 8)),
        );
        assert!(p.between(&far, &near).unwrap() > p.between(&near, &other).unwrap());
        // the center itself, and with it every row equal to it
        let center = code(&p, &p.center);
        assert_eq!(p.between(&center, &center), Some(0.0));
        assert!(p.between(&center, &near).unwrap() > 0.0);
    }

    #[test]
    fn a_saved_quantizer_out_of_range_is_refused() {
        let good = Coder::train(
            Kind::PerRow8,
            Metric::L2,
            rowmajor::Ref::try_from_data(&row(1, 4), 1, 4).unwrap(),
        )
        .unwrap()
        .save()
        .unwrap();
        assert!(Coder::load(Kind::PerRow8, Metric::L2, 4, &good).is_ok());
        assert!(Coder::load(Kind::PerRow8, Metric::L2, 5, &good).is_err());
        assert!(Coder::load(Kind::PerRow8, Metric::L2, 4, &good[..good.len() - 1]).is_err());
        for (at, b) in [
            (0, 0.0f64.to_le_bytes()),
            (0, f64::NAN.to_le_bytes()),
            (8, [0xff; 8]),
        ] {
            let mut bad = good.clone();
            bad[at..at + 8].copy_from_slice(&b);
            assert!(Coder::load(Kind::PerRow8, Metric::L2, 4, &bad).is_err());
        }
    }
}
