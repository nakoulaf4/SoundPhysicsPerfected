//! 16x32x16 (8192 slots, 256x512x256 blocks) sliding toroidal 3D acoustic section grid.
//! Covers all 24 Overworld vertical sections (sy = -4..+19, y = -64..+319) with zero vertical wraparound.
//! O(1) bitmask slot addressing with coordinate tag verification and zero allocations on lookup.

use crate::protocol::{
    r_i32, r_u16, r_u32, r_u64, BLOCK_DELTA_STRIDE, SECTION_BATCH_HEADER_BYTES,
    SECTION_BATCH_STRIDE, SECTION_VOXELS_BYTES,
};
use crate::voxel::{is_non_air, macro_bit_index, voxel_index, AIR, SECTION_VOXEL_COUNT};

pub const GRID_DIM_XZ: usize = 16;
pub const GRID_MASK_XZ: i32 = 15;
pub const GRID_DIM_Y: usize = 32;
pub const GRID_MASK_Y: i32 = 31;
pub const TOTAL_SLOTS: usize = GRID_DIM_XZ * GRID_DIM_Y * GRID_DIM_XZ;

#[derive(Default)]
pub struct SectionSlot {
    pub sx: i32,
    pub sy: i32,
    pub sz: i32,
    pub occupied: bool,
    pub macro_mask: u64,
    pub version: u32,
    pub voxels: Option<Box<[u16; SECTION_VOXEL_COUNT]>>,
}

impl SectionSlot {
    #[inline]
    pub fn reset(&mut self) {
        self.occupied = false;
        self.macro_mask = 0;
        self.voxels = None;
        self.version = self.version.wrapping_add(1);
    }

    pub fn load_from_le_bytes(&mut self, sx: i32, sy: i32, sz: i32, macro_mask: u64, payload: Option<&[u8]>) {
        self.sx = sx;
        self.sy = sy;
        self.sz = sz;
        self.occupied = true;
        self.version = self.version.wrapping_add(1);

        let Some(bytes) = payload else {
            self.macro_mask = 0;
            self.voxels = None;
            return;
        };
        if macro_mask == 0 || bytes.len() < SECTION_VOXELS_BYTES {
            self.macro_mask = 0;
            self.voxels = None;
            return;
        }
        self.macro_mask = macro_mask;
        let arr = self
            .voxels
            .get_or_insert_with(|| Box::new([AIR; SECTION_VOXEL_COUNT]));
        for i in 0..SECTION_VOXEL_COUNT {
            arr[i] = u16::from_le_bytes([bytes[i << 1], bytes[(i << 1) + 1]]);
        }
    }

    pub fn load_from_slice(&mut self, sx: i32, sy: i32, sz: i32, macro_mask: u64, voxels: Option<&[u16; SECTION_VOXEL_COUNT]>) {
        self.sx = sx;
        self.sy = sy;
        self.sz = sz;
        self.occupied = true;
        self.version = self.version.wrapping_add(1);

        let Some(src) = voxels else {
            self.macro_mask = 0;
            self.voxels = None;
            return;
        };
        if macro_mask == 0 {
            self.macro_mask = 0;
            self.voxels = None;
            return;
        }
        self.macro_mask = macro_mask;
        let arr = self
            .voxels
            .get_or_insert_with(|| Box::new([AIR; SECTION_VOXEL_COUNT]));
        arr.copy_from_slice(src);
    }

    pub fn set_voxel(&mut self, lx: usize, ly: usize, lz: usize, packed: u16) -> bool {
        let non_air = is_non_air(packed);
        let bit = macro_bit_index(lx, ly, lz);
        let idx = voxel_index(lx, ly, lz);

        if !non_air {
            let Some(arr) = self.voxels.as_mut() else {
                return false;
            };
            if arr[idx] == packed {
                return false;
            }
            arr[idx] = packed;
            self.recompute_macro_cell_bit(lx & 12, ly & 12, lz & 12, bit);
            if self.macro_mask == 0 {
                self.voxels = None;
            }
            self.version = self.version.wrapping_add(1);
            return true;
        }

        let arr = self
            .voxels
            .get_or_insert_with(|| Box::new([AIR; SECTION_VOXEL_COUNT]));
        if arr[idx] == packed {
            return false;
        }
        arr[idx] = packed;
        self.macro_mask |= 1u64 << bit;
        self.version = self.version.wrapping_add(1);
        true
    }

