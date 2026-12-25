#[forbid(unsafe_code)]
pub mod dda;
#[forbid(unsafe_code)]
pub mod engine;
pub mod jni_bridge;
#[forbid(unsafe_code)]
pub mod protocol;
#[forbid(unsafe_code)]
pub mod reverb;
#[forbid(unsafe_code)]
pub mod simd_rays;
#[forbid(unsafe_code)]
pub mod voxel;
#[forbid(unsafe_code)]
pub mod world;

#[cfg(test)]
mod tests {
    use crate::dda::{trace_first_hit, trace_permeation_ray};
    use crate::engine::AcousticWorld;
    use crate::protocol::{
        r_f32, r_u32, w_f32, w_u32, w_u64, ABI_VERSION, ENGINE_FLAG_DISABLE_AMORTIZATION,
        FRAME_IN_HEADER_BYTES, FRAME_OUT_HEADER_BYTES, LISTENER_FLAG_PERMEATION,
        LISTENER_FLAG_REVERB, MAX_SOURCES, SOURCE_IN_STRIDE, SOURCE_OUT_STRIDE,
        STATUS_ERR_ABI_MISMATCH, STATUS_ERR_BUFFER_TOO_SMALL, STATUS_ERR_INVALID_INPUT, STATUS_OK,
    };
    use crate::simd_rays::{trace_permeation_batch4, trace_permeation_batch8};
    use crate::voxel::{
        compute_macro_mask, macro_bit_index, pack_voxel, voxel_index, MaterialLut, AIR, MAT_STONE,
        MAT_WOOL, SECTION_VOXEL_COUNT, SHAPE_BOTTOM_SLAB, SHAPE_FULL_CUBE, SHAPE_PARTIAL,
        SHAPE_THIN_PANE, SHAPE_TOP_SLAB,
    };

    fn stone_cube() -> u16 {
        pack_voxel(MAT_STONE, MAT_STONE, SHAPE_FULL_CUBE, true, true, 0)
    }

    fn wool_cube() -> u16 {
        pack_voxel(MAT_WOOL, MAT_WOOL, SHAPE_FULL_CUBE, true, true, 1)
    }

    fn set_block(world: &mut AcousticWorld, x: i32, y: i32, z: i32, packed: u16) {
        let mut buf = [0u8; 16];
        buf[0..4].copy_from_slice(&x.to_le_bytes());
        buf[4..8].copy_from_slice(&y.to_le_bytes());
        buf[8..12].copy_from_slice(&z.to_le_bytes());
        buf[12..14].copy_from_slice(&packed.to_le_bytes());
        assert!(world.grid.update_blocks_batch(1, &buf));
    }

    fn make_frame_in(
        tick: u64,
        lx: f32,
        ly: f32,
        lz: f32,
        sources: &[(u64, f32, f32, f32, f32)],
        reserved_flags: u32,
    ) -> Vec<u8> {
        let mut buf = vec![0u8; FRAME_IN_HEADER_BYTES + sources.len() * SOURCE_IN_STRIDE];
        w_u32(&mut buf, 0, ABI_VERSION);
        w_u32(&mut buf, 4, sources.len() as u32);
        w_u64(&mut buf, 8, tick);
        w_f32(&mut buf, 16, lx);
        w_f32(&mut buf, 20, ly);
        w_f32(&mut buf, 24, lz);
        w_u32(&mut buf, 28, LISTENER_FLAG_PERMEATION | LISTENER_FLAG_REVERB);
        w_f32(&mut buf, 32, 0.0);
        w_f32(&mut buf, 36, 0.0);
        w_f32(&mut buf, 40, 1.0);
        w_f32(&mut buf, 44, 64.0);
        w_u32(&mut buf, 48, 32);
        w_u32(&mut buf, 52, 4);
        w_f32(&mut buf, 56, 1.0);    // block_absorption
        w_f32(&mut buf, 60, 0.35);   // occlusion_variation
        w_f32(&mut buf, 64, 64.0);   // max_occlusion
        w_f32(&mut buf, 68, 0.25);   // ema_alpha
        w_f32(&mut buf, 72, 5.0);    // cache_ttl_ticks
        w_f32(&mut buf, 76, 1.5);    // reverb_distance
        w_f32(&mut buf, 80, 1.0);    // global_reverb_intensity
        w_f32(&mut buf, 84, 0.0);    // reverb_attenuation_dist
        w_f32(&mut buf, 88, 0.9);    // underwater_filter
        w_f32(&mut buf, 92, 0.25);   // non_full_occlusion_factor
        w_f32(&mut buf, 96, 343.0);  // sound_speed
        w_f32(&mut buf, 100, 0.161); // rt60_sabine_constant
        w_u32(&mut buf, 104, 32);    // source_rays
        w_u32(&mut buf, 108, 4);     // source_bounces
        w_u64(&mut buf, 112, 12345);
        w_f32(&mut buf, 120, 0.35);
        w_u32(&mut buf, 124, reserved_flags);

        for (i, &(id, x, y, z, max_d)) in sources.iter().enumerate() {
            let off = FRAME_IN_HEADER_BYTES + i * SOURCE_IN_STRIDE;
            w_u64(&mut buf, off, id);
            w_f32(&mut buf, off + 8, x);
            w_f32(&mut buf, off + 12, y);
            w_f32(&mut buf, off + 16, z);
            w_f32(&mut buf, off + 20, max_d);
            w_u32(&mut buf, off + 24, 0);
        }
        buf
    }

