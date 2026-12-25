//! Complete zero-allocation hot-loop AcousticWorld engine (ABI v2):
//! - Sliding 16x16x16 toroidal voxel world + 16-material SPR-calibrated LUT
//! - 9-ray occlusion variation with center-ray zero-occlusion early-out & hierarchical DDA
//! - Per-source multi-bounce Fibonacci sphere raytracing -> 4-band EFX reverb sends (0.15s/0.55s/1.68s/4.14s)
//! - Shared-airspace bounce-to-listener LOS checks -> bright doorway/cave echo bleed + 3D redirection
//! - Outdoor 4-portal diffraction fallback when occluded with zero bounce reflections
//! - 2x2x2 spatial source environment cache (O(1) lookup, TTL + listener delta + world_epoch + intra-frame dedup)
//! - Temporally amortized QMC listener room pass (optional via ENGINE_FLAG_SKIP_LISTENER_PASS)
//! - Per-source slerp direction smoothing + underwater detection for both listener and source

use crate::dda::{has_line_of_sight, trace_first_hit_ignoring, trace_occlusion_segment};
use crate::protocol::{
    write_frame_out_header, write_source_out, FrameInHeader, ReverbParams, SourceIn, SourceOut,
    ENGINE_FLAG_DISABLE_AMORTIZATION, ENGINE_FLAG_DISABLE_CACHE, ENGINE_FLAG_DISABLE_DIRECTION_EVAL,
    ENGINE_FLAG_SKIP_LISTENER_PASS, ENGINE_FLAG_STRICT_OCCLUSION, FRAME_IN_HEADER_BYTES,
    FRAME_OUT_HEADER_BYTES, LISTENER_FLAG_PERMEATION, LISTENER_FLAG_RESET_EMA,
    LISTENER_FLAG_REVERB, LISTENER_FLAG_UNDERWATER, MAX_SOURCES, SOURCE_IN_STRIDE,
    SOURCE_OUT_STRIDE, SRC_FLAG_BLOCK_SOUND, SRC_FLAG_FORCE_REFRESH, SRC_FLAG_NO_REDIRECT,
    SRC_FLAG_REDIRECT_NON_OCCLUDED, SRC_FLAG_VOICECHAT, SRC_OUT_FLAG_REDIRECTED,
    SRC_OUT_FLAG_UNDERWATER, STATUS_ERR_BUFFER_TOO_SMALL, STATUS_ERR_INVALID_INPUT, STATUS_OK,
};
use crate::reverb::{qmc_fibonacci_direction, RoomEmaState};
use crate::simd_rays::{detect_simd_tier, trace_listener_bundle4, RoomMetricsSample};
use crate::voxel::{absorption_idx, shape_class, MaterialLut, MAT_WATER, SHAPE_FLUID};
use crate::world::ToroidalGrid;
use std::time::Instant;

const SOURCE_CACHE_SLOTS: usize = 512; // power of 2
const DIR_STATE_SLOTS: usize = 512;    // power of 2
#[allow(clippy::approx_constant)]
const PHI_F32: f32 = 1.618_034;
const GOLDEN_ANGLE_F32: f32 = PHI_F32 * std::f32::consts::TAU;

#[derive(Clone, Copy, Default)]
struct SourceEnvEval {
    direct_gain: f32,
    direct_gain_hf: f32,
    send_gain: [f32; 4],
    send_cutoff: [f32; 4],
    dir_x: f32,
    dir_y: f32,
    dir_z: f32,
    occlusion: f32,
    shared_airspace: f32,
    redirected: bool,
    source_underwater: bool,
}

#[derive(Clone, Copy, Default)]
struct SourceCacheEntry {
    occupied: bool,
    qx: i32,
    qy: i32,
    qz: i32,
    block_flag: bool,
    world_epoch: u64,
    tick: u64,
    listener_x: f32,
    listener_y: f32,
    listener_z: f32,
    eval: SourceEnvEval,
}

#[derive(Clone, Copy, Default)]
struct DirectionStateEntry {
    occupied: bool,
    source_id: u64,
    last_tick: u64,
    dir_x: f32,
    dir_y: f32,
    dir_z: f32,
}

#[inline(always)]
fn hash_coords(x: i32, y: i32, z: i32, mask: usize) -> usize {
    let mut h = (x as u32).wrapping_mul(0x9E37_79B1)
        ^ (y as u32).wrapping_mul(0x85EB_CA77)
        ^ (z as u32).wrapping_mul(0xC2B2_AE3D);
    h ^= h >> 16;
    (h as usize) & mask
}

#[inline(always)]
fn hash_u64(v: u64, mask: usize) -> usize {
    let mut h = v.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    h ^= h >> 33;
    (h as usize) & mask
}

#[inline(always)]
fn floor_i32(v: f32) -> i32 {
    if !v.is_finite() {
        return 0;
    }
    v.floor().clamp(-30_000_000.0, 30_000_000.0) as i32
}

