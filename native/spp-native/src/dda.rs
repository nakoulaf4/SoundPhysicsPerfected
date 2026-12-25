//! Two-level hierarchical analytic 3D Amanatides-Woo DDA:
//!   Level 1: 16x16x16 AcousticSection empty skip (`macro_mask == 0` or unloaded) -> up to 16 blocks / step
//!   Level 2: 4x4x4 macro-cell empty skip (`(macro_mask & (1 << bit)) == 0`) -> up to 4 blocks / step
//!   Level 3: exact per-voxel analytic DDA with analytic AABB intersection for BottomSlab / TopSlab.

use crate::voxel::{
    absorption_idx, is_reflective, is_solid_occluder, reflectivity_idx, shape_class, MaterialLut,
    SHAPE_BOTTOM_SLAB, SHAPE_FLUID, SHAPE_FULL_CUBE, SHAPE_PARTIAL, SHAPE_THIN_PANE,
    SHAPE_TOP_SLAB,
};
use crate::world::ToroidalGrid;

pub const EPS_STEP: f32 = 1.0e-4;
pub const MAX_DDA_STEPS: u32 = 512;
pub const THIN_PANE_FACTOR: f32 = 0.35;
pub const PARTIAL_BLOCK_FACTOR: f32 = 0.55;

#[derive(Clone, Copy, Debug, Default)]
pub struct PermeationResult {
    pub absorption_broadband: f32,
    pub absorption_hf: f32,
    pub hit_any: bool,
}

#[derive(Clone, Copy, Debug, Default)]
pub struct RayHit {
    pub hit: bool,
    pub dist: f32,
    pub hit_x: f32,
    pub hit_y: f32,
    pub hit_z: f32,
    pub hit_vx: i32,
    pub hit_vy: i32,
    pub hit_vz: i32,
    pub normal_x: f32,
    pub normal_y: f32,
    pub normal_z: f32,
    pub packed_voxel: u16,
    pub reflectivity_bb: f32,
    pub reflectivity_hf: f32,
    pub absorption_bb: f32,
}

#[inline(always)]
fn safe_inv(d: f32) -> f32 {
    if d.abs() > 1.0e-8 {
        1.0 / d
    } else {
        f32::INFINITY
    }
}

/// Exact exit distance `t` for a ray `(ox, oy, oz) + t * (dx, dy, dz)` leaving an axis-aligned box
/// `[min_x, max_x] x [min_y, max_y] x [min_z, max_z]`.
#[inline(always)]
#[allow(clippy::too_many_arguments)]
fn box_exit_t(
    ox: f32,
    oy: f32,
    oz: f32,
    inv_dx: f32,
    inv_dy: f32,
    inv_dz: f32,
    step_x: i32,
    step_y: i32,
    step_z: i32,
    min_x: f32,
    max_x: f32,
    min_y: f32,
    max_y: f32,
    min_z: f32,
    max_z: f32,
) -> f32 {
    let tx = if step_x > 0 {
        (max_x - ox) * inv_dx
    } else if step_x < 0 {
        (min_x - ox) * inv_dx
    } else {
        f32::INFINITY
    };
    let ty = if step_y > 0 {
        (max_y - oy) * inv_dy
    } else if step_y < 0 {
        (min_y - oy) * inv_dy
    } else {
        f32::INFINITY
    };
    let tz = if step_z > 0 {
        (max_z - oz) * inv_dz
    } else if step_z < 0 {
        (min_z - oz) * inv_dz
    } else {
        f32::INFINITY
    };
    tx.min(ty).min(tz)
}

