use criterion::{black_box, criterion_group, criterion_main, Criterion};
use spp_native::engine::AcousticWorld;
use spp_native::protocol::{
    w_f32, w_u32, w_u64, ABI_VERSION, FRAME_IN_HEADER_BYTES, FRAME_OUT_HEADER_BYTES,
    LISTENER_FLAG_PERMEATION, LISTENER_FLAG_REVERB, SOURCE_IN_STRIDE, SOURCE_OUT_STRIDE,
};
use spp_native::voxel::{pack_voxel, MaterialLut, MAT_STONE, MAT_WOOD, SHAPE_FULL_CUBE};

fn set_block(world: &mut AcousticWorld, x: i32, y: i32, z: i32, packed: u16) {
    let mut buf = [0u8; 16];
    buf[0..4].copy_from_slice(&x.to_le_bytes());
    buf[4..8].copy_from_slice(&y.to_le_bytes());
    buf[8..12].copy_from_slice(&z.to_le_bytes());
    buf[12..14].copy_from_slice(&packed.to_le_bytes());
    world.grid.update_blocks_batch(1, &buf);
}

fn make_frame_in(
    tick: u64,
    lx: f32,
    ly: f32,
    lz: f32,
    rays: u32,
    bounces: u32,
    sources: &[(u64, f32, f32, f32, f32)],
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
    w_u32(&mut buf, 48, rays);
    w_u32(&mut buf, 52, bounces);
    w_f32(&mut buf, 56, 0.9);
    w_f32(&mut buf, 60, 0.4);
    w_f32(&mut buf, 64, 6.0);
    w_f32(&mut buf, 68, 0.25);
    w_f32(&mut buf, 72, 5.0);
    w_f32(&mut buf, 76, 10.0);
    w_f32(&mut buf, 80, 2.0);
    w_f32(&mut buf, 84, 2.0);
    w_f32(&mut buf, 88, 0.2);
    w_f32(&mut buf, 92, 0.003);
    w_f32(&mut buf, 96, 343.0);
    w_f32(&mut buf, 100, 0.161);
    w_f32(&mut buf, 104, 1.0);
    w_f32(&mut buf, 108, 0.7);
    w_u64(&mut buf, 112, 42);
    w_f32(&mut buf, 120, 0.35);
    w_u32(&mut buf, 124, 0);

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

fn bench_scenarios(c: &mut Criterion) {
    let stone = pack_voxel(MAT_STONE, MAT_STONE, SHAPE_FULL_CUBE, true, true, 0);
    let wood = pack_voxel(MAT_WOOD, MAT_WOOD, SHAPE_FULL_CUBE, true, true, 0);

    // Scenario A: Open field (16 sources <= 64 blocks)
    let mut world_a = AcousticWorld::new(MaterialLut::default());
    for x in -70..=70 {
        for z in -70..=70 {
            set_block(&mut world_a, x, 0, z, stone);
        }
    }
    let src_a: Vec<_> = (0..16u64)
        .map(|i| {
            let ang = (std::f32::consts::TAU * i as f32) / 16.0;
            let dist = 8.0 + ((i % 4) as f32) * 16.0;
            (i + 1, ang.cos() * dist, 2.0, ang.sin() * dist, 64.0)
        })
        .collect();
    let mut out_a = vec![0u8; FRAME_OUT_HEADER_BYTES + src_a.len() * SOURCE_OUT_STRIDE];
    let mut tick_a = 1u64;
    c.bench_function("scenario_a_open_field_64x4_16src", |b| {
        b.iter(|| {
            tick_a += 1;
            let fin = make_frame_in(tick_a, 0.0, 2.62, 0.0, 64, 4, &src_a);
            black_box(world_a.tick_frame(black_box(&fin), black_box(&mut out_a)));
        })
    });

    // Scenario B: Cave + 6-block stone wall (16 sources)
    let mut world_b = AcousticWorld::new(MaterialLut::default());
    for x in -18..=18 {
        for y in -2..=14 {
            for z in -14..=14 {
                let inside = (-14..=14).contains(&x) && (1..=10).contains(&y) && (-10..=10).contains(&z);
                if !inside || ((3..=8).contains(&x) && (1..=10).contains(&y) && (-10..=10).contains(&z)) {
                    set_block(&mut world_b, x, y, z, stone);
                }
            }
        }
    }
    let src_b: Vec<_> = (0..16u64)
        .map(|i| {
            let z = -8.0 + ((i % 8) as f32) * 2.2;
            let x = if i < 8 { 11.0 } else { 12.5 };
            (i + 1, x, 2.0 + (i % 3) as f32, z, 64.0)
        })
        .collect();
    let mut out_b = vec![0u8; FRAME_OUT_HEADER_BYTES + src_b.len() * SOURCE_OUT_STRIDE];
    let mut tick_b = 1u64;
    c.bench_function("scenario_b_cave_6blk_wall_64x4_16src", |b| {
        b.iter(|| {
            tick_b += 1;
            let fin = make_frame_in(tick_b, 0.0, 2.62, 0.0, 64, 4, &src_b);
            black_box(world_b.tick_frame(black_box(&fin), black_box(&mut out_b)));
        })
    });

    // Scenario C: 64-mob farm in 4x4 pen (64 rays x 4 bounces + 64 sources)
    let mut world_c = AcousticWorld::new(MaterialLut::default());
    for x in -40..=40 {
        for z in -40..=40 {
            set_block(&mut world_c, x, 0, z, stone);
        }
    }
    for x in 10..=14 {
        set_block(&mut world_c, x, 1, -2, wood);
        set_block(&mut world_c, x, 1, 2, wood);
    }
    for z in -2..=2 {
        set_block(&mut world_c, 10, 1, z, wood);
        set_block(&mut world_c, 14, 1, z, wood);
    }
    let src_c: Vec<_> = (0..64u64)
        .map(|i| {
            let x = 10.5 + ((i % 8) as f32) * 0.38;
            let y = 1.2 + (((i / 32) % 2) as f32) * 0.4;
            let z = -1.5 + (((i / 8) % 4) as f32) * 0.75;
            (i + 1, x, y, z, 64.0)
        })
        .collect();
    let mut out_c = vec![0u8; FRAME_OUT_HEADER_BYTES + src_c.len() * SOURCE_OUT_STRIDE];
    let mut tick_c = 1u64;
    c.bench_function("scenario_c_mob_farm_64x4_64src", |b| {
        b.iter(|| {
            tick_c += 1;
            let fin = make_frame_in(tick_c, 0.0, 2.62, 0.0, 64, 4, &src_c);
            black_box(world_c.tick_frame(black_box(&fin), black_box(&mut out_c)));
        })
    });
}

criterion_group!(benches, bench_scenarios);
criterion_main!(benches);
