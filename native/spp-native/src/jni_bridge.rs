//! Zero-copy JNI bridge exposing `AcousticWorld` strictly over preallocated off-heap DirectByteBuffers
//! (`GetDirectBufferAddress` / `GetDirectBufferCapacity`). Never calls `GetPrimitiveArrayCritical` and
//! never allows Rust panics to unwind across the FFI boundary.

use crate::engine::AcousticWorld;
use crate::protocol::{
    MATERIAL_LUT_BYTES, SECTION_VOXELS_BYTES, SIMD_RUST_SCALAR, STATUS_ERR_BUFFER_TOO_SMALL,
    STATUS_ERR_INTERNAL_PANIC, STATUS_ERR_INVALID_HANDLE,
};
use crate::voxel::MaterialLut;
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

#[inline]
unsafe fn direct_slice_ro<'a>(env: &JNIEnv<'a>, buf: &JByteBuffer<'a>) -> Option<&'a [u8]> {
    if buf.is_null() {
        return None;
    }
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    if ptr.is_null() || cap == 0 {
        return None;
    }
    Some(std::slice::from_raw_parts(ptr as *const u8, cap))
}

#[inline]
unsafe fn direct_slice_rw<'a>(env: &JNIEnv<'a>, buf: &JByteBuffer<'a>) -> Option<&'a mut [u8]> {
    if buf.is_null() {
        return None;
    }
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    if ptr.is_null() || cap == 0 {
        return None;
    }
    Some(std::slice::from_raw_parts_mut(ptr, cap))
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeCreate<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    _grid_radius_sections: jint,
    material_lut_buf: JByteBuffer<'local>,
) -> jlong {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let lut = unsafe { direct_slice_ro(&env, &material_lut_buf) }
            .filter(|s| s.len() >= MATERIAL_LUT_BYTES)
            .and_then(MaterialLut::from_le_bytes)
            .unwrap_or_default();
        let world = Box::new(AcousticWorld::new(lut));
        Box::into_raw(world) as jlong
    }));
    res.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        drop(Box::from_raw(handle as *mut AcousticWorld));
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeClearWorld<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        world.clear_world();
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeUploadSection<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sx: jint,
    sy: jint,
    sz: jint,
    macro_mask: jlong,
    voxels4096: JByteBuffer<'local>,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        let mask = macro_mask as u64;
        let payload = if mask == 0 {
            None
        } else {
            direct_slice_ro(&env, &voxels4096).filter(|s| s.len() >= SECTION_VOXELS_BYTES)
        };
        world.grid.upload_section_bytes(sx, sy, sz, mask, payload);
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeUploadSectionsBatch<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    count: jint,
    sections_batch_buf: JByteBuffer<'local>,
) {
    if handle == 0 || count <= 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        if let Some(slice) = direct_slice_ro(&env, &sections_batch_buf) {
            world.grid.upload_sections_batch(count as usize, slice);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeUnloadSection<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sx: jint,
    sy: jint,
    sz: jint,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        world.grid.unload_section(sx, sy, sz);
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeUpdateBlocksBatch<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    count: jint,
    block_deltas_buf: JByteBuffer<'local>,
) {
    if handle == 0 || count <= 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        if let Some(slice) = direct_slice_ro(&env, &block_deltas_buf) {
            world.grid.update_blocks_batch(count as usize, slice);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeTickFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    frame_in_buf: JByteBuffer<'local>,
    frame_out_buf: JByteBuffer<'local>,
) -> jint {
    if handle == 0 {
        return STATUS_ERR_INVALID_HANDLE as jint;
    }
    let res = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &mut *(handle as *mut AcousticWorld);
        let Some(in_slice) = direct_slice_ro(&env, &frame_in_buf) else {
            return STATUS_ERR_BUFFER_TOO_SMALL as jint;
        };
        let Some(out_slice) = direct_slice_rw(&env, &frame_out_buf) else {
            return STATUS_ERR_BUFFER_TOO_SMALL as jint;
        };
        world.tick_frame(in_slice, out_slice) as jint
    }));
    res.unwrap_or(STATUS_ERR_INTERNAL_PANIC as jint)
}

#[no_mangle]
pub extern "system" fn Java_com_redsmods_sound_1physics_1perfected_acoustic_nativebridge_NativeAcousticEngine_nativeGetSimdTier<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return SIMD_RUST_SCALAR as jint;
    }
    let res = catch_unwind(AssertUnwindSafe(|| unsafe {
        let world = &*(handle as *const AcousticWorld);
        world.simd_tier as jint
    }));
    res.unwrap_or(SIMD_RUST_SCALAR as jint)
}