/// Analytic ray-AABB slab intersection clipped to `[t_min_clip, t_max_clip]`.
/// Returns `Some((t_enter, t_exit, nx, ny, nz))` where `(nx, ny, nz)` is the entry face normal.
#[inline(always)]
#[allow(clippy::too_many_arguments)]
pub fn intersect_aabb_clipped(
    ox: f32,
    oy: f32,
    oz: f32,
    inv_dx: f32,
    inv_dy: f32,
    inv_dz: f32,
    min_x: f32,
    max_x: f32,
    min_y: f32,
    max_y: f32,
    min_z: f32,
    max_z: f32,
    t_min_clip: f32,
    t_max_clip: f32,
) -> Option<(f32, f32, f32, f32, f32)> {
    let mut t_enter = t_min_clip;
    let mut t_exit = t_max_clip;
    let mut nx = 0.0f32;
    let mut ny = 0.0f32;
    let mut nz = 0.0f32;

    // X slab
    if inv_dx.is_finite() {
        let t1 = (min_x - ox) * inv_dx;
        let t2 = (max_x - ox) * inv_dx;
        let (tmin, tmax, face_n) = if t1 <= t2 { (t1, t2, -1.0) } else { (t2, t1, 1.0) };
        if tmin > t_enter {
            t_enter = tmin;
            nx = face_n;
            ny = 0.0;
            nz = 0.0;
        }
        if tmax < t_exit {
            t_exit = tmax;
        }
        if t_enter > t_exit {
            return None;
        }
    } else if ox < min_x || ox > max_x {
        return None;
    }

    // Y slab
    if inv_dy.is_finite() {
        let t1 = (min_y - oy) * inv_dy;
        let t2 = (max_y - oy) * inv_dy;
        let (tmin, tmax, face_n) = if t1 <= t2 { (t1, t2, -1.0) } else { (t2, t1, 1.0) };
        if tmin > t_enter {
            t_enter = tmin;
            nx = 0.0;
            ny = face_n;
            nz = 0.0;
        }
        if tmax < t_exit {
            t_exit = tmax;
        }
        if t_enter > t_exit {
            return None;
        }
    } else if oy < min_y || oy > max_y {
        return None;
    }

    // Z slab
    if inv_dz.is_finite() {
        let t1 = (min_z - oz) * inv_dz;
        let t2 = (max_z - oz) * inv_dz;
        let (tmin, tmax, face_n) = if t1 <= t2 { (t1, t2, -1.0) } else { (t2, t1, 1.0) };
        if tmin > t_enter {
            t_enter = tmin;
            nx = 0.0;
            ny = 0.0;
            nz = face_n;
        }
        if tmax < t_exit {
            t_exit = tmax;
        }
        if t_enter > t_exit {
            return None;
        }
    } else if oz < min_z || oz > max_z {
        return None;
    }

    if t_exit > t_enter {
        Some((t_enter, t_exit, nx, ny, nz))
    } else {
        None
    }
}

#[inline(always)]
fn floor_clamped_i32(v: f32) -> i32 {
    if !v.is_finite() {
        return 0;
    }
    v.floor().clamp(-30_000_000.0, 30_000_000.0) as i32
}

