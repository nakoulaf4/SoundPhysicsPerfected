//! Complete zero-allocation hot-loop AcousticWorld engine:
//! - Sliding 16x16x16 toroidal voxel world + 16-material LUT
//! - Temporally amortized QMC listener ray bounce pass -> EAXReverb
//! - 2x2x2 spatial source permeation cache (O(1) lookup, TTL + listener delta + world_epoch)
//! - 4x4x4 cached local source enclosure probe (8 short rays, TTL 500ms) -> hybrid reverb send
//! - Stabilized diffraction/reflection directionality with per-source slerp angular clamping
//! - Distance LOD and full-deafness early-out

use crate::dda::{trace_first_hit, trace_permeation_ray};
use crate::protocol::{
    write_frame_out_header, write_source_out, FrameInHeader, ReverbParams, SourceIn, SourceOut,
    ENGINE_FLAG_DISABLE_AMORTIZATION, ENGINE_FLAG_DISABLE_CACHE, FRAME_IN_HEADER_BYTES,
    FRAME_OUT_HEADER_BYTES, LISTENER_FLAG_PERMEATION, LISTENER_FLAG_RESET_EMA,
    LISTENER_FLAG_REVERB, MAX_SOURCES, SIMD_RUST_AVX2, SOURCE_IN_STRIDE, SOURCE_OUT_STRIDE,
    SRC_FLAG_FORCE_REFRESH, SRC_FLAG_SKIP_LOCAL_PROBE, STATUS_ERR_BUFFER_TOO_SMALL,
    STATUS_ERR_INVALID_INPUT, STATUS_OK,
};
use crate::reverb::{qmc_fibonacci_direction, RoomEmaState};
use crate::simd_rays::{
    detect_simd_tier, trace_listener_bundle4, trace_permeation_batch4, trace_permeation_batch8,
    RoomMetricsSample,
};
use crate::voxel::MaterialLut;
use crate::world::ToroidalGrid;
use std::time::Instant;

const SOURCE_CACHE_SLOTS: usize = 512; // power of 2
const LOCAL_PROBE_SLOTS: usize = 256;  // power of 2
const DIR_STATE_SLOTS: usize = 512;    // power of 2

// 8-direction local enclosure probe (6 cardinal + 2 upward diagonals)
const PROBE_DIRS: [[f32; 3]; 8] = [
    [1.0, 0.0, 0.0],
    [-1.0, 0.0, 0.0],
    [0.0, 1.0, 0.0],
    [0.0, -1.0, 0.0],
    [0.0, 0.0, 1.0],
    [0.0, 0.0, -1.0],
    [0.577_350_26, 0.577_350_26, 0.577_350_26],
    [-0.577_350_26, 0.577_350_26, -0.577_350_26],
];

#[derive(Clone, Copy, Default)]
struct SourceCacheEntry {
    occupied: bool,
    qx: i32,
    qy: i32,
    qz: i32,
    world_epoch: u64,
    tick: u64,
    listener_x: f32,
    listener_y: f32,
    listener_z: f32,
    direct_gain: f32,
    direct_gain_hf: f32,
    dir_x: f32,
    dir_y: f32,
    dir_z: f32,
}

#[derive(Clone, Copy, Default)]
struct LocalProbeEntry {
    occupied: bool,
    cx: i32,
    cy: i32,
    cz: i32,
    world_epoch: u64,
    tick: u64,
    local_enclosure: f32,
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
    source_cache: Box<[SourceCacheEntry; SOURCE_CACHE_SLOTS]>,
    local_probe_cache: Box<[LocalProbeEntry; LOCAL_PROBE_SLOTS]>,
    dir_states: Box<[DirectionStateEntry; DIR_STATE_SLOTS]>,
    // Preallocated scratch for zero-allocation, low-stack batching inside tick_frame
    miss_indices: Box<[usize; MAX_SOURCES]>,
    miss_sources: Box<[SourceIn; MAX_SOURCES]>,
    scratch_out: Box<[SourceOut; MAX_SOURCES]>,
    unique_sources: Box<[SourceIn; MAX_SOURCES]>,
    cell_rep_slot: Box<[usize; SOURCE_CACHE_SLOTS]>,
    dup_of: Box<[usize; MAX_SOURCES]>,
    unique_gain_bb: Box<[f32; MAX_SOURCES]>,
    unique_gain_hf: Box<[f32; MAX_SOURCES]>,
    unique_dir: Box<[[f32; 3]; MAX_SOURCES]>,
}

