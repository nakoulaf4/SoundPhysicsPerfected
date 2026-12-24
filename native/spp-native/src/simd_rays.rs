//! Stable-Rust SIMD ray batching using `wide` (`f32x4` / `f32x8`) + runtime CPU feature detection
//! (AVX2+FMA on x86_64, 4-wide SSE2/NEON fallback, scalar fallback).

use crate::dda::{trace_first_hit, trace_permeation_ray, PermeationResult};
use crate::protocol::{SIMD_RUST_4WIDE, SIMD_RUST_SCALAR};
use crate::voxel::MaterialLut;
use crate::world::ToroidalGrid;
use wide::{f32x4, f32x8};

/// Detects the highest supported SIMD tier at runtime.
pub fn detect_simd_tier() -> u32 {
    #[cfg(target_arch = "x86_64")]
    {
        if std::arch::is_x86_feature_detected!("avx2") && std::arch::is_x86_feature_detected!("fma")
        {
            return crate::protocol::SIMD_RUST_AVX2;
        }
        return SIMD_RUST_4WIDE; // SSE2 is baseline on x86_64
    }
    #[cfg(target_arch = "aarch64")]
    {
        return SIMD_RUST_4WIDE; // NEON is baseline on aarch64
    }
    #[allow(unreachable_code)]
    SIMD_RUST_SCALAR
}

/// 8-lane SoA permeation packet: vectorizes ray vector setup, distances, normalization, and final
/// broadband/HF exponential attenuation in `f32x8` while tracing hierarchical DDA per active lane.
#[allow(clippy::too_many_arguments)]
pub fn trace_permeation_batch8(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    tx: [f32; 8],
    ty: [f32; 8],
    tz: [f32; 8],
    active_mask: u8,
    max_absorption: f32,
    perm_base: f32,
) -> ([f32; 8], [f32; 8], [f32; 8]) {
    let v_ox = f32x8::splat(ox);
    let v_oy = f32x8::splat(oy);
    let v_oz = f32x8::splat(oz);
    let v_dx = f32x8::from(tx) - v_ox;
    let v_dy = f32x8::from(ty) - v_oy;
    let v_dz = f32x8::from(tz) - v_oz;

    let dist_sq = v_dx * v_dx + v_dy * v_dy + v_dz * v_dz;
    let dist = dist_sq.sqrt();
    let safe_dist = dist.max(f32x8::splat(1.0e-6));
    let inv_dist = f32x8::splat(1.0) / safe_dist;

    let ndx = (v_dx * inv_dist).to_array();
    let ndy = (v_dy * inv_dist).to_array();
    let ndz = (v_dz * inv_dist).to_array();
    let dists = dist.to_array();

    let mut acc_bb = [0.0f32; 8];
    let mut acc_hf = [0.0f32; 8];

    for lane in 0..8 {
        if (active_mask & (1u8 << lane)) == 0 || dists[lane] <= 1.0e-5 {
            continue;
        }
        let res: PermeationResult = trace_permeation_ray(
            grid,
            lut,
            ox,
            oy,
            oz,
            ndx[lane],
            ndy[lane],
            ndz[lane],
            dists[lane],
            max_absorption,
        );
        acc_bb[lane] = res.absorption_broadband;
        acc_hf[lane] = res.absorption_hf;
    }

    // Vectorized broadband & HF gain curves: base^acc = exp(acc * ln(base))
    let ln_base = perm_base.clamp(1.0e-4, 1.0).ln();
    let mut gain_bb = [1.0f32; 8];
    let mut gain_hf = [1.0f32; 8];
    let v_bb = f32x8::from(acc_bb) * f32x8::splat(ln_base);
    let v_hf = f32x8::from(acc_hf) * f32x8::splat(ln_base);
    let arr_bb = v_bb.to_array();
    let arr_hf = v_hf.to_array();
    for lane in 0..8 {
        if (active_mask & (1u8 << lane)) != 0 {
            gain_bb[lane] = arr_bb[lane].exp().clamp(0.0, 1.0);
            gain_hf[lane] = arr_hf[lane].exp().clamp(0.0, 1.0);
        }
    }

    (gain_bb, gain_hf, dists)
}

