//! The codes the graph keeps in memory, one [`Coder`] per graph, and the distances on them.
//!
//! Every quantizer here is `diskann-quantization`'s: scalar (minmax with one scale, one correction per vector) and spherical (the crate's RaBitQ
//! variant). This module picks one per width, and holds no arithmetic of its own.

use diskann::{ANNError, ANNResult};
use diskann_quantization::algorithms::transforms::{TargetDim, TransformKind};
use diskann_quantization::alloc::{GlobalAllocator, Poly, ScopedAllocator};
use diskann_quantization::scalar::{
    CompensatedCosineNormalized, CompensatedSquaredL2, CompensatedVector, CompensatedVectorRef,
    MutCompensatedVectorRef, ScalarQuantizer, train::ScalarQuantizationParameters,
};
use diskann_quantization::spherical::{PreScale, SphericalQuantizer, SupportedMetric, iface};
use diskann_quantization::{AsFunctor, CompressInto, distances, num::Positive};
use diskann_utils::views::rowmajor::{self, Matrix};
use diskann_utils::{Reborrow, ReborrowMut};
use diskann_vector::{DistanceFunction, PreprocessedDistanceFunction};
use rand::SeedableRng;

/// Seed of the spherical quantizer's random signs: the same rows give the same codes.
const SEED: u64 = 0x4172_6361_6465;

/// Which quantizer, and for the spherical one its width and what the query is turned into.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Scalar8,
    Spherical(u32, iface::QueryLayout),
}

/// The quantizer of each width a graph can be built with, chosen by measurement on 768d and 1536d text embeddings (README.md):
/// scalar at 8 bits, spherical below. A 1-bit code is compared with a query of 4 bits, which costs no recall after reranking.
pub fn kind(width: u32) -> Option<Kind> {
    use iface::QueryLayout::{FourBitTransposed, FullPrecision};
    match width {
        8 => Some(Kind::Scalar8),
        4 => Some(Kind::Spherical(4, FullPrecision)),
        2 => Some(Kind::Spherical(2, FullPrecision)),
        1 => Some(Kind::Spherical(1, FourBitTransposed)),
        _ => None,
    }
}

pub struct Scalar8 {
    quantizer: ScalarQuantizer,
    cosine: bool,
    l2: CompensatedSquaredL2,
    cos: CompensatedCosineNormalized,
}

impl Scalar8 {
    fn new(quantizer: ScalarQuantizer, cosine: bool) -> Self {
        let l2: CompensatedSquaredL2 = quantizer.as_functor();
        let cos: CompensatedCosineNormalized = quantizer.as_functor();
        Self {
            quantizer,
            cosine,
            l2,
            cos,
        }
    }

    fn code_bytes(&self) -> usize {
        CompensatedVector::<8>::canonical_bytes(self.quantizer.dim())
    }

    fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        let code = MutCompensatedVectorRef::<8>::from_canonical_back_mut(out, self.quantizer.dim())
            .map_err(err)?;
        self.quantizer.compress_into(v, code).map_err(err)?;
        Ok(())
    }

    fn query(&self, v: &[f32]) -> ANNResult<CompensatedVector<8>> {
        let mut q = CompensatedVector::<8>::new_boxed(self.quantizer.dim());
        self.quantizer
            .compress_into(v, q.reborrow_mut())
            .map_err(err)?;
        Ok(q)
    }

    #[inline]
    fn code<'a>(&self, c: &'a [u8]) -> Option<CompensatedVectorRef<'a, 8>> {
        CompensatedVectorRef::<8>::from_canonical_back(c, self.quantizer.dim()).ok()
    }

    #[inline]
    fn between(
        &self,
        x: CompensatedVectorRef<'_, 8>,
        y: CompensatedVectorRef<'_, 8>,
    ) -> Option<f32> {
        let d: distances::Result<f32> = if self.cosine {
            self.cos.evaluate_similarity(x, y)
        } else {
            self.l2.evaluate_similarity(x, y)
        };
        d.ok()
    }
}

enum Inner {
    Scalar(Scalar8),
    Spherical(Poly<dyn iface::Quantizer>, iface::QueryLayout),
}

/// A search's (or an insert's) vector, ready to be compared with codes.
pub enum Query {
    Scalar(CompensatedVector<8>),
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
    /// Trains the quantizer of `width` on the rows of `sample` (prepared: unit length for cosine).
    pub fn train(kind: Kind, cosine: bool, sample: rowmajor::Ref<'_, f32>) -> Result<Self, String> {
        let dim = sample.ncols();
        let (width, inner) = match kind {
            Kind::Scalar8 => {
                let std = Positive::<f64>::new(3.0).map_err(|e| e.to_string())?;
                let q = ScalarQuantizationParameters::new(std).train(sample);
                (8, Inner::Scalar(Scalar8::new(q, cosine)))
            }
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

    pub fn code_bytes(&self) -> usize {
        match &self.inner {
            Inner::Scalar(s) => s.code_bytes(),
            Inner::Spherical(q, _) => q.bytes(),
        }
    }

    pub fn encode(&self, out: &mut [u8], v: &[f32]) -> ANNResult<()> {
        if v.len() != self.dim {
            return Err(ANNError::message("wrong dimension"));
        }
        match &self.inner {
            Inner::Scalar(s) => s.encode(out, v),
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
            Inner::Scalar(s) => Query::Scalar(s.query(v)?),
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
            (Inner::Scalar(s), Query::Scalar(q)) => s.between(q.reborrow(), s.code(code)?),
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
            Inner::Scalar(s) => s.between(s.code(x)?, s.code(y)?),
            Inner::Spherical(q, _) => q
                .distance_computer_ref()
                .evaluate(iface::Opaque::new(x), iface::Opaque::new(y))
                .ok(),
        }
    }

    /// The trained quantizer, for a saved graph.
    pub fn save(&self) -> Result<Vec<u8>, String> {
        match &self.inner {
            Inner::Scalar(s) => {
                let q = &s.quantizer;
                let mean_norm = q.mean_norm();
                let mut out = q.scale().to_le_bytes().to_vec();
                out.push(u8::from(mean_norm.is_some()));
                out.extend_from_slice(&mean_norm.unwrap_or(0.0).to_le_bytes());
                q.shift()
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
            Kind::Scalar8 => {
                if saved.len() != 9 + 4 * dim || saved[4] > 1 {
                    return Err(bad());
                }
                let f = |b: &[u8]| f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
                let (scale, mean_norm) = (f(saved), f(&saved[5..]));
                let shift: Vec<f32> = saved[9..].as_chunks::<4>().0.iter().map(|b| f(b)).collect();
                if !(scale > 0.0 && scale.is_finite() && mean_norm.is_finite())
                    || shift.iter().any(|x| !x.is_finite())
                {
                    return Err(bad());
                }
                let q = ScalarQuantizer::new(scale, shift, (saved[4] == 1).then_some(mean_norm));
                (8, Inner::Scalar(Scalar8::new(q, cosine)))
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
