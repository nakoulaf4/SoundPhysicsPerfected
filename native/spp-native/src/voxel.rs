//! 16-bit acoustic voxel layout and 16-entry Material LUT.
//! Mirrors Java `AcousticVoxel.java` bit-for-bit.

pub const SECTION_SIZE: usize = 16;
pub const SECTION_VOXEL_COUNT: usize = 4096;
pub const MATERIAL_COUNT: usize = 16;

pub const ABSORPTION_MASK: u16 = 0x000F;
pub const REFLECTIVITY_SHIFT: u16 = 4;
pub const REFLECTIVITY_MASK: u16 = 0x00F0;
pub const SHAPE_SHIFT: u16 = 8;
pub const SHAPE_MASK: u16 = 0x0F00;
pub const FLAG_SOLID_OCCLUDER: u16 = 1 << 12;
pub const FLAG_REFLECTIVE: u16 = 1 << 13;
pub const CUSTOM_FLAGS_SHIFT: u16 = 14;
pub const CUSTOM_FLAGS_MASK: u16 = 0xC000;

pub const SHAPE_AIR: u16 = 0;
pub const SHAPE_FULL_CUBE: u16 = 1;
pub const SHAPE_BOTTOM_SLAB: u16 = 2;
pub const SHAPE_TOP_SLAB: u16 = 3;
pub const SHAPE_THIN_PANE: u16 = 4;
pub const SHAPE_PARTIAL: u16 = 5;
pub const SHAPE_FLUID: u16 = 6;

pub const MAT_AIR: u16 = 0;
pub const MAT_FOLIAGE: u16 = 1;
pub const MAT_GLASS: u16 = 2;
pub const MAT_CLOTH_SNOW: u16 = 3;
pub const MAT_WOOL: u16 = 4;
pub const MAT_WOOD: u16 = 5;
pub const MAT_DIRT: u16 = 6;
pub const MAT_CLAY: u16 = 7;
pub const MAT_STONE: u16 = 8;
pub const MAT_HARD_STONE: u16 = 9;
pub const MAT_METAL: u16 = 10;
pub const MAT_OBSIDIAN: u16 = 11;
pub const MAT_WATER: u16 = 12;
pub const MAT_LAVA: u16 = 13;
pub const MAT_SOFT_ORGANIC: u16 = 14;
pub const MAT_MAX_ABSORB: u16 = 15;

pub const AIR: u16 = 0;

#[inline(always)]
pub const fn pack_voxel(
    absorption_idx: u16,
    reflectivity_idx: u16,
    shape_class: u16,
    solid_occluder: bool,
    reflective: bool,
    custom_flags: u16,
) -> u16 {
    (absorption_idx & 0xF)
        | ((reflectivity_idx & 0xF) << REFLECTIVITY_SHIFT)
        | ((shape_class & 0xF) << SHAPE_SHIFT)
        | (if solid_occluder { FLAG_SOLID_OCCLUDER } else { 0 })
        | (if reflective { FLAG_REFLECTIVE } else { 0 })
        | ((custom_flags & 0x3) << CUSTOM_FLAGS_SHIFT)
}

#[inline(always)]
pub const fn absorption_idx(packed: u16) -> usize {
    (packed & ABSORPTION_MASK) as usize
}

#[inline(always)]
pub const fn reflectivity_idx(packed: u16) -> usize {
    ((packed & REFLECTIVITY_MASK) >> REFLECTIVITY_SHIFT) as usize
}

#[inline(always)]
pub const fn shape_class(packed: u16) -> u16 {
    (packed & SHAPE_MASK) >> SHAPE_SHIFT
}

#[inline(always)]
pub const fn is_solid_occluder(packed: u16) -> bool {
    (packed & FLAG_SOLID_OCCLUDER) != 0
}

#[inline(always)]
pub const fn is_reflective(packed: u16) -> bool {
    (packed & FLAG_REFLECTIVE) != 0
}