/// 4-lane SoA permeation packet (SSE2 / NEON / portable 4-wide SIMD).
#[allow(clippy::too_many_arguments)]
pub fn trace_permeation_batch4(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    tx: [f32; 4],
    ty: [f32; 4],
    tz: [f32; 4],
    active_mask: u8,
    max_absorption: f32,
    perm_base: f32,
) -> ([f32; 4], [f32; 4], [f32; 4]) {
    let v_ox = f32x4::splat(ox);
    let v_oy = f32x4::splat(oy);
    let v_oz = f32x4::splat(oz);
    let v_dx = f32x4::from(tx) - v_ox;
    let v_dy = f32x4::from(ty) - v_oy;
    let v_dz = f32x4::from(tz) - v_oz;

    let dist_sq = v_dx * v_dx + v_dy * v_dy + v_dz * v_dz;
    let dist = dist_sq.sqrt();
    let safe_dist = dist.max(f32x4::splat(1.0e-6));
    let inv_dist = f32x4::splat(1.0) / safe_dist;

    let ndx = (v_dx * inv_dist).to_array();
    let ndy = (v_dy * inv_dist).to_array();
    let ndz = (v_dz * inv_dist).to_array();
    let dists = dist.to_array();

    let mut acc_bb = [0.0f32; 4];
    let mut acc_hf = [0.0f32; 4];

    for lane in 0..4 {
        if (active_mask & (1u8 << lane)) == 0 || dists[lane] <= 1.0e-5 {
            continue;
        }
        let res = trace_permeation_ray(
            grid,
            lut,
            ox,
            oy,
            oz,
            ndx[lane],
            ndy[lane],
            ndz[lane],
            dists[lane],
            max_absorption,
        );
        acc_bb[lane] = res.absorption_broadband;
        acc_hf[lane] = res.absorption_hf;
    }

    let ln_base = perm_base.clamp(1.0e-4, 1.0).ln();
    let mut gain_bb = [1.0f32; 4];
    let mut gain_hf = [1.0f32; 4];
    let arr_bb = (f32x4::from(acc_bb) * f32x4::splat(ln_base)).to_array();
    let arr_hf = (f32x4::from(acc_hf) * f32x4::splat(ln_base)).to_array();
    for lane in 0..4 {
        if (active_mask & (1u8 << lane)) != 0 {
            gain_bb[lane] = arr_bb[lane].exp().clamp(0.0, 1.0);
            gain_hf[lane] = arr_hf[lane].exp().clamp(0.0, 1.0);
        }
    }

    (gain_bb, gain_hf, dists)
}

#[derive(Clone, Copy, Debug, Default)]
pub struct RoomMetricsSample {
    pub path_dist_sum: f32,
    pub path_count: u32,
    pub hit_count: u32,
    pub sky_count: u32,
    pub absorption_sum: f32,
    pub absorption_weight_sum: f32,
    pub early_energy: f32,
    pub late_energy: f32,
    pub bounce_samples: u32,
}