    #[test]
    fn test_voxel_packing_and_macro_mask() {
        let mut voxels = [0u16; SECTION_VOXEL_COUNT];
        let v = stone_cube();
        voxels[voxel_index(5, 9, 13)] = v;
        let mask = compute_macro_mask(&voxels);
        let expected_bit = ((9 >> 2) << 4) | ((13 >> 2) << 2) | (5 >> 2);
        assert_eq!(mask, 1u64 << expected_bit);
    }

    #[test]
    fn test_analytic_dda_wall_thickness_and_bass_carry() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        // 3-block thick stone wall at x = 3, 4, 5
        for x in 3..=5 {
            for y in 0..=4 {
                for z in -2..=2 {
                    set_block(&mut world, x, y, z, stone_cube());
                }
            }
        }
        let res = trace_permeation_ray(
            &world.grid,
            &world.lut,
            0.5,
            2.5,
            0.5,
            1.0,
            0.0,
            0.0,
            10.0,
            20.0,
        );
        assert!(res.hit_any);
        let expected_bb = 3.0 * world.lut.absorption_broadband[MAT_STONE as usize];
        let expected_hf = 3.0 * world.lut.absorption_hf[MAT_STONE as usize];
        assert!(
            (res.absorption_broadband - expected_bb).abs() < 1e-3,
            "got {} expected {}",
            res.absorption_broadband,
            expected_bb
        );
        assert!(
            (res.absorption_hf - expected_hf).abs() < 1e-3,
            "got {} expected {}",
            res.absorption_hf,
            expected_hf
        );
        assert!(res.absorption_hf > res.absorption_broadband);
    }

    #[test]
    fn test_analytic_slab_intersection_exactness() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        let bot_slab = pack_voxel(MAT_STONE, MAT_STONE, SHAPE_BOTTOM_SLAB, true, true, 0);
        let top_slab = pack_voxel(MAT_STONE, MAT_STONE, SHAPE_TOP_SLAB, true, true, 0);
        set_block(&mut world, 4, 2, 0, bot_slab);
        set_block(&mut world, 8, 2, 0, top_slab);

        // Ray at y=2.25 hits bottom slab (length 1.0) and misses top slab
        let r_low = trace_permeation_ray(&world.grid, &world.lut, 0.5, 2.25, 0.5, 1.0, 0.0, 0.0, 12.0, 20.0);
        let stone_bb = world.lut.absorption_broadband[MAT_STONE as usize];
        assert!((r_low.absorption_broadband - stone_bb).abs() < 1e-3);

        // Ray at y=2.75 misses bottom slab and hits top slab (length 1.0)
        let r_high = trace_permeation_ray(&world.grid, &world.lut, 0.5, 2.75, 0.5, 1.0, 0.0, 0.0, 12.0, 20.0);
        assert!((r_high.absorption_broadband - stone_bb).abs() < 1e-3);

        // First-hit ray downward onto bottom slab hits at y = 2.5 with +Y normal!
        let down = trace_first_hit(&world.grid, &world.lut, 4.5, 4.0, 0.5, 0.0, -1.0, 0.0, 10.0);
        assert!(down.hit);
        assert!((down.hit_y - 2.5).abs() < 1e-3, "expected hit_y=2.5 got {}", down.hit_y);
        assert!((down.normal_y - 1.0).abs() < 1e-3);
    }

    #[test]
    fn test_partial_and_thin_pane_shapes() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        set_block(&mut world, 3, 2, 0, pack_voxel(MAT_STONE, MAT_STONE, SHAPE_THIN_PANE, true, true, 0));
        set_block(&mut world, 6, 2, 0, pack_voxel(MAT_STONE, MAT_STONE, SHAPE_PARTIAL, true, true, 0));
        let r = trace_permeation_ray(&world.grid, &world.lut, 0.5, 2.5, 0.5, 1.0, 0.0, 0.0, 10.0, 20.0);
        let expected = (0.35 + 0.55) * world.lut.absorption_broadband[MAT_STONE as usize];
        assert!((r.absorption_broadband - expected).abs() < 1e-3);
    }

    #[test]
    fn test_simd_batch4_and_batch8_match_scalar() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        for y in 0..6 {
            for z in -6..=6 {
                set_block(&mut world, 4, y, z, stone_cube());
                set_block(&mut world, 5, y, z, wool_cube());
            }
        }
        let tx = [10.0, 11.0, 12.0, 13.0, 9.5, 10.5, 14.0, 2.0];
        let ty = [2.0, 2.5, 3.0, 1.5, 4.0, 2.2, 1.8, 2.5];
        let tz = [-3.0, -1.0, 0.5, 2.0, 4.0, -2.5, 1.2, 0.0];

        let (gbb8, ghf8, _) = trace_permeation_batch8(&world.grid, &world.lut, 0.5, 2.5, 0.5, tx, ty, tz, 0xFF, 10.0, 0.4);
        let (gbb4, ghf4, _) = trace_permeation_batch4(
            &world.grid, &world.lut, 0.5, 2.5, 0.5,
            [tx[0], tx[1], tx[2], tx[3]],
            [ty[0], ty[1], ty[2], ty[3]],
            [tz[0], tz[1], tz[2], tz[3]],
            0x0F, 10.0, 0.4,
        );

        for i in 0..8 {
            let dx = tx[i] - 0.5;
            let dy = ty[i] - 2.5;
            let dz = tz[i] - 0.5;
            let dist = (dx * dx + dy * dy + dz * dz).sqrt();
            let s = trace_permeation_ray(
                &world.grid, &world.lut, 0.5, 2.5, 0.5,
                dx / dist, dy / dist, dz / dist, dist, 10.0,
            );
            let s_bb = 0.4f32.powf(s.absorption_broadband);
            let s_hf = 0.4f32.powf(s.absorption_hf);
            assert!((gbb8[i] - s_bb).abs() < 1e-5);
            assert!((ghf8[i] - s_hf).abs() < 1e-5);
            if i < 4 {
                assert!((gbb4[i] - s_bb).abs() < 1e-5);
                assert!((ghf4[i] - s_hf).abs() < 1e-5);
            }
        }
    }

    #[test]
    fn test_spatial_cache_mob_farm_and_epoch_invalidation() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        for y in 0..=4 {
            for z in -3..=3 {
                set_block(&mut world, 6, y, z, stone_cube());
            }
        }
        let mut sources = Vec::with_capacity(64);
        for i in 0..64u64 {
            let x = 10.2 + ((i % 4) as f32) * 0.45;
            let y = 1.5 + (((i / 16) % 2) as f32) * 0.3;
            let z = -0.8 + (((i / 4) % 4) as f32) * 0.45;
            sources.push((i + 1, x, y, z, 64.0));
        }

        let fin = make_frame_in(1, 0.5, 2.5, 0.5, &sources, ENGINE_FLAG_DISABLE_AMORTIZATION);
        let mut fout = vec![0u8; FRAME_OUT_HEADER_BYTES + 64 * SOURCE_OUT_STRIDE];
        assert_eq!(world.tick_frame(&fin, &mut fout), STATUS_OK);
        let hits1 = r_u32(&fout, 16);
        let misses1 = r_u32(&fout, 20);
        assert!(hits1 >= 55, "expected high intra-frame cache hit rate on 4x4 pen, got hits={hits1} misses={misses1}");

        // Second tick within TTL & same listener -> 100% cache hits
        let fin2 = make_frame_in(2, 0.5, 2.5, 0.5, &sources, ENGINE_FLAG_DISABLE_AMORTIZATION);
        assert_eq!(world.tick_frame(&fin2, &mut fout), STATUS_OK);
        assert_eq!(r_u32(&fout, 16), 64);
        assert_eq!(r_u32(&fout, 20), 0);

        // Mutate a block in the wall -> epoch invalidates cache!
        set_block(&mut world, 6, 2, 0, 0);
        let fin3 = make_frame_in(3, 0.5, 2.5, 0.5, &sources, ENGINE_FLAG_DISABLE_AMORTIZATION);
        assert_eq!(world.tick_frame(&fin3, &mut fout), STATUS_OK);
        assert!(r_u32(&fout, 20) > 0, "world mutation must invalidate spatial cache");
    }

    #[test]
    fn test_hybrid_reverb_cave_vs_outdoor_source() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        // Build an enclosed stone cave around (20, 4, 0) from x=[15..25], y=[0..8], z=[-5..5]
        for x in 15..=25 {
            for y in 0..=8 {
                for z in -5..=5 {
                    let wall = x == 15 || x == 25 || y == 0 || y == 8 || z == -5 || z == 5;
                    // Leave a small doorway at x=15, y=2..4, z=-1..1
                    let door = x == 15 && (2..=4).contains(&y) && (-1..=1).contains(&z);
                    if wall && !door {
                        set_block(&mut world, x, y, z, stone_cube());
                    }
                }
            }
        }
        // Listener outside at (10, 3, 0); source 1 inside cave (20, 3, 0); source 2 in open air (-10, 3, 0)
        let sources = [(1, 20.0, 3.0, 0.0, 64.0), (2, -10.0, 3.0, 0.0, 64.0)];
        let fin = make_frame_in(1, 10.0, 3.0, 0.0, &sources, ENGINE_FLAG_DISABLE_AMORTIZATION);
        let mut fout = vec![0u8; FRAME_OUT_HEADER_BYTES + 2 * SOURCE_OUT_STRIDE];
        assert_eq!(world.tick_frame(&fin, &mut fout), STATUS_OK);

        let cave_send_sum = r_f32(&fout, FRAME_OUT_HEADER_BYTES + 16)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + 20)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + 24)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + 28);
        let outdoor_send_sum = r_f32(&fout, FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE + 16)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE + 20)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE + 24)
            + r_f32(&fout, FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE + 28);
        assert!(
            cave_send_sum > outdoor_send_sum + 0.3,
            "cave source should have much stronger 4-band reverb than outdoor: cave={cave_send_sum}, outdoor={outdoor_send_sum}"
        );
    }

    #[test]
    fn test_stone_cave_vs_wool_room_reverb_contrast() {
        let mut stone_room = AcousticWorld::new(MaterialLut::default());
        let mut wool_room = AcousticWorld::new(MaterialLut::default());
        for x in -6..=6 {
            for y in 0..=8 {
                for z in -6..=6 {
                    if x == -6 || x == 6 || y == 0 || y == 8 || z == -6 || z == 6 {
                        set_block(&mut stone_room, x, y, z, stone_cube());
                        set_block(&mut wool_room, x, y, z, wool_cube());
                    }
                }
            }
        }
        let srcs = [(1u64, 3.0, 2.5, 0.0, 64.0)];
        let fin = make_frame_in(1, -2.0, 2.5, 0.0, &srcs, ENGINE_FLAG_DISABLE_AMORTIZATION);
        let mut out_stone = vec![0u8; FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE];
        let mut out_wool = vec![0u8; FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE];
        assert_eq!(stone_room.tick_frame(&fin, &mut out_stone), STATUS_OK);
        assert_eq!(wool_room.tick_frame(&fin, &mut out_wool), STATUS_OK);

        let stone_late = r_f32(&out_stone, FRAME_OUT_HEADER_BYTES + 24)
            + r_f32(&out_stone, FRAME_OUT_HEADER_BYTES + 28);
        let wool_late = r_f32(&out_wool, FRAME_OUT_HEADER_BYTES + 24)
            + r_f32(&out_wool, FRAME_OUT_HEADER_BYTES + 28);
        assert!(
            stone_late > wool_late + 0.25,
            "stone room late reverb ({stone_late}) must dramatically exceed wool room ({wool_late})"
        );
    }

    #[test]
    fn test_diagonal_dda_exact_sqrt3_and_corridor_diffraction() {
        // 1. Diagonal ray straight through unit stone cube at (2, 2, 2) -> exact length sqrt(3)
        let mut world = AcousticWorld::new(MaterialLut::default());
        set_block(&mut world, 2, 2, 2, stone_cube());
        let inv_s3 = 1.0 / 3.0_f32.sqrt();
        let res = trace_permeation_ray(
            &world.grid,
            &world.lut,
            0.5,
            0.5,
            0.5,
            inv_s3,
            inv_s3,
            inv_s3,
            8.0,
            20.0,
        );
        let expected_bb = 3.0_f32.sqrt() * world.lut.absorption_broadband[MAT_STONE as usize];
        assert!(
            (res.absorption_broadband - expected_bb).abs() < 2e-3,
            "diagonal cube absorption mismatch: got {} expected {}",
            res.absorption_broadband,
            expected_bb
        );

        // 2. Occluding wall with doorway on +Z side bends virtual direction smoothly toward +Z
        let mut w2 = AcousticWorld::new(MaterialLut::default());
        for y in 0..=5 {
            for z in -6..=1 {
                set_block(&mut w2, 4, y, z, stone_cube());
            }
        }
        // Listener at (0.5, 2.5, 0.0), source behind wall at (8.5, 2.5, 0.0); open doorway at z >= 2
        let srcs = [(77u64, 8.5, 2.5, 0.0, 64.0)];
        let fin = make_frame_in(1, 0.5, 2.5, 0.0, &srcs, ENGINE_FLAG_DISABLE_AMORTIZATION);
        let mut fout = vec![0u8; FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE];
        assert_eq!(w2.tick_frame(&fin, &mut fout), STATUS_OK);
        let virt_z = r_f32(&fout, FRAME_OUT_HEADER_BYTES + 56);
        assert!(
            virt_z > 0.3,
            "expected virtual_z to bend toward doorway (+Z), got {virt_z}"
        );
    }

    #[test]
    fn test_edge_cases_and_validation_never_panic() {
        let mut world = AcousticWorld::new(MaterialLut::default());

        // Extreme negative/positive coordinates (Y < -64, Y > 320, world border)
        set_block(&mut world, 29_999_990, -120, -29_999_990, stone_cube());
        set_block(&mut world, 10, 420, 10, stone_cube());

        // ABI mismatch
        let mut bad_abi = vec![0u8; FRAME_IN_HEADER_BYTES];
        w_u32(&mut bad_abi, 0, 999);
        let mut fout = vec![0u8; FRAME_OUT_HEADER_BYTES];
        assert_eq!(world.tick_frame(&bad_abi, &mut fout), STATUS_ERR_ABI_MISMATCH);

        // Buffer too small
        let small = vec![0u8; 32];
        assert_eq!(world.tick_frame(&small, &mut fout), STATUS_ERR_BUFFER_TOO_SMALL);

        // NaN listener -> clean error
        let fin_nan = make_frame_in(1, f32::NAN, 0.0, 0.0, &[], 0);
        assert_eq!(world.tick_frame(&fin_nan, &mut fout), STATUS_ERR_INVALID_INPUT);

        // 0 sources -> OK
        let fin0 = make_frame_in(1, 0.0, 64.0, 0.0, &[], 0);
        assert_eq!(world.tick_frame(&fin0, &mut fout), STATUS_OK);
        assert_eq!(r_u32(&fout, 8), 0);

        // 512 sources including NaN/Inf/same-position sources -> OK, all outputs finite
        let mut srcs = Vec::with_capacity(MAX_SOURCES);
        for i in 0..MAX_SOURCES {
            if i == 0 {
                srcs.push((1, f32::NAN, f32::INFINITY, 0.0, 64.0));
            } else if i == 1 {
                srcs.push((2, 0.0, 64.0, 0.0, 64.0)); // exact listener pos (zero vector)
            } else {
                srcs.push(((i + 1) as u64, (i as f32) * 0.1, 64.0, -3.0, 64.0));
            }
        }
        let fin512 = make_frame_in(2, 0.0, 64.0, 0.0, &srcs, 0);
        let mut fout512 = vec![0u8; FRAME_OUT_HEADER_BYTES + MAX_SOURCES * SOURCE_OUT_STRIDE];
        assert_eq!(world.tick_frame(&fin512, &mut fout512), STATUS_OK);
        assert_eq!(r_u32(&fout512, 8), MAX_SOURCES as u32);
        for i in 0..MAX_SOURCES {
            let off = FRAME_OUT_HEADER_BYTES + i * SOURCE_OUT_STRIDE;
            for f in (8..68).step_by(4) {
                let val = r_f32(&fout512, off + f);
                assert!(val.is_finite(), "non-finite output at source {i} field {f}: {val}");
            }
        }
    }

    #[test]
    fn test_overworld_24_sections_no_vertical_eviction() {
        let mut world = AcousticWorld::new(MaterialLut::default());
        let stone = stone_cube();

        // Build a closed 12x8x12 stone room with a 2-block dividing wall in section sy=-2 (y=-32..-17)
        // AND a stone room in sy=0 (y=0..15), then upload all 24 Overworld vertical sections sy=-4..+19
        // in ascending order (mirroring LevelChunk upload where sky sections sy=12..19 follow terrain).
        let mut cave_voxels = [AIR; SECTION_VOXEL_COUNT];
        let mut cave_mask = 0u64;
        for y in 2..=10 {
            for z in 2..=13 {
                for x in 2..=13 {
                    let is_shell = x == 2 || x == 13 || y == 2 || y == 10 || z == 2 || z == 13;
                    let is_divider = (x == 7 || x == 8) && y > 2 && y < 10 && z > 2 && z < 13;
                    if is_shell || is_divider {
                        cave_voxels[voxel_index(x, y, z)] = stone;
                        cave_mask |= 1u64 << macro_bit_index(x, y, z);
                    }
                }
            }
        }

        for sy in -4..=19 {
            if sy == -2 || sy == 0 {
                world.grid.upload_section_slice(0, sy, 0, cave_mask, Some(&cave_voxels));
            } else {
                world.grid.upload_section_slice(0, sy, 0, 0, None);
            }
        }

        // Verify terrain at both sy=-2 (y=-26) and sy=0 (y=6) survived sky upload at sy=12..19
        assert_eq!(world.grid.get_voxel(7, -26, 7), stone);
        assert_eq!(world.grid.get_voxel(7, 6, 7), stone);

        // 1. Deepslate Trial Chamber / cave (sy = -2, y = -26): source behind 2-block stone divider
        let srcs_deep = [(501u64, 10.5, -26.5, 7.5, 64.0)];
        let fin_deep = make_frame_in(1, 4.5, -26.5, 7.5, &srcs_deep, ENGINE_FLAG_DISABLE_AMORTIZATION);
        let mut fout = vec![0u8; FRAME_OUT_HEADER_BYTES + SOURCE_OUT_STRIDE];
        assert_eq!(world.tick_frame(&fin_deep, &mut fout), STATUS_OK);
        let off = FRAME_OUT_HEADER_BYTES;
        let dg_deep = r_f32(&fout, off + 8);
        let cut_deep = r_f32(&fout, off + 12);
        let occ_deep = r_f32(&fout, off + 60);
        assert!(occ_deep > 0.75, "expected strong occlusion at sy=-2, got {occ_deep}");
        assert!(dg_deep < 0.6 && cut_deep < 0.35, "expected muffled sound at sy=-2, got dg={dg_deep}, cut={cut_deep}");

        // 2. Surface stone room (sy = 0, y = 6): source in same chamber -> strong 4-bus reverb
        let srcs_surf = [(502u64, 5.5, 6.5, 9.5, 64.0)];
        let fin_surf = make_frame_in(2, 4.5, 6.5, 5.5, &srcs_surf, ENGINE_FLAG_DISABLE_AMORTIZATION);
        assert_eq!(world.tick_frame(&fin_surf, &mut fout), STATUS_OK);
        let rev_sum = r_f32(&fout, off + 16) + r_f32(&fout, off + 20) + r_f32(&fout, off + 24) + r_f32(&fout, off + 28);
        assert!(rev_sum > 0.4, "expected strong 4-bus reverb at sy=0 after full 24-section upload, got {rev_sum}");
    }
}