pub struct AcousticWorld {
    pub grid: ToroidalGrid,
    pub lut: MaterialLut,
    pub simd_tier: u32,
    ema: RoomEmaState,
    last_reverb: ReverbParams,
    source_cache: Box<[SourceCacheEntry; SOURCE_CACHE_SLOTS]>,
    dir_states: Box<[DirectionStateEntry; DIR_STATE_SLOTS]>,
    // Preallocated scratch for zero-allocation hot loop
    scratch_out: Box<[SourceOut; MAX_SOURCES]>,
    cell_rep_slot: Box<[usize; SOURCE_CACHE_SLOTS]>,
    unique_evals: Box<[SourceEnvEval; MAX_SOURCES]>,
    unique_keys: Box<[(i32, i32, i32, bool); MAX_SOURCES]>,
}

impl AcousticWorld {
    pub fn new(lut: MaterialLut) -> Self {
        Self {
            grid: ToroidalGrid::new(),
            lut,
            simd_tier: detect_simd_tier(),
            ema: RoomEmaState::default(),
            last_reverb: ReverbParams::default(),
            source_cache: Box::new([SourceCacheEntry::default(); SOURCE_CACHE_SLOTS]),
            dir_states: Box::new([DirectionStateEntry::default(); DIR_STATE_SLOTS]),
            scratch_out: Box::new([SourceOut::default(); MAX_SOURCES]),
            cell_rep_slot: Box::new([usize::MAX; SOURCE_CACHE_SLOTS]),
            unique_evals: Box::new([SourceEnvEval::default(); MAX_SOURCES]),
            unique_keys: Box::new([(0, 0, 0, false); MAX_SOURCES]),
        }
    }

    pub fn clear_world(&mut self) {
        self.grid.clear();
        self.ema.reset();
        self.last_reverb = ReverbParams::default();
        for e in self.source_cache.iter_mut() {
            e.occupied = false;
        }
        for e in self.dir_states.iter_mut() {
            e.occupied = false;
        }
    }