    fn recompute_macro_cell_bit(&mut self, bx: usize, by: usize, bz: usize, bit: u32) {
        let Some(arr) = self.voxels.as_ref() else {
            self.macro_mask &= !(1u64 << bit);
            return;
        };
        for dy in 0..4 {
            let y_base = (by + dy) << 8;
            for dz in 0..4 {
                let yz_base = y_base | ((bz + dz) << 4);
                for dx in 0..4 {
                    if is_non_air(arr[yz_base | (bx + dx)]) {
                        self.macro_mask |= 1u64 << bit;
                        return;
                    }
                }
            }
        }
        self.macro_mask &= !(1u64 << bit);
    }

    #[inline(always)]
    pub fn get_voxel_unchecked(&self, lx: usize, ly: usize, lz: usize) -> u16 {
        match self.voxels.as_deref() {
            Some(v) => v[((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15)],
            None => AIR,
        }
    }
}

pub struct ToroidalGrid {
    slots: Box<[SectionSlot]>,
    loaded_sections: u32,
    world_epoch: u64,
}

impl Default for ToroidalGrid {
    fn default() -> Self {
        Self::new()
    }
}

impl ToroidalGrid {
    pub fn new() -> Self {
        let mut vec = Vec::with_capacity(TOTAL_SLOTS);
        for _ in 0..TOTAL_SLOTS {
            vec.push(SectionSlot::default());
        }
        Self {
            slots: vec.into_boxed_slice(),
            loaded_sections: 0,
            world_epoch: 1,
        }
    }

    #[inline(always)]
    pub const fn slot_index(sx: i32, sy: i32, sz: i32) -> usize {
        (((sy & GRID_MASK_Y) as usize) << 8)
            | (((sz & GRID_MASK_XZ) as usize) << 4)
            | ((sx & GRID_MASK_XZ) as usize)
    }

    #[inline(always)]
    pub fn get_section(&self, sx: i32, sy: i32, sz: i32) -> Option<&SectionSlot> {
        let slot = &self.slots[Self::slot_index(sx, sy, sz)];
        if slot.occupied && slot.sx == sx && slot.sy == sy && slot.sz == sz {
            Some(slot)
        } else {
            None
        }
    }

    pub fn upload_section_bytes(&mut self, sx: i32, sy: i32, sz: i32, macro_mask: u64, payload: Option<&[u8]>) {
        let idx = Self::slot_index(sx, sy, sz);
        let was_occupied = self.slots[idx].occupied;
        self.slots[idx].load_from_le_bytes(sx, sy, sz, macro_mask, payload);
        if !was_occupied {
            self.loaded_sections = self.loaded_sections.saturating_add(1);
        }
        self.world_epoch = self.world_epoch.wrapping_add(1);
    }

    pub fn upload_section_slice(
        &mut self,
        sx: i32,
        sy: i32,
        sz: i32,
        macro_mask: u64,
        voxels: Option<&[u16; SECTION_VOXEL_COUNT]>,
    ) {
        let idx = Self::slot_index(sx, sy, sz);
        let was_occupied = self.slots[idx].occupied;
        self.slots[idx].load_from_slice(sx, sy, sz, macro_mask, voxels);
        if !was_occupied {
            self.loaded_sections = self.loaded_sections.saturating_add(1);
        }
        self.world_epoch = self.world_epoch.wrapping_add(1);
    }