impl AcousticWorld {
    pub fn new(lut: MaterialLut) -> Self {
        let empty_src = SourceIn {
            source_id: 0,
            x: 0.0,
            y: 0.0,
            z: 0.0,
            max_dist: 0.0,
            flags: 0,
        };
        Self {
            grid: ToroidalGrid::new(),
            lut,
            simd_tier: detect_simd_tier(),
            ema: RoomEmaState::default(),
            source_cache: Box::new([SourceCacheEntry::default(); SOURCE_CACHE_SLOTS]),
            local_probe_cache: Box::new([LocalProbeEntry::default(); LOCAL_PROBE_SLOTS]),
            dir_states: Box::new([DirectionStateEntry::default(); DIR_STATE_SLOTS]),
            miss_indices: Box::new([0; MAX_SOURCES]),
            miss_sources: Box::new([empty_src; MAX_SOURCES]),
            scratch_out: Box::new([SourceOut::default(); MAX_SOURCES]),
            unique_sources: Box::new([empty_src; MAX_SOURCES]),
            cell_rep_slot: Box::new([usize::MAX; SOURCE_CACHE_SLOTS]),
            dup_of: Box::new([usize::MAX; MAX_SOURCES]),
            unique_gain_bb: Box::new([1.0; MAX_SOURCES]),
            unique_gain_hf: Box::new([1.0; MAX_SOURCES]),
            unique_dir: Box::new([[0.0; 3]; MAX_SOURCES]),
        }
    }