    /// Executes one full acoustic frame using zero-copy Little-Endian input/output byte buffers.
    pub fn tick_frame(&mut self, frame_in: &[u8], frame_out: &mut [u8]) -> u32 {
        let t_start = Instant::now();

        if frame_out.len() < FRAME_OUT_HEADER_BYTES {
            return STATUS_ERR_BUFFER_TOO_SMALL;
        }
        let hdr = match FrameInHeader::parse(frame_in) {
            Ok(h) => h,
            Err(code) => {
                write_frame_out_header(
                    frame_out,
                    code,
                    0,
                    self.grid.loaded_sections(),
                    0,
                    0,
                    self.simd_tier,
                    0,
                    &ReverbParams::default(),
                );
                return code;
            }
        };

        let source_count = (hdr.source_count as usize).min(MAX_SOURCES);
        let req_in = FRAME_IN_HEADER_BYTES + source_count * SOURCE_IN_STRIDE;
        let req_out = FRAME_OUT_HEADER_BYTES + source_count * SOURCE_OUT_STRIDE;
        if frame_in.len() < req_in || frame_out.len() < req_out {
            write_frame_out_header(
                frame_out,
                STATUS_ERR_BUFFER_TOO_SMALL,
                0,
                self.grid.loaded_sections(),
                0,
                0,
                self.simd_tier,
                0,
                &ReverbParams::default(),
            );
            return STATUS_ERR_BUFFER_TOO_SMALL;
        }

        if !(hdr.listener_x.is_finite() && hdr.listener_y.is_finite() && hdr.listener_z.is_finite())
        {
            write_frame_out_header(
                frame_out,
                STATUS_ERR_INVALID_INPUT,
                0,
                self.grid.loaded_sections(),
                0,
                0,
                self.simd_tier,
                0,
                &ReverbParams::default(),
            );
            return STATUS_ERR_INVALID_INPUT;
        }

        // 1. Optional listener QMC room metrics pass (skipped on immediate Channel.play() calls)
        let skip_listener = (hdr.reserved_flags & ENGINE_FLAG_SKIP_LISTENER_PASS) != 0;
        let reverb = if skip_listener {
            self.last_reverb
        } else {
            let r = self.compute_listener_reverb(&hdr);
            self.last_reverb = r;
            r
        };

        // 2. Per-source SPR-grade acoustic evaluation with 2x2x2 cache + intra-frame dedup
        let mut cache_hits = 0u32;
        let mut cache_misses = 0u32;
        let cache_disabled = (hdr.reserved_flags & ENGINE_FLAG_DISABLE_CACHE) != 0;
        let ttl_ticks = hdr.cache_ttl_ticks.max(0.0) as u64;
        let world_epoch = self.grid.world_epoch();
        let slerp_rate = hdr.direction_slerp_rate.clamp(0.05, 1.0);
        let reverb_distance = hdr.reverb_distance.clamp(0.1, 16.0);

        self.cell_rep_slot.fill(usize::MAX);
        let mut unique_count = 0usize;

        for idx in 0..source_count {
            let src = SourceIn::parse_at(frame_in, idx);
            if !(src.x.is_finite() && src.y.is_finite() && src.z.is_finite()) {
                self.scratch_out[idx] = SourceOut {
                    source_id: src.source_id,
                    direct_gain: 1.0,
                    direct_gain_hf: 1.0,
                    send_gain: [0.0; 4],
                    send_cutoff: [1.0; 4],
                    virtual_x: hdr.listener_x,
                    virtual_y: hdr.listener_y,
                    virtual_z: hdr.listener_z,
                    occlusion: 0.0,
                    shared_airspace: 0.0,
                    flags_out: 0,
                };
                continue;
            }

            let dx = src.x - hdr.listener_x;
            let dy = src.y - hdr.listener_y;
            let dz = src.z - hdr.listener_z;
            let dist = (dx * dx + dy * dy + dz * dz).sqrt();
            let max_dist = if src.max_dist.is_finite() && src.max_dist > 0.0 {
                src.max_dist
            } else {
                64.0
            };

            // Beyond processing distance -> clean unoccluded passthrough (matches SPR)
            if dist > hdr.max_ray_dist.max(64.0) * 2.0 {
                self.scratch_out[idx] = SourceOut {
                    source_id: src.source_id,
                    direct_gain: 1.0,
                    direct_gain_hf: 1.0,
                    send_gain: [0.0; 4],
                    send_cutoff: [1.0; 4],
                    virtual_x: src.x,
                    virtual_y: src.y,
                    virtual_z: src.z,
                    occlusion: 0.0,
                    shared_airspace: 0.0,
                    flags_out: 0,
                };
                continue;
            }

            let qx = floor_i32(src.x) >> 1;
            let qy = floor_i32(src.y) >> 1;
            let qz = floor_i32(src.z) >> 1;
            let block_flag = (src.flags & SRC_FLAG_BLOCK_SOUND) != 0;
            let force_refresh = (src.flags & SRC_FLAG_FORCE_REFRESH) != 0;
            let slot = hash_coords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);

            let eval = if !cache_disabled && !force_refresh {
                // First check intra-frame dedup table (handles 64 mobs in one 4x4 pen in O(1))
                let rep = self.cell_rep_slot[slot];
                if rep != usize::MAX && self.unique_keys[rep] == (qx, qy, qz, block_flag) {
                    cache_hits += 1;
                    self.unique_evals[rep]
                } else if let Some(cached) = self.lookup_source_cache(
                    qx,
                    qy,
                    qz,
                    block_flag,
                    world_epoch,
                    hdr.tick_index,
                    ttl_ticks,
                    hdr.listener_x,
                    hdr.listener_y,
                    hdr.listener_z,
                ) {
                    cache_hits += 1;
                    cached
                } else {
                    cache_misses += 1;
                    let ev = self.evaluate_source_environment(&hdr, src, dist);
                    let u_idx = unique_count;
                    if u_idx < MAX_SOURCES {
                        self.unique_evals[u_idx] = ev;
                        self.unique_keys[u_idx] = (qx, qy, qz, block_flag);
                        self.cell_rep_slot[slot] = u_idx;
                        unique_count += 1;
                    }
                    self.source_cache[slot] = SourceCacheEntry {
                        occupied: true,
                        qx,
                        qy,
                        qz,
                        block_flag,
                        world_epoch,
                        tick: hdr.tick_index,
                        listener_x: hdr.listener_x,
                        listener_y: hdr.listener_y,
                        listener_z: hdr.listener_z,
                        eval: ev,
                    };
                    ev
                }
            } else {
                cache_misses += 1;
                self.evaluate_source_environment(&hdr, src, dist)
            };

            // Apply per-source distance reverb rolloff (each source may have its own max_dist)
            let dist_mult = (1.0 - (dist / (max_dist * reverb_distance)).min(1.0)).clamp(0.0, 1.0);
            let send_gain = [
                (eval.send_gain[0] * dist_mult).clamp(0.0, 1.0),
                (eval.send_gain[1] * dist_mult).clamp(0.0, 1.0),
                (eval.send_gain[2] * dist_mult).clamp(0.0, 1.0),
                (eval.send_gain[3] * dist_mult).clamp(0.0, 1.0),
            ];

            // Apply direction redirection & slerp smoothing if enabled for this source
            let allow_redirect = (hdr.reserved_flags & ENGINE_FLAG_DISABLE_DIRECTION_EVAL) == 0
                && (src.flags & (SRC_FLAG_VOICECHAT | SRC_FLAG_NO_REDIRECT)) == 0
                && eval.redirected
                && (eval.occlusion > 0.0 || (src.flags & SRC_FLAG_REDIRECT_NON_OCCLUDED) != 0);

            let (vx, vy, vz, out_flags) = if allow_redirect && dist > 1.0e-3 {
                let (sm_x, sm_y, sm_z) = self.smooth_direction(
                    src.source_id,
                    hdr.tick_index,
                    eval.dir_x,
                    eval.dir_y,
                    eval.dir_z,
                    slerp_rate,
                );
                (
                    hdr.listener_x + sm_x * dist,
                    hdr.listener_y + sm_y * dist,
                    hdr.listener_z + sm_z * dist,
                    SRC_OUT_FLAG_REDIRECTED
                        | if eval.source_underwater {
                            SRC_OUT_FLAG_UNDERWATER
                        } else {
                            0
                        },
                )
            } else {
                (
                    src.x,
                    src.y,
                    src.z,
                    if eval.source_underwater {
                        SRC_OUT_FLAG_UNDERWATER
                    } else {
                        0
                    },
                )
            };

            self.scratch_out[idx] = SourceOut {
                source_id: src.source_id,
                direct_gain: eval.direct_gain,
                direct_gain_hf: eval.direct_gain_hf,
                send_gain,
                send_cutoff: eval.send_cutoff,
                virtual_x: vx,
                virtual_y: vy,
                virtual_z: vz,
                occlusion: eval.occlusion,
                shared_airspace: eval.shared_airspace,
                flags_out: out_flags,
            };
        }

