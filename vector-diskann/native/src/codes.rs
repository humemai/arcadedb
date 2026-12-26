//! The codes the graph keeps in memory, one [`Coder`] per graph, and the distances on them.
//!
//! Every quantizer here is `diskann-quantization`'s: minmax (each row with a range of its own) at 8 bits, and spherical (the crate's RaBitQ
//! variant) below. This module picks one per width. The spherical ones are trained on the first rows.

use diskann::{ANNError, ANNResult};
use diskann_quantization::algorithms::transforms::{
    NullTransform, TargetDim, Transform, TransformKind,
};
use diskann_quantization::alloc::{GlobalAllocator, Poly, ScopedAllocator};
use diskann_quantization::bits::{BitSlice, Unsigned};
use diskann_quantization::minmax::{Data, DataMutRef, DataRef, MinMaxQuantizer};
use diskann_quantization::spherical::{PreScale, SphericalQuantizer, SupportedMetric, iface};
use diskann_quantization::{CompressInto, distances, num::Positive};
use diskann_utils::views::rowmajor::{self, Matrix};
use diskann_vector::PreprocessedDistanceFunction;
use diskann_vector::distance::Metric;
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
/// The largest number, up or down, that is coded: a distance multiplies two of them, once for each dimension, in `f32`.
const LARGEST: f64 = 1e15;

/// 8 bits per dimension, each row with a range of its own: a row far from the first ones is coded as well as they are, so the codes stay
/// good while the data moves, and nothing is ever trained again.
///
/// The code is of the row minus `center`, a point in the middle of the first rows, times `scale`, which makes the usual distance from it 1. The
/// distances are sums of `f32` products, which keep little of the difference between rows that are far from zero and close to each other, and
/// the library tells no numbers apart that are within 1e-8. Both are chosen once, when the graph is made. A row more than [`LARGEST`] times as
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
        Data::<8>::canonical_bytes(self.center.len())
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
        let code =
            DataMutRef::<8>::from_canonical_front_mut(out, self.center.len()).map_err(err)?;
        self.quantizer
            .compress_into(v.as_slice(), code)
            .map_err(err)?;
        Ok(())
    }

    #[inline]
    fn between(&self, x: &[u8], y: &[u8]) -> Option<f32> {
        // the instructions of the CPU this runs on
        between(self.center.len(), x, y, |x, y| {
            diskann_wide::arch::dispatch2(distances::InnerProduct, x, y)
        })
    }
}

type Bits<'a> = BitSlice<'a, 8, Unsigned>;

/// The library's `MinMaxL2Squared`, but for one thing: that uses the instructions of the CPU that the program is compiled for, which is any
/// x86-64, and here the caller says how the product of the two codes is made.
#[inline]
fn between(
    dim: usize,
    x: &[u8],
    y: &[u8],
    product: impl FnOnce(Bits<'_>, Bits<'_>) -> distances::MathematicalResult<u32>,
) -> Option<f32> {
    let x = DataRef::<8>::from_canonical_front(x, dim).ok()?;
    let y = DataRef::<8>::from_canonical_front(y, dim).ok()?;
    let product = product(x.vector(), y.vector()).ok()?.into_inner() as f32;
    let (x, y) = (x.meta(), y.meta());
    let product = (x.a * y.a) * product + x.n * y.b + y.n * x.b + (x.b * y.b) * dim as f32;
    Some(-2.0 * product + x.norm_squared + y.norm_squared)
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
    use diskann_quantization::minmax::MinMaxL2Squared;
    use diskann_vector::PureDistanceFunction;
    use diskann_wide::{Architecture, arch::Scalar};

    fn row(r: usize, dim: usize) -> Vec<f32> {
        let x = |d: usize| ((r * 7919 + d * 104_729) % 1009) as f32 / 500.0 - 1.0;
        (0..dim).map(x).collect()
    }

    fn code(p: &PerRow8, v: &[f32]) -> Vec<u8> {
        let mut c = vec![0; p.code_bytes()];
        p.encode(&mut c, v).unwrap();
        c
    }

    #[test]
    fn a_distance_is_the_one_of_the_library_on_every_cpu() {
        for dim in [1, 7, 31, 32, 33, 384, 768, 1536] {
            let p = PerRow8::new(vec![0.0; dim], 1.0).unwrap();
            let codes: Vec<_> = (0..20).map(|r| code(&p, &row(r, dim))).collect();
            for x in &codes {
                for y in &codes {
                    let of = |c| DataRef::<8>::from_canonical_front(c, dim).unwrap();
                    let library: distances::Result<f32> = MinMaxL2Squared::evaluate(of(x), of(y));
                    let plain = between(dim, x, y, |x, y| {
                        Scalar::new().run2(distances::InnerProduct, x, y)
                    });
                    assert_eq!(p.between(x, y), library.ok(), "{dim}");
                    assert_eq!(p.between(x, y), plain, "{dim}");
                }
            }
        }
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