    pub fn upload_sections_batch(&mut self, count: usize, bytes: &[u8]) -> bool {
        let Some(required) = count.checked_mul(SECTION_BATCH_STRIDE) else {
            return false;
        };
        if bytes.len() < required {
            return false;
        }
        for i in 0..count {
            let base = i * SECTION_BATCH_STRIDE;
            let sx = r_i32(bytes, base);
            let sy = r_i32(bytes, base + 4);
            let sz = r_i32(bytes, base + 8);
            let flags = r_u32(bytes, base + 12);
            let macro_mask = r_u64(bytes, base + 16);
            let payload = if (flags & 1) != 0 && macro_mask != 0 {
                let start = base + SECTION_BATCH_HEADER_BYTES;
                Some(&bytes[start..start + SECTION_VOXELS_BYTES])
            } else {
                None
            };
            let idx = Self::slot_index(sx, sy, sz);
            let was_occupied = self.slots[idx].occupied;
            self.slots[idx].load_from_le_bytes(sx, sy, sz, if payload.is_some() { macro_mask } else { 0 }, payload);
            if !was_occupied {
                self.loaded_sections = self.loaded_sections.saturating_add(1);
            }
        }
        if count > 0 {
            self.world_epoch = self.world_epoch.wrapping_add(1);
        }
        true
    }

    pub fn unload_section(&mut self, sx: i32, sy: i32, sz: i32) {
        let idx = Self::slot_index(sx, sy, sz);
        let slot = &mut self.slots[idx];
        if slot.occupied && slot.sx == sx && slot.sy == sy && slot.sz == sz {
            slot.reset();
            self.loaded_sections = self.loaded_sections.saturating_sub(1);
            self.world_epoch = self.world_epoch.wrapping_add(1);
        }
    }

    pub fn update_blocks_batch(&mut self, count: usize, bytes: &[u8]) -> bool {
        let Some(required) = count.checked_mul(BLOCK_DELTA_STRIDE) else {
            return false;
        };
        if bytes.len() < required {
            return false;
        }
        let mut any_changed = false;
        for i in 0..count {
            let off = i * BLOCK_DELTA_STRIDE;
            let x = r_i32(bytes, off);
            let y = r_i32(bytes, off + 4);
            let z = r_i32(bytes, off + 8);
            let packed = r_u16(bytes, off + 12);

            let sx = x >> 4;
            let sy = y >> 4;
            let sz = z >> 4;
            let idx = Self::slot_index(sx, sy, sz);
            let slot = &mut self.slots[idx];
            if !(slot.occupied && slot.sx == sx && slot.sy == sy && slot.sz == sz) {
                if !is_non_air(packed) {
                    continue;
                }
                let was_occupied = slot.occupied;
                slot.sx = sx;
                slot.sy = sy;
                slot.sz = sz;
                slot.occupied = true;
                slot.macro_mask = 0;
                slot.voxels = None;
                if !was_occupied {
                    self.loaded_sections = self.loaded_sections.saturating_add(1);
                }
            }
            if slot.set_voxel((x & 15) as usize, (y & 15) as usize, (z & 15) as usize, packed) {
                any_changed = true;
            }
        }
        if any_changed {
            self.world_epoch = self.world_epoch.wrapping_add(1);
        }
        true
    }

    pub fn clear(&mut self) {
        for slot in self.slots.iter_mut() {
            slot.reset();
        }
        self.loaded_sections = 0;
        self.world_epoch = self.world_epoch.wrapping_add(1);
    }

    #[inline(always)]
    pub fn loaded_sections(&self) -> u32 {
        self.loaded_sections
    }

    #[inline(always)]
    pub fn world_epoch(&self) -> u64 {
        self.world_epoch
    }

    #[inline(always)]
    pub fn get_voxel(&self, x: i32, y: i32, z: i32) -> u16 {
        let sx = x >> 4;
        let sy = y >> 4;
        let sz = z >> 4;
        match self.get_section(sx, sy, sz) {
            Some(sec) => sec.get_voxel_unchecked((x & 15) as usize, (y & 15) as usize, (z & 15) as usize),
            None => AIR,
        }
    }
}
