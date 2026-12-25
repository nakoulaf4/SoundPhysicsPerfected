//! Binary Little-Endian ABI v2 matching `AcousticProtocol.java` byte-for-byte.

pub const ABI_VERSION: u32 = 2;
pub const MAX_SOURCES: usize = 512;

pub const MATERIAL_LUT_BYTES: usize = 256;
pub const SECTION_VOXELS_BYTES: usize = 8192;
pub const SECTION_BATCH_HEADER_BYTES: usize = 24;
pub const SECTION_BATCH_STRIDE: usize = SECTION_BATCH_HEADER_BYTES + SECTION_VOXELS_BYTES;
pub const BLOCK_DELTA_STRIDE: usize = 16;

pub const FRAME_IN_HEADER_BYTES: usize = 128;
pub const SOURCE_IN_STRIDE: usize = 32;
pub const FRAME_OUT_HEADER_BYTES: usize = 128;
pub const SOURCE_OUT_STRIDE: usize = 72;

pub const LISTENER_FLAG_UNDERWATER: u32 = 1;
pub const LISTENER_FLAG_PERMEATION: u32 = 1 << 1;
pub const LISTENER_FLAG_REVERB: u32 = 1 << 2;
pub const LISTENER_FLAG_RESET_EMA: u32 = 1 << 3;

pub const ENGINE_FLAG_DISABLE_AMORTIZATION: u32 = 1;
pub const ENGINE_FLAG_DISABLE_CACHE: u32 = 1 << 1;
pub const ENGINE_FLAG_STRICT_OCCLUSION: u32 = 1 << 2;
pub const ENGINE_FLAG_DISABLE_DIRECTION_EVAL: u32 = 1 << 3;
pub const ENGINE_FLAG_SKIP_LISTENER_PASS: u32 = 1 << 4;

pub const SRC_FLAG_SKIP_LOCAL_PROBE: u32 = 1;
pub const SRC_FLAG_VOICECHAT: u32 = 1 << 1;
pub const SRC_FLAG_FORCE_REFRESH: u32 = 1 << 2;
pub const SRC_FLAG_BLOCK_SOUND: u32 = 1 << 3;
pub const SRC_FLAG_NO_REDIRECT: u32 = 1 << 4;
pub const SRC_FLAG_REDIRECT_NON_OCCLUDED: u32 = 1 << 5;

pub const SRC_OUT_FLAG_REDIRECTED: u32 = 1;
pub const SRC_OUT_FLAG_UNDERWATER: u32 = 1 << 1;

pub const STATUS_OK: u32 = 0;
pub const STATUS_ERR_INVALID_HANDLE: u32 = 1;
pub const STATUS_ERR_ABI_MISMATCH: u32 = 2;
pub const STATUS_ERR_BUFFER_TOO_SMALL: u32 = 3;
pub const STATUS_ERR_INVALID_INPUT: u32 = 4;
pub const STATUS_ERR_INTERNAL_PANIC: u32 = 5;

pub const SIMD_JAVA_FALLBACK: u32 = 0;
pub const SIMD_RUST_SCALAR: u32 = 1;
pub const SIMD_RUST_4WIDE: u32 = 2;
pub const SIMD_RUST_AVX2: u32 = 3;

#[derive(Clone, Copy, Debug)]
pub struct FrameInHeader {
    pub abi_version: u32,
    pub source_count: u32,
    pub tick_index: u64,
    pub listener_x: f32,
    pub listener_y: f32,
    pub listener_z: f32,
    pub listener_flags: u32,
    pub look_x: f32,
    pub look_y: f32,
    pub look_z: f32,
    pub max_ray_dist: f32,
    pub rays_per_tick: u32,
    pub max_bounces: u32,
    pub block_absorption: f32,
    pub occlusion_variation: f32,
    pub max_occlusion: f32,
    pub ema_alpha: f32,
    pub cache_ttl_ticks: f32,
    pub reverb_distance: f32,
    pub global_reverb_intensity: f32,
    pub reverb_attenuation_dist: f32,
    pub underwater_filter: f32,
    pub non_full_occlusion_factor: f32,
    pub sound_speed: f32,
    pub rt60_sabine_constant: f32,
    pub source_rays: u32,
    pub source_bounces: u32,
    pub rng_seed: u64,
    pub direction_slerp_rate: f32,
    pub reserved_flags: u32,
}