    pub fn clear_world(&mut self) {
        self.grid.clear();
        self.ema.reset();
        for e in self.source_cache.iter_mut() {
            e.occupied = false;
        }
        for e in self.local_probe_cache.iter_mut() {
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

        // 1. Listener QMC ray bounce pass (4-wide SIMD bundles) -> EAXReverb
        let reverb = self.compute_listener_reverb(&hdr);

        // 2. Per-source permeation (2x2x2 spatial cache + SIMD 4/8 batching) + hybrid reverb + stabilized direction
        let mut cache_hits = 0u32;
        let mut cache_misses = 0u32;
        let permeation_enabled = (hdr.listener_flags & LISTENER_FLAG_PERMEATION) != 0;
        let cache_disabled = (hdr.reserved_flags & ENGINE_FLAG_DISABLE_CACHE) != 0;
        let max_blocks_perm = hdr.max_blocks_permeated.clamp(0.5, 32.0);
        let perm_base = hdr.permeation_absorption.clamp(0.01, 0.99);
        let ttl_ticks = hdr.cache_ttl_ticks.max(0.0) as u64;
        let local_ttl_ticks = hdr.local_probe_ttl_ticks.max(0.0) as u64;
        let world_epoch = self.grid.world_epoch();
        let slerp_rate = hdr.direction_slerp_rate.clamp(0.05, 1.0);

        let mut miss_count = 0usize;

        for idx in 0..source_count {
            let src = SourceIn::parse_at(frame_in, idx);
            if !(src.x.is_finite() && src.y.is_finite() && src.z.is_finite()) {
                self.scratch_out[idx] = SourceOut {
                    source_id: src.source_id,
                    direct_gain: 0.0,
                    direct_gain_hf: 0.0,
                    reverb_send_gain: 0.0,
                    reverb_send_gain_hf: 0.0,
                    virtual_x: hdr.listener_x,
                    virtual_y: hdr.listener_y,
                    virtual_z: hdr.listener_z,
                    local_enclosure: 0.0,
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

            // Distance early-out beyond full audibility cutoff
            if dist > max_dist * 1.15 {
                self.scratch_out[idx] = SourceOut {
                    source_id: src.source_id,
                    direct_gain: 0.0,
                    direct_gain_hf: 0.0,
                    reverb_send_gain: 0.0,
                    reverb_send_gain_hf: 0.0,
                    virtual_x: src.x,
                    virtual_y: src.y,
                    virtual_z: src.z,
                    local_enclosure: reverb.listener_enclosure,
                };
                continue;
            }

            let (unit_dx, unit_dy, unit_dz) = if dist > 1.0e-5 {
                (dx / dist, dy / dist, dz / dist)
            } else {
                (0.0, 0.0, 1.0)
            };

            if !permeation_enabled {
                let local_enc = self.get_or_probe_local_enclosure(
                    src,
                    dist,
                    max_dist,
                    hdr.tick_index,
                    local_ttl_ticks,
                    world_epoch,
                    reverb.listener_enclosure,
                    cache_disabled,
                );
                let (rev_g, rev_hf) = compute_hybrid_reverb_send(&hdr, &reverb, local_enc, 1.0);
                self.scratch_out[idx] = SourceOut {
                    source_id: src.source_id,
                    direct_gain: 1.0,
                    direct_gain_hf: 1.0,
                    reverb_send_gain: rev_g,
                    reverb_send_gain_hf: rev_hf,
                    virtual_x: src.x,
                    virtual_y: src.y,
                    virtual_z: src.z,
                    local_enclosure: local_enc,
                };
                continue;
            }

            // Lookup 2x2x2 spatial permeation cache
            let qx = floor_i32(src.x) >> 1;
            let qy = floor_i32(src.y) >> 1;
            let qz = floor_i32(src.z) >> 1;
            let force_refresh = (src.flags & SRC_FLAG_FORCE_REFRESH) != 0;

            if !cache_disabled && !force_refresh {
                if let Some(entry) = self.lookup_source_cache(
                    qx,
                    qy,
                    qz,
                    world_epoch,
                    hdr.tick_index,
                    ttl_ticks,
                    hdr.listener_x,
                    hdr.listener_y,
                    hdr.listener_z,
                ) {
                    cache_hits += 1;
                    let local_enc = self.get_or_probe_local_enclosure(
                        src,
                        dist,
                        max_dist,
                        hdr.tick_index,
                        local_ttl_ticks,
                        world_epoch,
                        reverb.listener_enclosure,
                        false,
                    );
                    let (sm_x, sm_y, sm_z) = self.smooth_direction(
                        src.source_id,
                        hdr.tick_index,
                        entry.dir_x,
                        entry.dir_y,
                        entry.dir_z,
                        slerp_rate,
                    );
                    let (rev_g, rev_hf) =
                        compute_hybrid_reverb_send(&hdr, &reverb, local_enc, entry.direct_gain);
                    self.scratch_out[idx] = SourceOut {
                        source_id: src.source_id,
                        direct_gain: entry.direct_gain,
                        direct_gain_hf: entry.direct_gain_hf,
                        reverb_send_gain: rev_g,
                        reverb_send_gain_hf: rev_hf,
                        virtual_x: hdr.listener_x + sm_x * dist,
                        virtual_y: hdr.listener_y + sm_y * dist,
                        virtual_z: hdr.listener_z + sm_z * dist,
                        local_enclosure: local_enc,
                    };
                    continue;
                }
            }

            // Deduplicate misses landing in the exact same 2x2x2 cell within this very frame!
            // Store initial placeholder; queue into SIMD miss list if first occurrence in this frame.
            self.scratch_out[idx] = SourceOut {
                source_id: src.source_id,
                direct_gain: -1.0, // sentinel: pending SIMD trace or intra-frame dedup
                direct_gain_hf: 0.0,
                reverb_send_gain: 0.0,
                reverb_send_gain_hf: 0.0,
                virtual_x: unit_dx,
                virtual_y: unit_dy,
                virtual_z: unit_dz,
                local_enclosure: dist,
            };
            self.miss_indices[miss_count] = idx;
            self.miss_sources[miss_count] = src;
            miss_count += 1;
        }

        // Batch-trace cache misses in 8-wide (AVX2) or 4-wide (SSE2/NEON) SIMD packets, with
        // intra-frame 2x2x2 deduplication so 64 mobs in one 4x4 pen only trace ~4 unique cells!
        let mut unique_count = 0usize;
        self.cell_rep_slot.fill(usize::MAX);

        for m in 0..miss_count {
            let src = self.miss_sources[m];
            let qx = floor_i32(src.x) >> 1;
            let qy = floor_i32(src.y) >> 1;
            let qz = floor_i32(src.z) >> 1;
            let force_refresh = (src.flags & SRC_FLAG_FORCE_REFRESH) != 0;
            let h = hash_coords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);

            if !cache_disabled && !force_refresh && self.cell_rep_slot[h] != usize::MAX {
                let rep_u = self.cell_rep_slot[h];
                let rep_s = self.unique_sources[rep_u];
                if (floor_i32(rep_s.x) >> 1) == qx
                    && (floor_i32(rep_s.y) >> 1) == qy
                    && (floor_i32(rep_s.z) >> 1) == qz
                {
                    self.dup_of[m] = rep_u;
                    cache_hits += 1;
                    continue;
                }
            }
            let u_idx = unique_count;
            self.unique_sources[u_idx] = src;
            self.dup_of[m] = u_idx;
            if !cache_disabled && !force_refresh {
                self.cell_rep_slot[h] = u_idx;
            }
            unique_count += 1;
            cache_misses += 1;
        }

        // Execute SIMD permeation batches over `unique_sources[0..unique_count]`
        let mut u = 0usize;
        if self.simd_tier == SIMD_RUST_AVX2 {
            while u < unique_count {
                let batch = (unique_count - u).min(8);
                let mut tx = [hdr.listener_x; 8];
                let mut ty = [hdr.listener_y; 8];
                let mut tz = [hdr.listener_z; 8];
                let mut mask = 0u8;
                for lane in 0..batch {
                    let s = self.unique_sources[u + lane];
                    tx[lane] = s.x;
                    ty[lane] = s.y;
                    tz[lane] = s.z;
                    mask |= 1u8 << lane;
                }
                let (gbb, ghf, dists) = trace_permeation_batch8(
                    &self.grid,
                    &self.lut,
                    hdr.listener_x,
                    hdr.listener_y,
                    hdr.listener_z,
                    tx,
                    ty,
                    tz,
                    mask,
                    max_blocks_perm,
                    perm_base,
                );
                for lane in 0..batch {
                    let s = self.unique_sources[u + lane];
                    self.unique_gain_bb[u + lane] = gbb[lane];
                    self.unique_gain_hf[u + lane] = ghf[lane];
                    self.unique_dir[u + lane] = self.compute_diffraction_direction(
                        &hdr,
                        s,
                        dists[lane],
                        gbb[lane],
                        max_blocks_perm,
                        perm_base,
                    );
                }
                u += batch;
            }
        } else {
            while u < unique_count {
                let batch = (unique_count - u).min(4);
                let mut tx = [hdr.listener_x; 4];
                let mut ty = [hdr.listener_y; 4];
                let mut tz = [hdr.listener_z; 4];
                let mut mask = 0u8;
                for lane in 0..batch {
                    let s = self.unique_sources[u + lane];
                    tx[lane] = s.x;
                    ty[lane] = s.y;
                    tz[lane] = s.z;
                    mask |= 1u8 << lane;
                }
                let (gbb, ghf, dists) = trace_permeation_batch4(
                    &self.grid,
                    &self.lut,
                    hdr.listener_x,
                    hdr.listener_y,
                    hdr.listener_z,
                    tx,
                    ty,
                    tz,
                    mask,
                    max_blocks_perm,
                    perm_base,
                );
                for lane in 0..batch {
                    let s = self.unique_sources[u + lane];
                    self.unique_gain_bb[u + lane] = gbb[lane];
                    self.unique_gain_hf[u + lane] = ghf[lane];
                    self.unique_dir[u + lane] = self.compute_diffraction_direction(
                        &hdr,
                        s,
                        dists[lane],
                        gbb[lane],
                        max_blocks_perm,
                        perm_base,
                    );
                }
                u += batch;
            }
        }

        // Populate 2x2x2 cache with newly traced unique cells
        if !cache_disabled {
            for u_idx in 0..unique_count {
                let s = self.unique_sources[u_idx];
                let qx = floor_i32(s.x) >> 1;
                let qy = floor_i32(s.y) >> 1;
                let qz = floor_i32(s.z) >> 1;
                let slot = hash_coords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);
                self.source_cache[slot] = SourceCacheEntry {
                    occupied: true,
                    qx,
                    qy,
                    qz,
                    world_epoch,
                    tick: hdr.tick_index,
                    listener_x: hdr.listener_x,
                    listener_y: hdr.listener_y,
                    listener_z: hdr.listener_z,
                    direct_gain: self.unique_gain_bb[u_idx],
                    direct_gain_hf: self.unique_gain_hf[u_idx],
                    dir_x: self.unique_dir[u_idx][0],
                    dir_y: self.unique_dir[u_idx][1],
                    dir_z: self.unique_dir[u_idx][2],
                };
            }
        }

        // Finalize outputs for all miss & intra-frame dedup entries
        for m in 0..miss_count {
            let out_idx = self.miss_indices[m];
            let s = self.miss_sources[m];
            let rep_u = self.dup_of[m];
            let dist = self.scratch_out[out_idx].local_enclosure; // stashed distance
            let max_dist = if s.max_dist.is_finite() && s.max_dist > 0.0 {
                s.max_dist
            } else {
                64.0
            };
            let gbb = self.unique_gain_bb[rep_u];
            let ghf = self.unique_gain_hf[rep_u];
            let d = self.unique_dir[rep_u];

            let local_enc = self.get_or_probe_local_enclosure(
                s,
                dist,
                max_dist,
                hdr.tick_index,
                local_ttl_ticks,
                world_epoch,
                reverb.listener_enclosure,
                cache_disabled,
            );
            let (sm_x, sm_y, sm_z) =
                self.smooth_direction(s.source_id, hdr.tick_index, d[0], d[1], d[2], slerp_rate);
            let (rev_g, rev_hf) = compute_hybrid_reverb_send(&hdr, &reverb, local_enc, gbb);

            self.scratch_out[out_idx] = SourceOut {
                source_id: s.source_id,
                direct_gain: gbb,
                direct_gain_hf: ghf,
                reverb_send_gain: rev_g,
                reverb_send_gain_hf: rev_hf,
                virtual_x: hdr.listener_x + sm_x * dist,
                virtual_y: hdr.listener_y + sm_y * dist,
                virtual_z: hdr.listener_z + sm_z * dist,
                local_enclosure: local_enc,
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
        let bounce_retain = hdr.bounce_energy_retain.clamp(0.1, 0.99);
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
                    let d = qmc_fibonacci_direction(i + lane, rays_per_tick, hdr.tick_index, hdr.rng_seed);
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
        world_epoch: u64,
        tick: u64,
        ttl_ticks: u64,
        lx: f32,
        ly: f32,
        lz: f32,
    ) -> Option<SourceCacheEntry> {
        let slot = hash_coords(qx, qy, qz, SOURCE_CACHE_SLOTS - 1);
        let e = self.source_cache[slot];
        if !e.occupied || e.qx != qx || e.qy != qy || e.qz != qz {
            return None;
        }
        if e.world_epoch != world_epoch {
            return None;
        }
        if tick.saturating_sub(e.tick) > ttl_ticks {
            return None;
        }
        let mdx = lx - e.listener_x;
        let mdy = ly - e.listener_y;
        let mdz = lz - e.listener_z;
        if mdx * mdx + mdy * mdy + mdz * mdz > 0.25 {
            return None;
        }
        Some(e)
    }

    #[allow(clippy::too_many_arguments)]
    fn get_or_probe_local_enclosure(
        &mut self,
        src: SourceIn,
        dist: f32,
        max_dist: f32,
        tick: u64,
        ttl_ticks: u64,
        world_epoch: u64,
        listener_enclosure: f32,
        cache_disabled: bool,
    ) -> f32 {
        // Distance LOD or explicit skip flag
        if (src.flags & SRC_FLAG_SKIP_LOCAL_PROBE) != 0 || dist > max_dist * 0.65 {
            return listener_enclosure;
        }
        let cx = floor_i32(src.x) >> 2;
        let cy = floor_i32(src.y) >> 2;
        let cz = floor_i32(src.z) >> 2;
        let slot = hash_coords(cx, cy, cz, LOCAL_PROBE_SLOTS - 1);

        if !cache_disabled {
            let e = self.local_probe_cache[slot];
            if e.occupied
                && e.cx == cx
                && e.cy == cy
                && e.cz == cz
                && e.world_epoch == world_epoch
                && tick.saturating_sub(e.tick) <= ttl_ticks
            {
                return e.local_enclosure;
            }
        }

        // Probe from 4x4x4 cell center with 8 short rays (16 blocks)
        let px = (cx << 2) as f32 + 2.0;
        let py = (cy << 2) as f32 + 2.0;
        let pz = (cz << 2) as f32 + 2.0;
        let mut enclosed_sum = 0.0f32;
        for dir in PROBE_DIRS.iter() {
            let hit = trace_first_hit(
                &self.grid,
                &self.lut,
                px,
                py,
                pz,
                dir[0],
                dir[1],
                dir[2],
                16.0,
            );
            if hit.hit {
                let prox = 1.0 - (hit.dist / 16.0) * 0.4;
                enclosed_sum += prox * (0.4 + 0.6 * hit.reflectivity_bb);
            }
        }
        let local_enc = (enclosed_sum / 8.0).clamp(0.0, 1.0);

        if !cache_disabled {
            self.local_probe_cache[slot] = LocalProbeEntry {
                occupied: true,
                cx,
                cy,
                cz,
                world_epoch,
                tick,
                local_enclosure: local_enc,
            };
        }
        local_enc
    }

    /// Computes stabilized virtual direction via energy-weighted vector sum of direct path and
    /// 4 orthogonal diffraction/portal probes around obstacles when the direct path is occluded.
    fn compute_diffraction_direction(
        &self,
        hdr: &FrameInHeader,
        src: SourceIn,
        dist: f32,
        direct_gain: f32,
        max_blocks_perm: f32,
        perm_base: f32,
    ) -> [f32; 3] {
        let dx = src.x - hdr.listener_x;
        let dy = src.y - hdr.listener_y;
        let dz = src.z - hdr.listener_z;
        if dist < 1.0e-4 {
            return [0.0, 0.0, 1.0];
        }
        let udx = dx / dist;
        let udy = dy / dist;
        let udz = dz / dist;

        let max_dist = if src.max_dist.is_finite() && src.max_dist > 0.0 {
            src.max_dist
        } else {
            64.0
        };
        // Clear line-of-sight or distant LOD -> direct direction without extra portal probes
        if direct_gain >= 0.85 || dist > max_dist * 0.65 || dist < 1.5 {
            return [udx, udy, udz];
        }

        // Build orthonormal horizontal basis perpendicular to (udx, udy, udz)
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
        let mid_x = hdr.listener_x + dx * 0.5;
        let mid_y = hdr.listener_y + dy * 0.5;
        let mid_z = hdr.listener_z + dz * 0.5;

        let portals = [
            [mid_x + rx * probe_offset, mid_y, mid_z + rz * probe_offset],
            [mid_x - rx * probe_offset, mid_y, mid_z - rz * probe_offset],
            [mid_x, mid_y + probe_offset.min(2.5), mid_z],
            [mid_x, mid_y - probe_offset.min(2.0), mid_z],
        ];

        let mut wx = udx * (direct_gain + 0.05);
        let mut wy = udy * (direct_gain + 0.05);
        let mut wz = udz * (direct_gain + 0.05);
        let ln_base = perm_base.clamp(1.0e-4, 1.0).ln();

        for p in portals.iter() {
            let l2p_x = p[0] - hdr.listener_x;
            let l2p_y = p[1] - hdr.listener_y;
            let l2p_z = p[2] - hdr.listener_z;
            let d1 = (l2p_x * l2p_x + l2p_y * l2p_y + l2p_z * l2p_z).sqrt();
            if d1 < 0.25 {
                continue;
            }
            let r1 = trace_permeation_ray(
                &self.grid,
                &self.lut,
                hdr.listener_x,
                hdr.listener_y,
                hdr.listener_z,
                l2p_x / d1,
                l2p_y / d1,
                l2p_z / d1,
                d1,
                max_blocks_perm,
            );
            if r1.absorption_broadband >= max_blocks_perm {
                continue;
            }

            let p2s_x = src.x - p[0];
            let p2s_y = src.y - p[1];
            let p2s_z = src.z - p[2];
            let d2 = (p2s_x * p2s_x + p2s_y * p2s_y + p2s_z * p2s_z).sqrt();
            if d2 < 0.25 {
                continue;
            }
            let r2 = trace_permeation_ray(
                &self.grid,
                &self.lut,
                p[0],
                p[1],
                p[2],
                p2s_x / d2,
                p2s_y / d2,
                p2s_z / d2,
                d2,
                max_blocks_perm - r1.absorption_broadband,
            );

            let total_abs = r1.absorption_broadband + r2.absorption_broadband;
            let path_penalty = (dist / (d1 + d2)).clamp(0.25, 1.0);
            let energy = (total_abs * ln_base).exp() * path_penalty * 0.75;
            wx += (l2p_x / d1) * energy;
            wy += (l2p_y / d1) * energy;
            wz += (l2p_z / d1) * energy;
        }

        let wlen = (wx * wx + wy * wy + wz * wz).sqrt();
        if wlen > 1.0e-5 {
            [wx / wlen, wy / wlen, wz / wlen]
        } else {
            [udx, udy, udz]
        }
    }

    /// Spherical linear interpolation (slerp) / angular rate clamping per `source_id` so walking
    /// past a doorway never snaps audio harshly from ear to ear.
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
                // Nearly opposite: linear step + normalize
                let bx = prev.dir_x + (tx - prev.dir_x) * slerp_rate;
                let by = prev.dir_y + (ty - prev.dir_y) * slerp_rate;
                let bz = prev.dir_z + (tz - prev.dir_z) * slerp_rate;
                let len = (bx * bx + by * by + bz * bz).sqrt().max(1.0e-6);
                (bx / len, by / len, bz / len)
            } else {
                // True slerp with angular velocity cap (<= 0.45 rad/tick scaled by slerp_rate)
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

#[inline(always)]
fn compute_hybrid_reverb_send(
    hdr: &FrameInHeader,
    reverb: &ReverbParams,
    local_enclosure: f32,
    direct_gain: f32,
) -> (f32, f32) {
    let hybrid_enclosure = (0.55 * reverb.listener_enclosure + 0.45 * local_enclosure).clamp(0.0, 1.0);
    // Occluded sound retains more indirect/reverb tail relative to muffled direct path
    let wet_boost = 0.65 + 0.35 * (1.0 - direct_gain);
    let send_gain = (reverb.gain.max(0.08 * hybrid_enclosure) * (0.4 + 0.6 * hybrid_enclosure) * wet_boost)
        .clamp(0.0, hdr.max_overall_gain.clamp(0.0, 1.0));
    let send_hf = (reverb.gain_hf * hdr.send_filter_hf_reduction.clamp(0.05, 1.0) * (0.35 + 0.65 * direct_gain))
        .clamp(0.05, 1.0);
    (send_gain, send_hf)
}
