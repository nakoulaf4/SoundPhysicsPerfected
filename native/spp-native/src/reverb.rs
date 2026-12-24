//! QMC R2 Fibonacci sphere sampling, adaptive EMA room smoothing, and OpenAL Soft EFX EAXReverb
//! parameter computation. Exact formulas are mirrored identically in JavaAcousticEngine.java.

use crate::protocol::{FrameInHeader, ReverbParams, LISTENER_FLAG_UNDERWATER};
use crate::simd_rays::RoomMetricsSample;

// Plastic constant (2D R2 quasirandom sequence)
const R2_A1: f64 = 0.754_877_666_246_692_7;
const R2_A2: f64 = 0.569_840_290_998_053_2;

#[inline(always)]
fn golden_ratio() -> f64 {
    (1.0 + 5.0_f64.sqrt()) * 0.5
}

#[inline(always)]
fn fract(x: f64) -> f64 {
    x - x.floor()
}

/// Generates ray `i` of `n` on a Fibonacci sphere rotated by the deterministic R2 QMC sequence
/// indexed by `(tick_index, rng_seed)`.
pub fn qmc_fibonacci_direction(i: u32, n: u32, tick_index: u64, rng_seed: u64) -> [f32; 3] {
    let n_f = (n.max(1)) as f64;
    let seed_u = ((rng_seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) >> 40) as f64) / 16_777_216.0;
    let seed_v = ((rng_seed.wrapping_mul(0xBF58_476D_1CE4_E5B9) >> 40) as f64) / 16_777_216.0;

    let step = (tick_index & 0xFFFF_FFFF) as f64;
    let u_rot = fract(seed_u + step * R2_A1);
    let v_jit = fract(seed_v + step * R2_A2);

    let y_idx = (i as f64 + 0.5 + (v_jit - 0.5) * 0.5).clamp(0.01, n_f - 0.01);
    let cos_phi = (1.0 - 2.0 * y_idx / n_f).clamp(-1.0, 1.0);
    let sin_phi = (1.0 - cos_phi * cos_phi).max(0.0).sqrt();
    let theta = 2.0 * std::f64::consts::PI * ((i as f64) / golden_ratio() + u_rot);

    let x = (sin_phi * theta.cos()) as f32;
    let y = cos_phi as f32;
    let z = (sin_phi * theta.sin()) as f32;
    let len = (x * x + y * y + z * z).sqrt().max(1.0e-6);
    [x / len, y / len, z / len]
}

#[derive(Clone, Debug)]
pub struct RoomEmaState {
    pub initialized: bool,
    pub mean_free_path: f32,
    pub sky_ratio: f32,
    pub avg_absorption: f32,
    pub early_ratio: f32,
    pub late_strength: f32,
    pub last_listener_x: f32,
    pub last_listener_y: f32,
    pub last_listener_z: f32,
}

impl Default for RoomEmaState {
    fn default() -> Self {
        Self {
            initialized: false,
            mean_free_path: 12.0,
            sky_ratio: 1.0,
            avg_absorption: 0.2,
            early_ratio: 0.0,
            late_strength: 0.0,
            last_listener_x: 0.0,
            last_listener_y: 0.0,
            last_listener_z: 0.0,
        }
    }
}

impl RoomEmaState {
    pub fn reset(&mut self) {
        *self = Self::default();
    }