        let elapsed_ns = t_start.elapsed().as_nanos().min(u32::MAX as u128) as u32;
        write_frame_out_header(
            frame_out,
            STATUS_OK,
            source_count as u32,
            self.grid.loaded_sections(),
            cache_hits,
            cache_misses,
            self.simd_tier,
            elapsed_ns,
            &reverb,
        );
        for idx in 0..source_count {
            write_source_out(frame_out, idx, &self.scratch_out[idx]);
        }

        STATUS_OK
    }

    /// Evaluates full SPR-grade realistic acoustic environment for one sound source:
    /// 1. 9-ray occlusion variation with center-ray zero-occlusion fast-path
    /// 2. Multi-bounce Fibonacci sphere raytracing -> 4-band EFX reverb sends (0.15s/0.55s/1.68s/4.14s)
    /// 3. Shared-airspace bounce-to-listener LOS checks -> bright doorway/cave echo + 3D redirection
    /// 4. Underwater detection directly in voxel grid (both listener & source)
    fn evaluate_source_environment(
        &self,
        hdr: &FrameInHeader,
        src: SourceIn,
        dist: f32,
    ) -> SourceEnvEval {
        let permeation_enabled = (hdr.listener_flags & LISTENER_FLAG_PERMEATION) != 0;
        let reverb_enabled = (hdr.listener_flags & LISTENER_FLAG_REVERB) != 0;
        let listener_underwater = (hdr.listener_flags & LISTENER_FLAG_UNDERWATER) != 0;

        // Check if sound source itself is submerged in water (directly from toroidal grid, 0 ClientLevel!)
        let src_voxel = self
            .grid
            .get_voxel(floor_i32(src.x), floor_i32(src.y), floor_i32(src.z));
        let source_underwater =
            shape_class(src_voxel) == SHAPE_FLUID && absorption_idx(src_voxel) == (MAT_WATER as usize);
        let any_underwater = listener_underwater || source_underwater;

        let lx = hdr.listener_x;
        let ly = hdr.listener_y;
        let lz = hdr.listener_z;

        let absorption_coeff = hdr.block_absorption.clamp(0.1, 4.0) * 3.0;
        let max_occ = hdr.max_occlusion.clamp(1.0, 1024.0);
        let non_full_factor = hdr.non_full_occlusion_factor.clamp(0.0, 1.0);
        let underwater_filter = hdr.underwater_filter.clamp(0.0, 1.0);

        // Step 1: 9-Ray Occlusion Variation (with instant zero-occlusion early-out!)
        let occ_min = if permeation_enabled && dist > 1.0e-3 {
            let mut min_o = trace_occlusion_segment(
                &self.grid,
                &self.lut,
                src.x,
                src.y,
                src.z,
                lx,
                ly,
                lz,
                non_full_factor,
                max_occ,
            );
            let strict = (hdr.reserved_flags & ENGINE_FLAG_STRICT_OCCLUSION) != 0;
            if min_o > 0.0 && !strict {
                let mut var = hdr.occlusion_variation.clamp(0.0, 4.0);
                if (src.flags & SRC_FLAG_BLOCK_SOUND) != 0 {
                    var = var.max(0.49);
                }
                if var > 0.0 {
                    'outer: for sx in [-1.0f32, 1.0] {
                        for sy in [-1.0f32, 1.0] {
                            for sz in [-1.0f32, 1.0] {
                                let ox = sx * var;
                                let oy = sy * var;
                                let oz = sz * var;
                                let o = trace_occlusion_segment(
                                    &self.grid,
                                    &self.lut,
                                    src.x + ox,
                                    src.y + oy,
                                    src.z + oz,
                                    lx + ox,
                                    ly + oy,
                                    lz + oz,
                                    non_full_factor,
                                    min_o,
                                );
                                if o < min_o {
                                    min_o = o;
                                    if min_o <= 0.0 {
                                        break 'outer;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            min_o.min(max_occ)
        } else {
            0.0
        };

        let base_exp = (-occ_min * absorption_coeff).exp();
        let mut direct_cutoff = base_exp;
        if any_underwater {
            direct_cutoff *= (1.0 - underwater_filter).clamp(0.01, 1.0);
        }

        // Step 2: Per-source Fibonacci sphere multi-bounce raytracing -> 4-band EFX reverb + shared airspace
        let num_rays = if reverb_enabled {
            hdr.source_rays.clamp(8, 64)
        } else {
            0
        };
        let ray_bounces = hdr.source_bounces.clamp(1, 8) as usize;
        let max_ray_dist = hdr.max_ray_dist.clamp(16.0, 256.0);
        let rev_atten_dist = hdr.reverb_attenuation_dist.max(0.0);

        let mut send_gain = [0.0f32; 4];
        let mut bounce_refl_sum = [0.0f32; 8];
        let mut shared_airspace_count = 0u32;

        // Direction accumulator (ReflectedAudio inverse-distance-squared weighting)
        let mut dir_sum_x = 0.0f32;
        let mut dir_sum_y = 0.0f32;
        let mut dir_sum_z = 0.0f32;
        let mut dir_count = 0u32;

        let direct_los = if dist > 1.0e-3 {
            has_line_of_sight(&self.grid, src.x, src.y, src.z, lx, ly, lz)
        } else {
            true
        };

        let src_vx = floor_i32(src.x);
        let src_vy = floor_i32(src.y);
        let src_vz = floor_i32(src.z);

        if num_rays > 0 {
            let rcp_total_rays = 1.0 / ((num_rays as f32) * (ray_bounces as f32));
            let max_airspace_len = max_ray_dist * 2.0;

            for i in 0..num_rays {
                let fi_n = (i as f32) / (num_rays as f32);
                let lon = GOLDEN_ANGLE_F32 * (i as f32);
                let lat = (fi_n * 2.0 - 1.0).clamp(-1.0, 1.0).asin();
                let cos_lat = lat.cos();
                let mut rdx = cos_lat * lon.cos();
                let mut rdy = cos_lat * lon.sin();
                let mut rdz = lat.sin();

                let hit = trace_first_hit_ignoring(
                    &self.grid,
                    &self.lut,
                    src.x,
                    src.y,
                    src.z,
                    rdx,
                    rdy,
                    rdz,
                    max_ray_dist,
                    true,
                    src_vx,
                    src_vy,
                    src_vz,
                );
                if !hit.hit {
                    continue;
                }

                let mut last_hx = hit.hit_x;
                let mut last_hy = hit.hit_y;
                let mut last_hz = hit.hit_z;
                let mut last_vx = hit.hit_vx;
                let mut last_vy = hit.hit_vy;
                let mut last_vz = hit.hit_vz;
                let mut last_nx = hit.normal_x;
                let mut last_ny = hit.normal_y;
                let mut last_nz = hit.normal_z;
                let mut last_refl = hit.reflectivity_bb;
                let mut total_ray_dist = hit.dist;

                // Shared airspace check from first bounce hit to listener
                let spx = last_hx + last_nx * 0.002;
                let spy = last_hy + last_ny * 0.002;
                let spz = last_hz + last_nz * 0.002;
                if has_line_of_sight(&self.grid, spx, spy, spz, lx, ly, lz) {
                    let vx = spx - lx;
                    let vy = spy - ly;
                    let vz = spz - lz;
                    let seg_l = (vx * vx + vy * vy + vz * vz).sqrt();
                    let full_l = total_ray_dist + seg_l;
                    if full_l > 1.0e-3 && full_l <= max_airspace_len {
                        shared_airspace_count += 1;
                        if seg_l > 1.0e-4 {
                            let w = 1.0 / (full_l * full_l);
                            dir_sum_x += (vx / seg_l) * w;
                            dir_sum_y += (vy / seg_l) * w;
                            dir_sum_z += (vz / seg_l) * w;
                            dir_count += 1;
                        }
                    }
                }

                // Secondary ray bounces
                for bounce_refl_slot in bounce_refl_sum.iter_mut().take(ray_bounces) {
                    let dot2 = 2.0 * (rdx * last_nx + rdy * last_ny + rdz * last_nz);
                    let ndx = rdx - dot2 * last_nx;
                    let ndy = rdy - dot2 * last_ny;
                    let ndz = rdz - dot2 * last_nz;

                    let ox = last_hx + last_nx * 0.002;
                    let oy = last_hy + last_ny * 0.002;
                    let oz = last_hz + last_nz * 0.002;

                    let next_hit = trace_first_hit_ignoring(
                        &self.grid,
                        &self.lut,
                        ox,
                        oy,
                        oz,
                        ndx,
                        ndy,
                        ndz,
                        max_ray_dist,
                        true,
                        last_vx,
                        last_vy,
                        last_vz,
                    );

                    let block_refl = last_refl;
                    let energy_towards_player = 0.25 * (block_refl * 0.75 + 0.25);

                    if !next_hit.hit {
                        let ex = last_hx - lx;
                        let ey = last_hy - ly;
                        let ez = last_hz - lz;
                        total_ray_dist += (ex * ex + ey * ey + ez * ez).sqrt();
                    } else {
                        *bounce_refl_slot += block_refl;
                        total_ray_dist += next_hit.dist;

                        last_hx = next_hit.hit_x;
                        last_hy = next_hit.hit_y;
                        last_hz = next_hit.hit_z;
                        last_vx = next_hit.hit_vx;
                        last_vy = next_hit.hit_vy;
                        last_vz = next_hit.hit_vz;
                        last_nx = next_hit.normal_x;
                        last_ny = next_hit.normal_y;
                        last_nz = next_hit.normal_z;
                        last_refl = next_hit.reflectivity_bb;
                        rdx = ndx;
                        rdy = ndy;
                        rdz = ndz;

                        let bpx = last_hx + last_nx * 0.002;
                        let bpy = last_hy + last_ny * 0.002;
                        let bpz = last_hz + last_nz * 0.002;
                        if has_line_of_sight(&self.grid, bpx, bpy, bpz, lx, ly, lz) {
                            let vx = bpx - lx;
                            let vy = bpy - ly;
                            let vz = bpz - lz;
                            let seg_l = (vx * vx + vy * vy + vz * vz).sqrt();
                            let full_l = total_ray_dist + seg_l;
                            if full_l > 1.0e-3 && full_l <= max_airspace_len {
                                shared_airspace_count += 1;
                                if seg_l > 1.0e-4 {
                                    let w = 1.0 / (full_l * full_l);
                                    dir_sum_x += (vx / seg_l) * w;
                                    dir_sum_y += (vy / seg_l) * w;
                                    dir_sum_z += (vz / seg_l) * w;
                                    dir_count += 1;
                                }
                            }
                        }
                    }

                    if total_ray_dist >= rev_atten_dist {
                        let reflection_delay = total_ray_dist.max(0.0) * 0.12 * block_refl;
                        let cross0 = 1.0 - (reflection_delay - 0.0).abs().clamp(0.0, 1.0);
                        let cross1 = 1.0 - (reflection_delay - 1.0).abs().clamp(0.0, 1.0);
                        let cross2 = 1.0 - (reflection_delay - 2.0).abs().clamp(0.0, 1.0);
                        let cross3 = (reflection_delay - 2.0).clamp(0.0, 1.0);

                        send_gain[0] += cross0 * energy_towards_player * 6.4 * rcp_total_rays;
                        send_gain[1] += cross1 * energy_towards_player * 12.8 * rcp_total_rays;
                        send_gain[2] += cross2 * energy_towards_player * 12.8 * rcp_total_rays;
                        send_gain[3] += cross3 * energy_towards_player * 12.8 * rcp_total_rays;
                    }

                    if !next_hit.hit {
                        break;
                    }
                }
            }

            let inv_rays = 1.0 / (num_rays as f32);
            for slot in bounce_refl_sum.iter_mut().take(ray_bounces) {
                *slot *= inv_rays;
            }
        }

        // Step 3: Shared airspace cutoff blending & bounce-reflectivity reverb shaping (exact SPR math)
        let rcp_total = if num_rays > 0 {
            1.0 / ((num_rays as f32) * (ray_bounces as f32))
        } else {
            0.0
        };
        let shared_airspace = (shared_airspace_count as f32) * 64.0 * rcp_total;
        let w0 = (shared_airspace / 20.0).clamp(0.0, 1.0);
        let w1 = (shared_airspace / 15.0).clamp(0.0, 1.0);
        let w2 = (shared_airspace / 10.0).clamp(0.0, 1.0);
        let w3 = w2;

        let mut send_cutoff = [
            (base_exp * (1.0 - w0) + w0).clamp(0.005, 1.0),
            (base_exp * (1.0 - w1) + w1).clamp(0.005, 1.0),
            (base_exp * (1.0 - w2) + w2).clamp(0.005, 1.0),
            (base_exp * (1.0 - w3) + w3).clamp(0.005, 1.0),
        ];

        // Preserve subtle dry directionality through shared airspace openings
        let avg_shared = 0.25 * (w0 + w1 + w2 + w3);
        direct_cutoff = direct_cutoff.max(avg_shared.sqrt() * 0.2).clamp(0.005, 1.0);
        let direct_gain = direct_cutoff.powf(0.1).clamp(0.01, 1.0);

        if ray_bounces > 1 {
            send_gain[1] *= bounce_refl_sum[1];
        }
        if ray_bounces > 2 {
            let r2 = bounce_refl_sum[2];
            send_gain[2] *= r2 * r2 * r2;
        }
        if ray_bounces > 3 {
            let r3 = bounce_refl_sum[3];
            let r3_2 = r3 * r3;
            send_gain[3] *= r3_2 * r3_2;
        }

        send_gain[0] = send_gain[0].clamp(0.0, 1.0) * send_cutoff[0].powf(0.1);
        send_gain[1] = send_gain[1].clamp(0.0, 1.0) * send_cutoff[1].powf(0.1);
        send_gain[2] = (send_gain[2] * 1.05 - 0.05).clamp(0.0, 1.0) * send_cutoff[2].powf(0.1);
        send_gain[3] = (send_gain[3] * 1.05 - 0.05).clamp(0.0, 1.0) * send_cutoff[3].powf(0.1);

        if any_underwater {
            for sc in &mut send_cutoff {
                *sc = (*sc * 0.4).clamp(0.005, 1.0);
            }
        }

        // Step 4: Sound direction redirection (SPR ReflectedAudio + freestanding outdoor wall fallback)
        let (udx, udy, udz) = if dist > 1.0e-4 {
            ((src.x - lx) / dist, (src.y - ly) / dist, (src.z - lz) / dist)
        } else {
            (0.0, 0.0, 1.0)
        };

        let mut dir_x = udx;
        let mut dir_y = udy;
        let mut dir_z = udz;
        let mut redirected = false;

        if dir_count > 0 {
            if direct_los {
                dir_sum_x += udx;
                dir_sum_y += udy;
                dir_sum_z += udz;
            }
            let len = (dir_sum_x * dir_sum_x + dir_sum_y * dir_sum_y + dir_sum_z * dir_sum_z).sqrt();
            if len > 1.0e-5 {
                let nx = dir_sum_x / len;
                let ny = dir_sum_y / len;
                let nz = dir_sum_z / len;
                dir_x = nx;
                dir_y = ny;
                dir_z = nz;
                redirected = true;
            }
        } else if occ_min > 0.25 && dist >= 1.5 {
            // Outdoor freestanding-wall diffraction fallback when no walls/floor reflected back to listener
            let (pd, did_bend) =
                self.compute_outdoor_portal_fallback(lx, ly, lz, src.x, src.y, src.z, dist, non_full_factor, max_occ, absorption_coeff, base_exp);
            if did_bend {
                dir_x = pd[0];
                dir_y = pd[1];
                dir_z = pd[2];
                redirected = true;
            }
        }

        SourceEnvEval {
            direct_gain,
            direct_gain_hf: direct_cutoff,
            send_gain,
            send_cutoff,
            dir_x,
            dir_y,
            dir_z,
            occlusion: occ_min,
            shared_airspace,
            redirected,
            source_underwater,
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn compute_outdoor_portal_fallback(
        &self,
        lx: f32,
        ly: f32,
        lz: f32,
        sx: f32,
        sy: f32,
        sz: f32,
        dist: f32,
        non_full_factor: f32,
        max_occ: f32,
        absorption_coeff: f32,
        direct_energy: f32,
    ) -> ([f32; 3], bool) {
        let udx = (sx - lx) / dist;
        let udy = (sy - ly) / dist;
        let udz = (sz - lz) / dist;

        let (mut rx, mut rz) = (-udz, udx);
        let rlen = (rx * rx + rz * rz).sqrt();
        if rlen > 1.0e-4 {
            rx /= rlen;
            rz /= rlen;
        } else {
            rx = 1.0;
            rz = 0.0;
        }

        let probe_offset = (dist * 0.35).clamp(1.5, 3.0);
        let mid_x = lx + (sx - lx) * 0.5;
        let mid_y = ly + (sy - ly) * 0.5;
        let mid_z = lz + (sz - lz) * 0.5;

        let portals = [
            [mid_x + rx * probe_offset, mid_y, mid_z + rz * probe_offset],
            [mid_x - rx * probe_offset, mid_y, mid_z - rz * probe_offset],
            [mid_x, mid_y + probe_offset.min(2.5), mid_z],
            [mid_x, mid_y - probe_offset.min(2.0), mid_z],
        ];

        let mut wx = udx * (direct_energy + 0.02);
        let mut wy = udy * (direct_energy + 0.02);
        let mut wz = udz * (direct_energy + 0.02);
        let mut any_open = false;

        for p in &portals {
            let l2p_x = p[0] - lx;
            let l2p_y = p[1] - ly;
            let l2p_z = p[2] - lz;
            let d1 = (l2p_x * l2p_x + l2p_y * l2p_y + l2p_z * l2p_z).sqrt();
            if d1 < 0.25 {
                continue;
            }
            let o1 = trace_occlusion_segment(
                &self.grid,
                &self.lut,
                lx,
                ly,
                lz,
                p[0],
                p[1],
                p[2],
                non_full_factor,
                max_occ,
            );
            if o1 >= max_occ {
                continue;
            }
            let o2 = trace_occlusion_segment(
                &self.grid,
                &self.lut,
                p[0],
                p[1],
                p[2],
                sx,
                sy,
                sz,
                non_full_factor,
                (max_occ - o1).max(0.0),
            );
            let total_o = o1 + o2;
            let e = (-total_o * absorption_coeff).exp() * 0.75;
            if e > direct_energy * 1.25 {
                any_open = true;
            }
            wx += (l2p_x / d1) * e;
            wy += (l2p_y / d1) * e;
            wz += (l2p_z / d1) * e;
        }

        let wlen = (wx * wx + wy * wy + wz * wz).sqrt();
        if any_open && wlen > 1.0e-5 {
            ([wx / wlen, wy / wlen, wz / wlen], true)
        } else {
            ([udx, udy, udz], false)
        }
    }

    fn compute_listener_reverb(&mut self, hdr: &FrameInHeader) -> ReverbParams {
        let reverb_enabled = (hdr.listener_flags & LISTENER_FLAG_REVERB) != 0;
        let reset_ema = (hdr.listener_flags & LISTENER_FLAG_RESET_EMA) != 0;
        let disable_amort = (hdr.reserved_flags & ENGINE_FLAG_DISABLE_AMORTIZATION) != 0;

        if !reverb_enabled {
            return ReverbParams::default();
        }

        let rays_per_tick = hdr.rays_per_tick.clamp(4, 2048);
        let max_ray_dist = hdr.max_ray_dist.clamp(8.0, 256.0);
        let max_bounces = hdr.max_bounces.min(16);
        let bounce_retain = 0.85f32;
        let sound_speed = hdr.sound_speed.clamp(100.0, 1500.0);

        let mut sample = RoomMetricsSample::default();
        let origin = [hdr.listener_x, hdr.listener_y, hdr.listener_z];

        let mut i = 0u32;
        while i < rays_per_tick {
            let mut dirs_x = [0.0f32; 4];
            let mut dirs_y = [0.0f32; 4];
            let mut dirs_z = [0.0f32; 4];
            let mut mask = 0u8;
            for lane in 0..4u32 {
                if i + lane < rays_per_tick {
                    let d = qmc_fibonacci_direction(
                        i + lane,
                        rays_per_tick,
                        hdr.tick_index,
                        hdr.rng_seed,
                    );
                    dirs_x[lane as usize] = d[0];
                    dirs_y[lane as usize] = d[1];
                    dirs_z[lane as usize] = d[2];
                    mask |= 1u8 << lane;
                }
            }
            trace_listener_bundle4(
                &self.grid,
                &self.lut,
                origin,
                dirs_x,
                dirs_y,
                dirs_z,
                mask,
                max_ray_dist,
                max_bounces,
                bounce_retain,
                sound_speed,
                &mut sample,
            );
            i += 4;
        }

        self.ema
            .update_and_compute_reverb(hdr, &sample, reset_ema, disable_amort)
    }

    #[allow(clippy::too_many_arguments)]
    fn lookup_source_cache(
        &self,
        qx: i32,
        qy: i32,
        qz: i32,
        block_flag: bool,
        world_epoch: u64,
        tick: u64,
        ttl_ticks: u64,
        lx: f32,
        ly: f32,
        lz: f32,
    ) -> Option<SourceEnvEval> {
        let slot = hash_coords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);
        let e = self.source_cache[slot];
        if !e.occupied
            || e.qx != qx
            || e.qy != qy
            || e.qz != qz
            || e.block_flag != block_flag
            || e.world_epoch != world_epoch
        {
            return None;
        }
        if tick.saturating_sub(e.tick) > ttl_ticks {
            return None;
        }
        let ddx = lx - e.listener_x;
        let ddy = ly - e.listener_y;
        let ddz = lz - e.listener_z;
        if ddx * ddx + ddy * ddy + ddz * ddz > 0.25 {
            // listener moved > 0.5 blocks -> invalidate entry
            return None;
        }
        Some(e.eval)
    }

    fn smooth_direction(
        &mut self,
        source_id: u64,
        tick: u64,
        tx: f32,
        ty: f32,
        tz: f32,
        slerp_rate: f32,
    ) -> (f32, f32, f32) {
        if source_id == 0 || slerp_rate >= 0.999 {
            return (tx, ty, tz);
        }
        let slot = hash_u64(source_id, DIR_STATE_SLOTS - 1);
        let prev = self.dir_states[slot];

        let (nx, ny, nz) = if prev.occupied
            && prev.source_id == source_id
            && tick.saturating_sub(prev.last_tick) <= 20
        {
            let dot = (prev.dir_x * tx + prev.dir_y * ty + prev.dir_z * tz).clamp(-1.0, 1.0);
            let omega = dot.acos();
            if omega < 1.0e-4 {
                (tx, ty, tz)
            } else if omega > std::f32::consts::PI - 1.0e-3 {
                let bx = prev.dir_x + (tx - prev.dir_x) * slerp_rate;
                let by = prev.dir_y + (ty - prev.dir_y) * slerp_rate;
                let bz = prev.dir_z + (tz - prev.dir_z) * slerp_rate;
                let len = (bx * bx + by * by + bz * bz).sqrt().max(1.0e-6);
                (bx / len, by / len, bz / len)
            } else {
                let t = (slerp_rate.min(0.45 / omega)).clamp(0.05, 1.0);
                let sin_o = omega.sin();
                let w0 = ((1.0 - t) * omega).sin() / sin_o;
                let w1 = (t * omega).sin() / sin_o;
                let rx = prev.dir_x * w0 + tx * w1;
                let ry = prev.dir_y * w0 + ty * w1;
                let rz = prev.dir_z * w0 + tz * w1;
                let len = (rx * rx + ry * ry + rz * rz).sqrt().max(1.0e-6);
                (rx / len, ry / len, rz / len)
            }
        } else {
            (tx, ty, tz)
        };

        self.dir_states[slot] = DirectionStateEntry {
            occupied: true,
            source_id,
            last_tick: tick,
            dir_x: nx,
            dir_y: ny,
            dir_z: nz,
        };
        (nx, ny, nz)
    }
}
