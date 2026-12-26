//! The codes the graph keeps in memory, one [`Coder`] per graph, and the distances on them.
//!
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
use diskann_vector::distance::{self, Metric};
use diskann_vector::{MathematicalValue, PreprocessedDistanceFunction};
use diskann_wide::{Architecture, arch::Target2};
use rand::SeedableRng;
use std::num::NonZeroUsize;

/// Seed of the spherical quantizer's random signs: the same rows give the same codes.
const SEED: u64 = 0x4172_6361_6465;

/// Which quantizer, and for the spherical one its width and what the query is turned into.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    PerRow8,
    Spherical(u32, iface::QueryLayout),
}

/// The quantizer of each width a graph can be built with, chosen by measurement on 768d and 1536d text embeddings (README.md):
/// minmax at 8 bits, spherical below. A 1-bit code is compared with a query of 4 bits, which costs no recall after reranking.
pub fn kind(width: u32) -> Option<Kind> {
    use iface::QueryLayout::{FourBitTransposed, FullPrecision};
    match width {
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

    #[inline]
    fn between(&self, x: &[u8], y: &[u8]) -> Option<f32> {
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
) -> Option<f32> {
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
    Some((squares + sums + low * low * dim as f64).max(0.0) as f32)
}

enum Inner {
    PerRow(PerRow8),
    Spherical(Poly<dyn iface::Quantizer>, iface::QueryLayout),
}

/// A search's (or an insert's) vector, ready to be compared with codes.
pub enum Query {
    /// coded like a row: the library has no fast distance from floats to 8-bit codes
    PerRow(Vec<u8>),
    Spherical(iface::QueryComputer),
}

pub struct Coder {
    inner: Inner,
    pub width: u32,
    pub cosine: bool,
    dim: usize,
}

fn err<E: std::fmt::Display>(e: E) -> ANNError {
    ANNError::message(e.to_string())
}

impl Coder {
    /// The quantizer of `kind` for the rows of `sample` (prepared: unit length for cosine), the first of the graph.
    pub fn train(kind: Kind, cosine: bool, sample: rowmajor::Ref<'_, f32>) -> Result<Self, String> {
        let dim = sample.ncols();
        let (width, inner) = match kind {
            Kind::PerRow8 => (8, Inner::PerRow(PerRow8::of(sample)?)),
            Kind::Spherical(width, layout) => {
                let metric = if cosine {
                    SupportedMetric::Cosine
                } else {
                    SupportedMetric::SquaredL2
                };
                let q = SphericalQuantizer::train(
                    sample,
                    // Hadamard rotations over the head and the tail: any dimension, and the code keeps it
                    TransformKind::DoubleHadamard {
                        target_dim: TargetDim::Same,
                    },
                    metric,
                    PreScale::ReciprocalMeanNorm,
                    &mut rand::rngs::StdRng::seed_from_u64(SEED),
                    GlobalAllocator,
                )
                .map_err(|e| e.to_string())?;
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
            cosine,
            dim,
        })
    }

    pub fn dim(&self) -> usize {
        self.dim
    }

    /// The metric of [`Coder::between`] and [`Coder::distance`], which decides how the graph is pruned.
    pub fn metric(&self) -> Metric {
        match &self.inner {
            Inner::Spherical(..) if self.cosine => Metric::CosineNormalized,
            _ => Metric::L2,
        }
    }

    pub fn code_bytes(&self) -> usize {
        match &self.inner {
            Inner::PerRow(p) => p.code_bytes(),
            Inner::Spherical(q, _) => q.bytes(),
        }
    }

    pub fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        match &self.inner {
            Inner::PerRow(p) => p.encode(out, v),
            Inner::Spherical(q, _) => q
                .compress(v, iface::OpaqueMut::new(out), ScopedAllocator::global())
                .map_err(err),
        }
    }

    pub fn query(&self, v: &[f32]) -> ANNResult<Query> {
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        Ok(match &self.inner {
            Inner::PerRow(p) => {
                let mut code = vec![0; p.code_bytes()];
                p.encode(&mut code, v)?;
                Query::PerRow(code)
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
            (Inner::PerRow(p), Query::PerRow(q)) => p.between(q, code),
            (Inner::Spherical(..), Query::Spherical(q)) => {
                q.evaluate_similarity(iface::Opaque::new(code)).ok()
            }
            _ => None,
        }
    }

    /// From a code to a code.
    #[inline]
    pub fn between(&self, x: &[u8], y: &[u8]) -> Option<f32> {
        match &self.inner {
            Inner::PerRow(p) => p.between(x, y),
            Inner::Spherical(q, _) => q
                .distance_computer_ref()
                .evaluate(iface::Opaque::new(x), iface::Opaque::new(y))
                .ok(),
        }
    }

    /// The quantizer, for a saved graph.
    pub fn save(&self) -> Result<Vec<u8>, String> {
        match &self.inner {
            Inner::PerRow(p) => {
                let mut out = p.scale.to_le_bytes().to_vec();
                p.center
                    .iter()
                    .for_each(|x| out.extend_from_slice(&x.to_le_bytes()));
                Ok(out)
            }
            Inner::Spherical(q, _) => Ok(q
                .serialize(GlobalAllocator)
                .map_err(|e| e.to_string())?
                .to_vec()),
        }
    }

    /// What [`Coder::save`] wrote, for a graph of the same kind, metric and dimension.
    pub fn load(kind: Kind, cosine: bool, dim: usize, saved: &[u8]) -> Result<Self, String> {
        let bad = || "quantizer out of range".to_string();
        let (width, inner) = match kind {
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
                let q = iface::try_deserialize::<GlobalAllocator, _>(saved, GlobalAllocator)
                    .map_err(|e| e.to_string())?;
                let metric = if cosine {
                    SupportedMetric::Cosine
                } else {
                    SupportedMetric::SquaredL2
                };
                if q.nbits() != width as usize || q.full_dim() != dim || q.metric() != metric {
                    return Err(bad());
                }
                (width, Inner::Spherical(q, layout))
            }
        };
        Ok(Self {
            inner,
            width,
            cosine,
            dim,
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
                        (f64::from(d) - decoded).abs() <= 1e-6 * decoded + 1e-9,
                        "{dim}: {d} {decoded}"
                    );
                }
            }
        }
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
            false,
            rowmajor::Ref::try_from_data(&row(1, 4), 1, 4).unwrap(),
        )
        .unwrap()
        .save()
        .unwrap();
        assert!(Coder::load(Kind::PerRow8, false, 4, &good).is_ok());
        assert!(Coder::load(Kind::PerRow8, false, 5, &good).is_err());
        assert!(Coder::load(Kind::PerRow8, false, 4, &good[..good.len() - 1]).is_err());
        for (at, b) in [
            (0, 0.0f64.to_le_bytes()),
            (0, f64::NAN.to_le_bytes()),
            (8, [0xff; 8]),
        ] {
            let mut bad = good.clone();
            bad[at..at + 8].copy_from_slice(&b);
            assert!(Coder::load(Kind::PerRow8, false, 4, &bad).is_err());
        }
    }
}