    pub fn update_and_compute_reverb(
        &mut self,
        hdr: &FrameInHeader,
        sample: &RoomMetricsSample,
        reset_ema: bool,
        disable_amortization: bool,
    ) -> ReverbParams {
        let total_rays = (sample.hit_count + sample.sky_count).max(1) as f32;
        let inst_sky_ratio = (sample.sky_count as f32 / total_rays).clamp(0.0, 1.0);
        let inst_mfp = if sample.path_count > 0 {
            (sample.path_dist_sum / sample.path_count as f32).clamp(0.5, hdr.max_ray_dist.max(16.0))
        } else {
            hdr.max_ray_dist.max(16.0)
        };
        let inst_abs = if sample.absorption_weight_sum > 1.0e-5 {
            (sample.absorption_sum / sample.absorption_weight_sum).clamp(0.02, 0.95)
        } else {
            0.25
        };
        let total_energy = sample.early_energy + sample.late_energy;
        let inst_early_ratio = if total_energy > 1.0e-5 {
            (sample.early_energy / total_energy).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let inst_late_strength = (sample.late_energy / total_rays).clamp(0.0, 1.0);

        let alpha = if !self.initialized || reset_ema || disable_amortization {
            1.0
        } else {
            let mdx = hdr.listener_x - self.last_listener_x;
            let mdy = hdr.listener_y - self.last_listener_y;
            let mdz = hdr.listener_z - self.last_listener_z;
            let move_dist = (mdx * mdx + mdy * mdy + mdz * mdz).sqrt();
            let base = hdr.ema_alpha.clamp(0.05, 1.0);
            (base + move_dist * 0.35).clamp(base, 0.90)
        };

        self.mean_free_path = lerp(self.mean_free_path, inst_mfp, alpha);
        self.sky_ratio = lerp(self.sky_ratio, inst_sky_ratio, alpha);
        self.avg_absorption = lerp(self.avg_absorption, inst_abs, alpha);
        self.early_ratio = lerp(self.early_ratio, inst_early_ratio, alpha);
        self.late_strength = lerp(self.late_strength, inst_late_strength, alpha);
        self.last_listener_x = hdr.listener_x;
        self.last_listener_y = hdr.listener_y;
        self.last_listener_z = hdr.listener_z;
        self.initialized = true;

        compute_eax_reverb(hdr, self)
    }
}

#[inline(always)]
fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

pub fn compute_eax_reverb(hdr: &FrameInHeader, ema: &RoomEmaState) -> ReverbParams {
    let underwater = (hdr.listener_flags & LISTENER_FLAG_UNDERWATER) != 0;
    let sky = ema.sky_ratio.clamp(0.0, 1.0);
    let mfp = ema.mean_free_path.clamp(0.5, 200.0);
    let abs = ema.avg_absorption.clamp(0.02, 0.95);
    let sound_speed = hdr.sound_speed.clamp(100.0, 1500.0);
    let sabine = hdr.rt60_sabine_constant.clamp(0.05, 0.5);

    let is_indoors = sky < 0.35;
    let raw_enclosure = if is_indoors {
        (1.0 - sky) * hdr.indoor_bias.clamp(0.1, 4.0) * 0.5
    } else {
        (1.0 - sky) * hdr.outdoor_bias.clamp(0.0, 4.0)
    };
    let enclosure = if underwater {
        raw_enclosure.max(0.75).clamp(0.0, 1.0)
    } else {
        raw_enclosure.clamp(0.0, 1.0)
    };
    let openness = 1.0 - enclosure;

    // Eyring-Sabine RT60 using mean free path: for convex room MFP = 4V / S -> V / S = MFP / 4
    // RT60 = sabine * (4V / S) / (-4 * ln(1 - alpha)) ~ sabine * mfp / max(abs, 0.05)
    let room_radius = (mfp * 0.75).clamp(1.0, 100.0);
    let eyring_denom = (-((1.0 - abs).max(0.05)).ln()).max(0.05);
    let raw_rt60 = (sabine * mfp / eyring_denom).clamp(0.1, 8.0);

    // Small room scaling (preserves SPP's intimate small room feel)
    let room_size_scale = if room_radius < 1.5 {
        0.15
    } else if room_radius < 4.0 {
        0.40
    } else if room_radius < 12.0 {
        0.75
    } else {
        1.0
    };

    let decay_time = if underwater {
        (raw_rt60 * 0.65).clamp(0.15, 2.5)
    } else {
        (raw_rt60 * enclosure * (0.4 + 0.6 * room_size_scale)).clamp(0.1, 8.0)
    };

    let air_abs = (1.0 - mfp * hdr.air_absorption_rate.clamp(0.0, 0.05)).clamp(0.1, 1.0);
    let decay_hf_ratio = if underwater {
        0.18
    } else {
        ((1.0 - abs * 0.85) * air_abs * (0.35 + 0.65 * enclosure)).clamp(0.1, 2.0)
    };
    let decay_lf_ratio = (decay_hf_ratio * 1.2).clamp(0.1, 2.0);

    let reflections_delay = (room_radius / sound_speed).clamp(0.001, 0.1);
    let late_reverb_delay = (reflections_delay * 1.5 + mfp / sound_speed).clamp(0.005, 0.1);

    let intensity = hdr.global_reverb_intensity.clamp(0.0, 10.0);
    let reflections_gain = (ema.early_ratio * enclosure * room_size_scale * intensity * 0.65).clamp(0.0, 3.0);
    let late_reverb_gain = ((0.25 + ema.late_strength) * enclosure * room_size_scale * intensity * 0.85).clamp(0.0, 10.0);

    let max_gain = hdr.max_overall_gain.clamp(0.0, 1.0);
    let gain = (enclosure * room_size_scale * (0.12 + 0.42 * (1.0 - sky)) * intensity * 0.5)
        .clamp(0.0, max_gain);
    let gain_hf = if underwater {
        0.15
    } else {
        ((1.0 - abs * 0.75) * air_abs * (0.25 + 0.75 * enclosure)).clamp(0.1, 1.0)
    };
    let gain_lf = (1.0 - abs * 0.35).clamp(0.1, 1.0);

    let density = lerp(0.3, 1.0, enclosure * (1.0 - room_radius / 100.0).clamp(0.0, 1.0)).clamp(0.1, 1.0);
    let diffusion = lerp(0.3, 0.95, enclosure * (0.5 + 0.5 * (1.0 - ema.early_ratio))).clamp(0.1, 1.0);

    let air_absorption_gain_hf = (air_abs * enclosure + openness * 0.96).clamp(0.892, 1.0);
    let room_rolloff_factor = ((1.0 - enclosure) * (room_radius / 50.0)).clamp(0.0, 1.0);
    let echo_time = (room_radius * 0.004).clamp(0.075, 0.25);
    let echo_depth = (density * enclosure * 0.15).clamp(0.0, 1.0);
    let modulation_time = (room_radius * 0.015).clamp(0.04, 4.0);
    let modulation_depth = if underwater { 0.35 } else { (enclosure * 0.08).clamp(0.0, 1.0) };
    let hf_reference = (5000.0 - room_radius * 20.0).clamp(1000.0, 20000.0);
    let lf_reference = (250.0 - room_radius * 2.0).clamp(20.0, 1000.0);

    ReverbParams {
        decay_time,
        decay_hf_ratio,
        decay_lf_ratio,
        density,
        diffusion,
        gain,
        gain_hf,
        gain_lf,
        reflections_gain,
        reflections_delay,
        late_reverb_gain,
        late_reverb_delay,
        air_absorption_gain_hf,
        room_rolloff_factor,
        echo_time,
        echo_depth,
        modulation_time,
        modulation_depth,
        hf_reference,
        lf_reference,
        sky_ratio: sky,
        mean_free_path: mfp,
        avg_absorption: abs,
        listener_enclosure: enclosure,
    }
}