/// Analytic 2-level hierarchical DDA computing broadband & HF permeation along a direct segment
/// from `(ox, oy, oz)` in unit direction `(dx, dy, dz)` up to `total_dist`.
/// Stops early once `acc_bb >= max_absorption`.
#[allow(clippy::too_many_arguments)]
pub fn trace_permeation_ray(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    dx: f32,
    dy: f32,
    dz: f32,
    total_dist: f32,
    max_absorption: f32,
) -> PermeationResult {
    if !(ox.is_finite() && oy.is_finite() && oz.is_finite()
        && dx.is_finite() && dy.is_finite() && dz.is_finite()
        && total_dist.is_finite() && total_dist > 1.0e-5)
    {
        return PermeationResult::default();
    }
    let dir_len_sq = dx * dx + dy * dy + dz * dz;
    if dir_len_sq < 1.0e-10 {
        return PermeationResult::default();
    }

    let step_x: i32 = if dx > 1.0e-8 { 1 } else if dx < -1.0e-8 { -1 } else { 0 };
    let step_y: i32 = if dy > 1.0e-8 { 1 } else if dy < -1.0e-8 { -1 } else { 0 };
    let step_z: i32 = if dz > 1.0e-8 { 1 } else if dz < -1.0e-8 { -1 } else { 0 };
    let inv_dx = safe_inv(dx);
    let inv_dy = safe_inv(dy);
    let inv_dz = safe_inv(dz);

    let end_vx = floor_clamped_i32(ox + dx * total_dist);
    let end_vy = floor_clamped_i32(oy + dy * total_dist);
    let end_vz = floor_clamped_i32(oz + dz * total_dist);

    let mut t = 0.0f32;
    let mut vx = floor_clamped_i32(ox);
    let mut vy = floor_clamped_i32(oy);
    let mut vz = floor_clamped_i32(oz);

    let mut acc_bb = 0.0f32;
    let mut acc_hf = 0.0f32;
    let mut hit_any = false;

    for _ in 0..MAX_DDA_STEPS {
        if t >= total_dist {
            break;
        }
        let sx = vx >> 4;
        let sy = vy >> 4;
        let sz = vz >> 4;

        let Some(section) = grid.get_section(sx, sy, sz) else {
            // Level 1 skip: unloaded 16x16x16 section
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        };

        if section.macro_mask == 0 {
            // Level 1 skip: empty air 16x16x16 section
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let lx = (vx & 15) as usize;
        let ly = (vy & 15) as usize;
        let lz = (vz & 15) as usize;
        let mx = lx >> 2;
        let my = ly >> 2;
        let mz = lz >> 2;
        let macro_bit = ((my << 4) | (mz << 2) | mx) as u32;

        if (section.macro_mask & (1u64 << macro_bit)) == 0 {
            // Level 2 skip: empty 4x4x4 macro-cell
            let min_x = ((sx << 4) + ((mx << 2) as i32)) as f32;
            let min_y = ((sy << 4) + ((my << 2) as i32)) as f32;
            let min_z = ((sz << 4) + ((mz << 2) as i32)) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 4.0, min_y, min_y + 4.0, min_z, min_z + 4.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        // Level 3: exact per-voxel analytic step
        let fx = vx as f32;
        let fy = vy as f32;
        let fz = vz as f32;
        let tx = if step_x > 0 {
            (fx + 1.0 - ox) * inv_dx
        } else if step_x < 0 {
            (fx - ox) * inv_dx
        } else {
            f32::INFINITY
        };
        let ty = if step_y > 0 {
            (fy + 1.0 - oy) * inv_dy
        } else if step_y < 0 {
            (fy - oy) * inv_dy
        } else {
            f32::INFINITY
        };
        let tz = if step_z > 0 {
            (fz + 1.0 - oz) * inv_dz
        } else if step_z < 0 {
            (fz - oz) * inv_dz
        } else {
            f32::INFINITY
        };

        let t_next = tx.min(ty).min(tz);
        let t_seg_end = t_next.min(total_dist);
        let seg_len = (t_seg_end - t).max(0.0);

        // Do not occlude the exact voxel containing the sound source itself (matches SPP endBlockPos check)
        if !(vx == end_vx && vy == end_vy && vz == end_vz) && seg_len > 0.0 {
            let packed = section.get_voxel_unchecked(lx, ly, lz);
            if packed != 0 && is_solid_occluder(packed) {
                let sc = shape_class(packed);
                let eff_len = match sc {
                    SHAPE_FULL_CUBE | SHAPE_FLUID => seg_len,
                    SHAPE_BOTTOM_SLAB => {
                        if let Some((se, sx_out, _, _, _)) = intersect_aabb_clipped(
                            ox, oy, oz, inv_dx, inv_dy, inv_dz,
                            fx, fx + 1.0, fy, fy + 0.5, fz, fz + 1.0,
                            t, t_seg_end,
                        ) {
                            (sx_out - se).max(0.0)
                        } else {
                            0.0
                        }
                    }
                    SHAPE_TOP_SLAB => {
                        if let Some((se, sx_out, _, _, _)) = intersect_aabb_clipped(
                            ox, oy, oz, inv_dx, inv_dy, inv_dz,
                            fx, fx + 1.0, fy + 0.5, fy + 1.0, fz, fz + 1.0,
                            t, t_seg_end,
                        ) {
                            (sx_out - se).max(0.0)
                        } else {
                            0.0
                        }
                    }
                    SHAPE_THIN_PANE => seg_len * THIN_PANE_FACTOR,
                    SHAPE_PARTIAL => seg_len * PARTIAL_BLOCK_FACTOR,
                    _ => 0.0,
                };

                if eff_len > 0.0 {
                    let a_idx = absorption_idx(packed);
                    acc_bb += eff_len * lut.absorption_broadband[a_idx];
                    acc_hf += eff_len * lut.absorption_hf[a_idx];
                    hit_any = true;
                    if acc_bb >= max_absorption {
                        acc_bb = max_absorption;
                        break;
                    }
                }
            }
        }

        if t_next >= total_dist {
            break;
        }
        // Step across the closest voxel face
        if tx <= ty && tx <= tz {
            vx += step_x;
            t = tx.max(t + 1.0e-6);
        } else if ty <= tz {
            vy += step_y;
            t = ty.max(t + 1.0e-6);
        } else {
            vz += step_z;
            t = tz.max(t + 1.0e-6);
        }
    }

    PermeationResult {
        absorption_broadband: acc_bb,
        absorption_hf: acc_hf,
        hit_any,
    }
}

/// Analytic 2-level hierarchical DDA finding the first reflective/solid surface hit for listener
/// reverb and local enclosure probes. Supports exact slab AABB intersection & face normals.
#[allow(clippy::too_many_arguments)]
pub fn trace_first_hit(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    dx: f32,
    dy: f32,
    dz: f32,
    max_dist: f32,
) -> RayHit {
    trace_first_hit_ignoring(grid, lut, ox, oy, oz, dx, dy, dz, max_dist, false, 0, 0, 0)
}

/// Analytic 2-level hierarchical DDA finding the first reflective/solid surface hit while
/// optionally skipping one voxel `(ignore_vx, ignore_vy, ignore_vz)` (sound origin block or last bounce block).
#[allow(clippy::too_many_arguments)]
pub fn trace_first_hit_ignoring(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    dx: f32,
    dy: f32,
    dz: f32,
    max_dist: f32,
    has_ignore: bool,
    ignore_vx: i32,
    ignore_vy: i32,
    ignore_vz: i32,
) -> RayHit {
    if !(ox.is_finite() && oy.is_finite() && oz.is_finite()
        && dx.is_finite() && dy.is_finite() && dz.is_finite()
        && max_dist.is_finite() && max_dist > 1.0e-5)
    {
        return RayHit::default();
    }
    let dir_len_sq = dx * dx + dy * dy + dz * dz;
    if dir_len_sq < 1.0e-10 {
        return RayHit::default();
    }

    let step_x: i32 = if dx > 1.0e-8 { 1 } else if dx < -1.0e-8 { -1 } else { 0 };
    let step_y: i32 = if dy > 1.0e-8 { 1 } else if dy < -1.0e-8 { -1 } else { 0 };
    let step_z: i32 = if dz > 1.0e-8 { 1 } else if dz < -1.0e-8 { -1 } else { 0 };
    let inv_dx = safe_inv(dx);
    let inv_dy = safe_inv(dy);
    let inv_dz = safe_inv(dz);

    let mut t = 0.0f32;
    let mut vx = floor_clamped_i32(ox);
    let mut vy = floor_clamped_i32(oy);
    let mut vz = floor_clamped_i32(oz);

    // Fallback entry normal if starting inside a block
    let mut entry_nx = -dx;
    let mut entry_ny = -dy;
    let mut entry_nz = -dz;

    for _ in 0..MAX_DDA_STEPS {
        if t >= max_dist {
            break;
        }
        let sx = vx >> 4;
        let sy = vy >> 4;
        let sz = vz >> 4;

        let Some(section) = grid.get_section(sx, sy, sz) else {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let (t_exit, nx, ny, nz) = box_exit_with_normal(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_dist {
                break;
            }
            entry_nx = nx;
            entry_ny = ny;
            entry_nz = nz;
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        };

        if section.macro_mask == 0 {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let (t_exit, nx, ny, nz) = box_exit_with_normal(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_dist {
                break;
            }
            entry_nx = nx;
            entry_ny = ny;
            entry_nz = nz;
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let lx = (vx & 15) as usize;
        let ly = (vy & 15) as usize;
        let lz = (vz & 15) as usize;
        let mx = lx >> 2;
        let my = ly >> 2;
        let mz = lz >> 2;
        let macro_bit = ((my << 4) | (mz << 2) | mx) as u32;

        if (section.macro_mask & (1u64 << macro_bit)) == 0 {
            let min_x = ((sx << 4) + ((mx << 2) as i32)) as f32;
            let min_y = ((sy << 4) + ((my << 2) as i32)) as f32;
            let min_z = ((sz << 4) + ((mz << 2) as i32)) as f32;
            let (t_exit, nx, ny, nz) = box_exit_with_normal(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 4.0, min_y, min_y + 4.0, min_z, min_z + 4.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_dist {
                break;
            }
            entry_nx = nx;
            entry_ny = ny;
            entry_nz = nz;
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let fx = vx as f32;
        let fy = vy as f32;
        let fz = vz as f32;
        let tx = if step_x > 0 {
            (fx + 1.0 - ox) * inv_dx
        } else if step_x < 0 {
            (fx - ox) * inv_dx
        } else {
            f32::INFINITY
        };
        let ty = if step_y > 0 {
            (fy + 1.0 - oy) * inv_dy
        } else if step_y < 0 {
            (fy - oy) * inv_dy
        } else {
            f32::INFINITY
        };
        let tz = if step_z > 0 {
            (fz + 1.0 - oz) * inv_dz
        } else if step_z < 0 {
            (fz - oz) * inv_dz
        } else {
            f32::INFINITY
        };
        let t_next = tx.min(ty).min(tz);
        let t_seg_end = t_next.min(max_dist);

        let packed = if has_ignore && vx == ignore_vx && vy == ignore_vy && vz == ignore_vz {
            0
        } else {
            section.get_voxel_unchecked(lx, ly, lz)
        };
        if packed != 0 && is_reflective(packed) {
            let sc = shape_class(packed);
            let a_idx = absorption_idx(packed);
            let r_idx = reflectivity_idx(packed);

            match sc {
                SHAPE_BOTTOM_SLAB => {
                    if let Some((t_hit, _, snx, sny, snz)) = intersect_aabb_clipped(
                        ox, oy, oz, inv_dx, inv_dy, inv_dz,
                        fx, fx + 1.0, fy, fy + 0.5, fz, fz + 1.0,
                        t, t_seg_end,
                    ) {
                        let (nx, ny, nz) = if snx == 0.0 && sny == 0.0 && snz == 0.0 {
                            (entry_nx, entry_ny, entry_nz)
                        } else {
                            (snx, sny, snz)
                        };
                        return RayHit {
                            hit: true,
                            dist: t_hit,
                            hit_x: ox + dx * t_hit,
                            hit_y: oy + dy * t_hit,
                            hit_z: oz + dz * t_hit,
                            hit_vx: vx,
                            hit_vy: vy,
                            hit_vz: vz,
                            normal_x: nx,
                            normal_y: ny,
                            normal_z: nz,
                            packed_voxel: packed,
                            reflectivity_bb: lut.reflectivity_broadband[r_idx],
                            reflectivity_hf: lut.reflectivity_hf[r_idx],
                            absorption_bb: lut.absorption_broadband[a_idx],
                        };
                    }
                }
                SHAPE_TOP_SLAB => {
                    if let Some((t_hit, _, snx, sny, snz)) = intersect_aabb_clipped(
                        ox, oy, oz, inv_dx, inv_dy, inv_dz,
                        fx, fx + 1.0, fy + 0.5, fy + 1.0, fz, fz + 1.0,
                        t, t_seg_end,
                    ) {
                        let (nx, ny, nz) = if snx == 0.0 && sny == 0.0 && snz == 0.0 {
                            (entry_nx, entry_ny, entry_nz)
                        } else {
                            (snx, sny, snz)
                        };
                        return RayHit {
                            hit: true,
                            dist: t_hit,
                            hit_x: ox + dx * t_hit,
                            hit_y: oy + dy * t_hit,
                            hit_z: oz + dz * t_hit,
                            hit_vx: vx,
                            hit_vy: vy,
                            hit_vz: vz,
                            normal_x: nx,
                            normal_y: ny,
                            normal_z: nz,
                            packed_voxel: packed,
                            reflectivity_bb: lut.reflectivity_broadband[r_idx],
                            reflectivity_hf: lut.reflectivity_hf[r_idx],
                            absorption_bb: lut.absorption_broadband[a_idx],
                        };
                    }
                }
                SHAPE_FLUID => {}
                _ => {
                    return RayHit {
                        hit: true,
                        dist: t,
                        hit_x: ox + dx * t,
                        hit_y: oy + dy * t,
                        hit_z: oz + dz * t,
                        hit_vx: vx,
                        hit_vy: vy,
                        hit_vz: vz,
                        normal_x: entry_nx,
                        normal_y: entry_ny,
                        normal_z: entry_nz,
                        packed_voxel: packed,
                        reflectivity_bb: lut.reflectivity_broadband[r_idx],
                        reflectivity_hf: lut.reflectivity_hf[r_idx],
                        absorption_bb: lut.absorption_broadband[a_idx],
                    };
                }
            }
        }

        if t_next >= max_dist {
            break;
        }
        if tx <= ty && tx <= tz {
            vx += step_x;
            entry_nx = -(step_x as f32);
            entry_ny = 0.0;
            entry_nz = 0.0;
            t = tx.max(t + 1.0e-6);
        } else if ty <= tz {
            vy += step_y;
            entry_nx = 0.0;
            entry_ny = -(step_y as f32);
            entry_nz = 0.0;
            t = ty.max(t + 1.0e-6);
        } else {
            vz += step_z;
            entry_nx = 0.0;
            entry_ny = 0.0;
            entry_nz = -(step_z as f32);
            t = tz.max(t + 1.0e-6);
        }
    }

    RayHit {
        hit: false,
        dist: max_dist,
        hit_x: ox + dx * max_dist,
        hit_y: oy + dy * max_dist,
        hit_z: oz + dz * max_dist,
        ..RayHit::default()
    }
}

#[inline(always)]
#[allow(clippy::too_many_arguments)]
fn box_exit_with_normal(
    ox: f32,
    oy: f32,
    oz: f32,
    inv_dx: f32,
    inv_dy: f32,
    inv_dz: f32,
    step_x: i32,
    step_y: i32,
    step_z: i32,
    min_x: f32,
    max_x: f32,
    min_y: f32,
    max_y: f32,
    min_z: f32,
    max_z: f32,
) -> (f32, f32, f32, f32) {
    let tx = if step_x > 0 {
        (max_x - ox) * inv_dx
    } else if step_x < 0 {
        (min_x - ox) * inv_dx
    } else {
        f32::INFINITY
    };
    let ty = if step_y > 0 {
        (max_y - oy) * inv_dy
    } else if step_y < 0 {
        (min_y - oy) * inv_dy
    } else {
        f32::INFINITY
    };
    let tz = if step_z > 0 {
        (max_z - oz) * inv_dz
    } else if step_z < 0 {
        (min_z - oz) * inv_dz
    } else {
        f32::INFINITY
    };
    if tx <= ty && tx <= tz {
        (tx, -(step_x as f32), 0.0, 0.0)
    } else if ty <= tz {
        (ty, 0.0, -(step_y as f32), 0.0)
    } else {
        (tz, 0.0, 0.0, -(step_z as f32))
    }
}

/// SPR-calibrated occlusion accumulation along segment `(ox, oy, oz) -> (tx, ty, tz)` using
/// 2-level hierarchical empty-space skipping (`16x16x16` -> `4x4x4` -> voxel) and analytical
/// slab AABB intersection. Skips the origin block `(floor(ox), floor(oy), floor(oz))` to avoid
/// self-occlusion on block-placed/block-break sounds, and early-outs as soon as `acc >= cap`.
#[allow(clippy::too_many_arguments)]
pub fn trace_occlusion_segment(
    grid: &ToroidalGrid,
    lut: &MaterialLut,
    ox: f32,
    oy: f32,
    oz: f32,
    tx: f32,
    ty: f32,
    tz: f32,
    non_full_factor: f32,
    cap: f32,
) -> f32 {
    let ddx = tx - ox;
    let ddy = ty - oy;
    let ddz = tz - oz;
    let total_dist = (ddx * ddx + ddy * ddy + ddz * ddz).sqrt();
    if !(total_dist.is_finite() && total_dist > 1.0e-4) || cap <= 0.0 {
        return 0.0;
    }

    let dx = ddx / total_dist;
    let dy = ddy / total_dist;
    let dz = ddz / total_dist;
    let inv_dx = safe_inv(dx);
    let inv_dy = safe_inv(dy);
    let inv_dz = safe_inv(dz);

    let step_x = if dx > 0.0 { 1 } else if dx < 0.0 { -1 } else { 0 };
    let step_y = if dy > 0.0 { 1 } else if dy < 0.0 { -1 } else { 0 };
    let step_z = if dz > 0.0 { 1 } else if dz < 0.0 { -1 } else { 0 };

    let start_vx = floor_clamped_i32(ox);
    let start_vy = floor_clamped_i32(oy);
    let start_vz = floor_clamped_i32(oz);

    let mut vx = start_vx;
    let mut vy = start_vy;
    let mut vz = start_vz;
    let mut t = 0.0f32;
    let mut acc = 0.0f32;

    for _ in 0..MAX_DDA_STEPS {
        if t >= total_dist {
            break;
        }
        let sx = vx >> 4;
        let sy = vy >> 4;
        let sz = vz >> 4;

        let Some(section) = grid.get_section(sx, sy, sz) else {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        };

        if section.macro_mask == 0 {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let lx = (vx & 15) as usize;
        let ly = (vy & 15) as usize;
        let lz = (vz & 15) as usize;
        let mx = lx >> 2;
        let my = ly >> 2;
        let mz = lz >> 2;
        let macro_bit = ((my << 4) | (mz << 2) | mx) as u32;

        if (section.macro_mask & (1u64 << macro_bit)) == 0 {
            let min_x = ((sx << 4) + ((mx << 2) as i32)) as f32;
            let min_y = ((sy << 4) + ((my << 2) as i32)) as f32;
            let min_z = ((sz << 4) + ((mz << 2) as i32)) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 4.0, min_y, min_y + 4.0, min_z, min_z + 4.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= total_dist {
                break;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let fx = vx as f32;
        let fy = vy as f32;
        let fz = vz as f32;
        let tx_n = if step_x > 0 { (fx + 1.0 - ox) * inv_dx } else if step_x < 0 { (fx - ox) * inv_dx } else { f32::INFINITY };
        let ty_n = if step_y > 0 { (fy + 1.0 - oy) * inv_dy } else if step_y < 0 { (fy - oy) * inv_dy } else { f32::INFINITY };
        let tz_n = if step_z > 0 { (fz + 1.0 - oz) * inv_dz } else if step_z < 0 { (fz - oz) * inv_dz } else { f32::INFINITY };
        let t_next = tx_n.min(ty_n).min(tz_n);
        let t_seg_end = t_next.min(total_dist);

        if !(vx == start_vx && vy == start_vy && vz == start_vz) {
            let packed = section.get_voxel_unchecked(lx, ly, lz);
            if packed != 0 && is_solid_occluder(packed) {
                let sc = shape_class(packed);
                let a_idx = absorption_idx(packed);
                let base_occ = lut.absorption_broadband[a_idx];
                if base_occ > 0.0 {
                    let contrib = match sc {
                        SHAPE_FULL_CUBE => base_occ * (t_seg_end - t).clamp(0.15, 1.75),
                        SHAPE_BOTTOM_SLAB => {
                            if let Some((ta, tb, _, _, _)) = intersect_aabb_clipped(
                                ox, oy, oz, inv_dx, inv_dy, inv_dz,
                                fx, fx + 1.0, fy, fy + 0.5, fz, fz + 1.0,
                                t, t_seg_end,
                            ) {
                                base_occ * non_full_factor * (tb - ta).clamp(0.15, 1.5)
                            } else {
                                0.0
                            }
                        }
                        SHAPE_TOP_SLAB => {
                            if let Some((ta, tb, _, _, _)) = intersect_aabb_clipped(
                                ox, oy, oz, inv_dx, inv_dy, inv_dz,
                                fx, fx + 1.0, fy + 0.5, fy + 1.0, fz, fz + 1.0,
                                t, t_seg_end,
                            ) {
                                base_occ * non_full_factor * (tb - ta).clamp(0.15, 1.5)
                            } else {
                                0.0
                            }
                        }
                        SHAPE_THIN_PANE | SHAPE_PARTIAL => base_occ * non_full_factor,
                        SHAPE_FLUID => base_occ * (t_seg_end - t).max(0.0),
                        _ => 0.0,
                    };
                    acc += contrib;
                    if acc >= cap {
                        return cap;
                    }
                }
            }
        }

        if t_next >= total_dist {
            break;
        }
        if tx_n <= ty_n && tx_n <= tz_n {
            vx += step_x;
            t = tx_n.max(t + 1.0e-6);
        } else if ty_n <= tz_n {
            vy += step_y;
            t = ty_n.max(t + 1.0e-6);
        } else {
            vz += step_z;
            t = tz_n.max(t + 1.0e-6);
        }
    }

    acc
}

/// Fast hierarchical line-of-sight visibility test for SPR shared-airspace checks.
/// Returns `true` if no solid reflective/occluding block obstructs `(ox, oy, oz) -> (tx, ty, tz)`.
#[allow(clippy::too_many_arguments)]
pub fn has_line_of_sight(
    grid: &ToroidalGrid,
    ox: f32,
    oy: f32,
    oz: f32,
    tx: f32,
    ty: f32,
    tz: f32,
) -> bool {
    let ddx = tx - ox;
    let ddy = ty - oy;
    let ddz = tz - oz;
    let total_dist = (ddx * ddx + ddy * ddy + ddz * ddz).sqrt();
    if !(total_dist.is_finite() && total_dist > 1.0e-3) {
        return true;
    }

    let dx = ddx / total_dist;
    let dy = ddy / total_dist;
    let dz = ddz / total_dist;
    let inv_dx = safe_inv(dx);
    let inv_dy = safe_inv(dy);
    let inv_dz = safe_inv(dz);

    let step_x = if dx > 0.0 { 1 } else if dx < 0.0 { -1 } else { 0 };
    let step_y = if dy > 0.0 { 1 } else if dy < 0.0 { -1 } else { 0 };
    let step_z = if dz > 0.0 { 1 } else if dz < 0.0 { -1 } else { 0 };

    let mut vx = floor_clamped_i32(ox);
    let mut vy = floor_clamped_i32(oy);
    let mut vz = floor_clamped_i32(oz);
    let mut t = 0.0f32;
    let max_t = (total_dist - 0.05).max(0.0);

    for _ in 0..MAX_DDA_STEPS {
        if t >= max_t {
            return true;
        }
        let sx = vx >> 4;
        let sy = vy >> 4;
        let sz = vz >> 4;

        let Some(section) = grid.get_section(sx, sy, sz) else {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_t {
                return true;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        };

        if section.macro_mask == 0 {
            let min_x = (sx << 4) as f32;
            let min_y = (sy << 4) as f32;
            let min_z = (sz << 4) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 16.0, min_y, min_y + 16.0, min_z, min_z + 16.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_t {
                return true;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let lx = (vx & 15) as usize;
        let ly = (vy & 15) as usize;
        let lz = (vz & 15) as usize;
        let mx = lx >> 2;
        let my = ly >> 2;
        let mz = lz >> 2;
        let macro_bit = ((my << 4) | (mz << 2) | mx) as u32;

        if (section.macro_mask & (1u64 << macro_bit)) == 0 {
            let min_x = ((sx << 4) + ((mx << 2) as i32)) as f32;
            let min_y = ((sy << 4) + ((my << 2) as i32)) as f32;
            let min_z = ((sz << 4) + ((mz << 2) as i32)) as f32;
            let t_exit = box_exit_t(
                ox, oy, oz, inv_dx, inv_dy, inv_dz, step_x, step_y, step_z,
                min_x, min_x + 4.0, min_y, min_y + 4.0, min_z, min_z + 4.0,
            );
            t = (t_exit + EPS_STEP).max(t + EPS_STEP);
            if t >= max_t {
                return true;
            }
            vx = floor_clamped_i32(ox + dx * t);
            vy = floor_clamped_i32(oy + dy * t);
            vz = floor_clamped_i32(oz + dz * t);
            continue;
        }

        let fx = vx as f32;
        let fy = vy as f32;
        let fz = vz as f32;
        let tx_n = if step_x > 0 { (fx + 1.0 - ox) * inv_dx } else if step_x < 0 { (fx - ox) * inv_dx } else { f32::INFINITY };
        let ty_n = if step_y > 0 { (fy + 1.0 - oy) * inv_dy } else if step_y < 0 { (fy - oy) * inv_dy } else { f32::INFINITY };
        let tz_n = if step_z > 0 { (fz + 1.0 - oz) * inv_dz } else if step_z < 0 { (fz - oz) * inv_dz } else { f32::INFINITY };
        let t_next = tx_n.min(ty_n).min(tz_n);
        let t_seg_end = t_next.min(max_t);

        let packed = section.get_voxel_unchecked(lx, ly, lz);
        if packed != 0 && is_solid_occluder(packed) {
            let sc = shape_class(packed);
            match sc {
                SHAPE_FULL_CUBE | SHAPE_THIN_PANE | SHAPE_PARTIAL => return false,
                SHAPE_BOTTOM_SLAB
                    if intersect_aabb_clipped(
                        ox, oy, oz, inv_dx, inv_dy, inv_dz,
                        fx, fx + 1.0, fy, fy + 0.5, fz, fz + 1.0,
                        t, t_seg_end,
                    ).is_some() =>
                {
                    return false;
                }
                SHAPE_TOP_SLAB
                    if intersect_aabb_clipped(
                        ox, oy, oz, inv_dx, inv_dy, inv_dz,
                        fx, fx + 1.0, fy + 0.5, fy + 1.0, fz, fz + 1.0,
                        t, t_seg_end,
                    ).is_some() =>
                {
                    return false;
                }
                _ => {}
            }
        }

        if t_next >= max_t {
            return true;
        }
        if tx_n <= ty_n && tx_n <= tz_n {
            vx += step_x;
            t = tx_n.max(t + 1.0e-6);
        } else if ty_n <= tz_n {
            vy += step_y;
            t = ty_n.max(t + 1.0e-6);
        } else {
            vz += step_z;
            t = tz_n.max(t + 1.0e-6);
        }
    }

    true
}