#[derive(Clone, Copy, Debug)]
pub struct SourceIn {
    pub source_id: u64,
    pub x: f32,
    pub y: f32,
    pub z: f32,
    pub max_dist: f32,
    pub flags: u32,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct ReverbParams {
    pub decay_time: f32,
    pub decay_hf_ratio: f32,
    pub decay_lf_ratio: f32,
    pub density: f32,
    pub diffusion: f32,
    pub gain: f32,
    pub gain_hf: f32,
    pub gain_lf: f32,
    pub reflections_gain: f32,
    pub reflections_delay: f32,
    pub late_reverb_gain: f32,
    pub late_reverb_delay: f32,
    pub air_absorption_gain_hf: f32,
    pub room_rolloff_factor: f32,
    pub echo_time: f32,
    pub echo_depth: f32,
    pub modulation_time: f32,
    pub modulation_depth: f32,
    pub hf_reference: f32,
    pub lf_reference: f32,
    pub sky_ratio: f32,
    pub mean_free_path: f32,
    pub avg_absorption: f32,
    pub listener_enclosure: f32,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct SourceOut {
    pub source_id: u64,
    pub direct_gain: f32,
    pub direct_gain_hf: f32,
    pub send_gain: [f32; 4],
    pub send_cutoff: [f32; 4],
    pub virtual_x: f32,
    pub virtual_y: f32,
    pub virtual_z: f32,
    pub occlusion: f32,
    pub shared_airspace: f32,
    pub flags_out: u32,
}

#[inline(always)]
pub fn r_u32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

#[inline(always)]
pub fn r_i32(b: &[u8], off: usize) -> i32 {
    i32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

#[inline(always)]
pub fn r_u16(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([b[off], b[off + 1]])
}

#[inline(always)]
pub fn r_u64(b: &[u8], off: usize) -> u64 {
    u64::from_le_bytes([
        b[off],
        b[off + 1],
        b[off + 2],
        b[off + 3],
        b[off + 4],
        b[off + 5],
        b[off + 6],
        b[off + 7],
    ])
}

#[inline(always)]
pub fn r_f32(b: &[u8], off: usize) -> f32 {
    f32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

#[inline(always)]
pub fn w_u32(b: &mut [u8], off: usize, v: u32) {
    b[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

#[inline(always)]
pub fn w_u64(b: &mut [u8], off: usize, v: u64) {
    b[off..off + 8].copy_from_slice(&v.to_le_bytes());
}

#[inline(always)]
pub fn w_f32(b: &mut [u8], off: usize, v: f32) {
    b[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

impl FrameInHeader {
    pub fn parse(bytes: &[u8]) -> Result<Self, u32> {
        if bytes.len() < FRAME_IN_HEADER_BYTES {
            return Err(STATUS_ERR_BUFFER_TOO_SMALL);
        }
        let abi_version = r_u32(bytes, 0);
        if abi_version != ABI_VERSION {
            return Err(STATUS_ERR_ABI_MISMATCH);
        }
        Ok(Self {
            abi_version,
            source_count: r_u32(bytes, 4),
            tick_index: r_u64(bytes, 8),
            listener_x: r_f32(bytes, 16),
            listener_y: r_f32(bytes, 20),
            listener_z: r_f32(bytes, 24),
            listener_flags: r_u32(bytes, 28),
            look_x: r_f32(bytes, 32),
            look_y: r_f32(bytes, 36),
            look_z: r_f32(bytes, 40),
            max_ray_dist: r_f32(bytes, 44),
            rays_per_tick: r_u32(bytes, 48),
            max_bounces: r_u32(bytes, 52),
            block_absorption: r_f32(bytes, 56),
            occlusion_variation: r_f32(bytes, 60),
            max_occlusion: r_f32(bytes, 64),
            ema_alpha: r_f32(bytes, 68),
            cache_ttl_ticks: r_f32(bytes, 72),
            reverb_distance: r_f32(bytes, 76),
            global_reverb_intensity: r_f32(bytes, 80),
            reverb_attenuation_dist: r_f32(bytes, 84),
            underwater_filter: r_f32(bytes, 88),
            non_full_occlusion_factor: r_f32(bytes, 92),
            sound_speed: r_f32(bytes, 96),
            rt60_sabine_constant: r_f32(bytes, 100),
            source_rays: r_u32(bytes, 104),
            source_bounces: r_u32(bytes, 108),
            rng_seed: r_u64(bytes, 112),
            direction_slerp_rate: r_f32(bytes, 120),
            reserved_flags: r_u32(bytes, 124),
        })
    }
}

impl SourceIn {
    #[inline(always)]
    pub fn parse_at(bytes: &[u8], index: usize) -> Self {
        let off = FRAME_IN_HEADER_BYTES + index * SOURCE_IN_STRIDE;
        Self {
            source_id: r_u64(bytes, off),
            x: r_f32(bytes, off + 8),
            y: r_f32(bytes, off + 12),
            z: r_f32(bytes, off + 16),
            max_dist: r_f32(bytes, off + 20),
            flags: r_u32(bytes, off + 24),
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn write_frame_out_header(
    out: &mut [u8],
    status_code: u32,
    processed_sources: u32,
    loaded_sections: u32,
    cache_hits: u32,
    cache_misses: u32,
    simd_tier: u32,
    last_tick_nanos: u32,
    reverb: &ReverbParams,
) {
    if out.len() < FRAME_OUT_HEADER_BYTES {
        return;
    }
    w_u32(out, 0, ABI_VERSION);
    w_u32(out, 4, status_code);
    w_u32(out, 8, processed_sources);
    w_u32(out, 12, loaded_sections);
    w_u32(out, 16, cache_hits);
    w_u32(out, 20, cache_misses);
    w_u32(out, 24, simd_tier);
    w_u32(out, 28, last_tick_nanos);

    w_f32(out, 32, reverb.decay_time);
    w_f32(out, 36, reverb.decay_hf_ratio);
    w_f32(out, 40, reverb.decay_lf_ratio);
    w_f32(out, 44, reverb.density);
    w_f32(out, 48, reverb.diffusion);
    w_f32(out, 52, reverb.gain);
    w_f32(out, 56, reverb.gain_hf);
    w_f32(out, 60, reverb.gain_lf);
    w_f32(out, 64, reverb.reflections_gain);
    w_f32(out, 68, reverb.reflections_delay);
    w_f32(out, 72, reverb.late_reverb_gain);
    w_f32(out, 76, reverb.late_reverb_delay);
    w_f32(out, 80, reverb.air_absorption_gain_hf);
    w_f32(out, 84, reverb.room_rolloff_factor);
    w_f32(out, 88, reverb.echo_time);
    w_f32(out, 92, reverb.echo_depth);
    w_f32(out, 96, reverb.modulation_time);
    w_f32(out, 100, reverb.modulation_depth);
    w_f32(out, 104, reverb.hf_reference);
    w_f32(out, 108, reverb.lf_reference);
    w_f32(out, 112, reverb.sky_ratio);
    w_f32(out, 116, reverb.mean_free_path);
    w_f32(out, 120, reverb.avg_absorption);
    w_f32(out, 124, reverb.listener_enclosure);
}

#[inline(always)]
pub fn write_source_out(out: &mut [u8], index: usize, s: &SourceOut) {
    let off = FRAME_OUT_HEADER_BYTES + index * SOURCE_OUT_STRIDE;
    w_u64(out, off, s.source_id);
    w_f32(out, off + 8, s.direct_gain);
    w_f32(out, off + 12, s.direct_gain_hf);
    w_f32(out, off + 16, s.send_gain[0]);
    w_f32(out, off + 20, s.send_gain[1]);
    w_f32(out, off + 24, s.send_gain[2]);
    w_f32(out, off + 28, s.send_gain[3]);
    w_f32(out, off + 32, s.send_cutoff[0]);
    w_f32(out, off + 36, s.send_cutoff[1]);
    w_f32(out, off + 40, s.send_cutoff[2]);
    w_f32(out, off + 44, s.send_cutoff[3]);
    w_f32(out, off + 48, s.virtual_x);
    w_f32(out, off + 52, s.virtual_y);
    w_f32(out, off + 56, s.virtual_z);
    w_f32(out, off + 60, s.occlusion);
    w_f32(out, off + 64, s.shared_airspace);
    w_u32(out, off + 68, s.flags_out);
}