#[inline(always)]
pub const fn is_non_air(packed: u16) -> bool {
    shape_class(packed) != SHAPE_AIR || (packed & (FLAG_SOLID_OCCLUDER | FLAG_REFLECTIVE)) != 0
}

#[inline(always)]
pub const fn voxel_index(lx: usize, ly: usize, lz: usize) -> usize {
    ((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15)
}

#[inline(always)]
pub const fn macro_bit_index(lx: usize, ly: usize, lz: usize) -> u32 {
    ((((ly & 15) >> 2) << 4) | (((lz & 15) >> 2) << 2) | ((lx & 15) >> 2)) as u32
}

pub fn compute_macro_mask(voxels: &[u16; SECTION_VOXEL_COUNT]) -> u64 {
    let mut mask = 0u64;
    for y in 0..16 {
        let y_base = y << 8;
        let my = (y >> 2) << 4;
        for z in 0..16 {
            let yz_base = y_base | (z << 4);
            let myz = my | ((z >> 2) << 2);
            for x in 0..16 {
                if is_non_air(voxels[yz_base | x]) {
                    mask |= 1u64 << (myz | (x >> 2));
                }
            }
        }
    }
    mask
}

#[derive(Clone, Debug)]
pub struct MaterialLut {
    pub absorption_broadband: [f32; MATERIAL_COUNT],
    pub absorption_hf: [f32; MATERIAL_COUNT],
    pub reflectivity_broadband: [f32; MATERIAL_COUNT],
    pub reflectivity_hf: [f32; MATERIAL_COUNT],
}

impl Default for MaterialLut {
    fn default() -> Self {
        Self {
            absorption_broadband: [
                0.00, 0.22, 0.45, 0.85, 2.40, 0.75, 0.95, 1.10,
                1.35, 1.55, 1.85, 2.80, 0.18, 0.35, 1.30, 3.50,
            ],
            absorption_hf: [
                0.00, 0.45, 0.75, 1.65, 4.20, 1.35, 1.60, 1.80,
                2.30, 2.60, 3.10, 4.60, 0.55, 0.85, 2.40, 5.50,
            ],
            reflectivity_broadband: [
                0.00, 0.20, 0.82, 0.18, 0.10, 0.65, 0.40, 0.72,
                0.88, 0.90, 0.95, 0.92, 0.35, 0.30, 0.22, 0.05,
            ],
            reflectivity_hf: [
                0.00, 0.15, 0.88, 0.10, 0.05, 0.55, 0.30, 0.65,
                0.82, 0.86, 0.94, 0.88, 0.25, 0.20, 0.12, 0.03,
            ],
        }
    }
}

impl MaterialLut {
    pub fn from_le_bytes(bytes: &[u8]) -> Option<Self> {
        if bytes.len() < crate::protocol::MATERIAL_LUT_BYTES {
            return None;
        }
        let mut lut = Self::default();
        for i in 0..MATERIAL_COUNT {
            let bb = read_f32_le(bytes, i * 4);
            let hf = read_f32_le(bytes, 64 + i * 4);
            let rbb = read_f32_le(bytes, 128 + i * 4);
            let rhf = read_f32_le(bytes, 192 + i * 4);
            lut.absorption_broadband[i] = sanitize_non_neg(bb, lut.absorption_broadband[i], 20.0);
            lut.absorption_hf[i] = sanitize_non_neg(hf, lut.absorption_hf[i], 30.0);
            lut.reflectivity_broadband[i] = sanitize_non_neg(rbb, lut.reflectivity_broadband[i], 1.0);
            lut.reflectivity_hf[i] = sanitize_non_neg(rhf, lut.reflectivity_hf[i], 1.0);
        }
        Some(lut)
    }
}

#[inline(always)]
fn read_f32_le(bytes: &[u8], offset: usize) -> f32 {
    let arr = [
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ];
    f32::from_le_bytes(arr)
}

#[inline(always)]
fn sanitize_non_neg(v: f32, fallback: f32, max_val: f32) -> f32 {
    if v.is_finite() {
        v.clamp(0.0, max_val)
    } else {
        fallback
    }
}