/// Traces a 4-ray coherent listener bundle across `max_bounces` with active-lane bitmask early-out
/// and SIMD specular reflection (`R = D - 2*(D.N)*N`).
#[allow(clippy::too_many_arguments)]
pub fn trace_listener_bundle4(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    origin: [f32; 3],
    dirs_x: [f32; 4],
    dirs_y: [f32; 4],
    dirs_z: [f32; 4],
    initial_mask: u8,
    max_ray_dist: f32,
    max_bounces: u32,
    bounce_retain: f32,
    sound_speed: f32,
    acc: &mut RoomMetricsSample,
) {
    let mut ox = [origin[0]; 4];
    let mut oy = [origin[1]; 4];
    let mut oz = [origin[2]; 4];
    let mut dx = dirs_x;
    let mut dy = dirs_y;
    let mut dz = dirs_z;
    let mut energy = [1.0f32; 4];
    let mut total_dist = [0.0f32; 4];
    let mut active_mask = initial_mask;
    let early_dist_cutoff = 0.05 * sound_speed; // 50ms early reflection window

    let bounces = max_bounces.min(16);
    for bounce in 0..=bounces {
        if active_mask == 0 {
            break;
        }
        let mut nx = [0.0f32; 4];
        let mut ny = [0.0f32; 4];
        let mut nz = [0.0f32; 4];
        let mut hx = [0.0f32; 4];
        let mut hy = [0.0f32; 4];
        let mut hz = [0.0f32; 4];
        let mut next_mask = 0u8;

        for lane in 0..4 {
            if (active_mask & (1u8 << lane)) == 0 {
                continue;
            }
            let hit = trace_first_hit(
                grid,
                lut,
                ox[lane],
                oy[lane],
                oz[lane],
                dx[lane],
                dy[lane],
                dz[lane],
                max_ray_dist,
            );

            acc.bounce_samples += 1;
            if hit.hit {
                acc.hit_count += 1;
                acc.path_dist_sum += hit.dist;
                acc.path_count += 1;
                total_dist[lane] += hit.dist;

                // Surface absorption weighted by inverse distance (closer walls dominate room character)
                let dist_w = 1.0 / hit.dist.max(1.0);
                let norm_abs = (1.0 - hit.reflectivity_bb).clamp(0.02, 0.95);
                acc.absorption_sum += norm_abs * dist_w;
                acc.absorption_weight_sum += dist_w;

                let new_energy = energy[lane] * bounce_retain * hit.reflectivity_bb.clamp(0.05, 0.98);
                energy[lane] = new_energy;

                if total_dist[lane] < early_dist_cutoff {
                    acc.early_energy += new_energy;
                } else {
                    acc.late_energy += new_energy;
                }

                if new_energy >= 0.02 && bounce < bounces {
                    nx[lane] = hit.normal_x;
                    ny[lane] = hit.normal_y;
                    nz[lane] = hit.normal_z;
                    hx[lane] = hit.hit_x;
                    hy[lane] = hit.hit_y;
                    hz[lane] = hit.hit_z;
                    next_mask |= 1u8 << lane;
                }
            } else {
                acc.sky_count += 1;
                // Sky escape terminates this lane immediately
            }
        }

        if next_mask == 0 {
            break;
        }

        // Vectorized reflection & surface offset: R = D - 2*(D.N)*N
        let v_dx = f32x4::from(dx);
        let v_dy = f32x4::from(dy);
        let v_dz = f32x4::from(dz);
        let v_nx = f32x4::from(nx);
        let v_ny = f32x4::from(ny);
        let v_nz = f32x4::from(nz);

        let dot2 = (v_dx * v_nx + v_dy * v_ny + v_dz * v_nz) * f32x4::splat(2.0);
        let rdx = v_dx - v_nx * dot2;
        let rdy = v_dy - v_ny * dot2;
        let rdz = v_dz - v_nz * dot2;

        let rlen = (rdx * rdx + rdy * rdy + rdz * rdz).sqrt().max(f32x4::splat(1.0e-6));
        let inv_rlen = f32x4::splat(1.0) / rlen;
        let ndx = rdx * inv_rlen;
        let ndy = rdy * inv_rlen;
        let ndz = rdz * inv_rlen;

        let bias = f32x4::splat(0.02);
        ox = (f32x4::from(hx) + v_nx * bias).to_array();
        oy = (f32x4::from(hy) + v_ny * bias).to_array();
        oz = (f32x4::from(hz) + v_nz * bias).to_array();
        dx = ndx.to_array();
        dy = ndy.to_array();
        dz = ndz.to_array();
        active_mask = next_mask;
    }
}
