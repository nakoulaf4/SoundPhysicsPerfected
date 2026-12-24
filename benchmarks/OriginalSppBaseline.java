import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Faithful standalone synthetic baseline mirroring original SoundPhysicsPerfected RaycastingHelper:
 * - Per-ray bouncing loop with Minecraft-style ClipContext/BlockHitResult/Vec3/BlockPos/AABB allocations
 * - castBlueRay (reverb surface analysis + LOS back to player)
 * - castRedRay called at origin and every bounce across all active sources
 * - countBlocksBetween using permeationStepSize = 0.0625 linear stepping inside hit block AABBs
 * - ConcurrentHashMap + CopyOnWriteArrayList accumulation + calculateWeightedAverages
 */
public final class OriginalSppBaseline {

    static final class Vec3 {
        final double x, y, z;
        static final Vec3 ZERO = new Vec3(0, 0, 0);

        Vec3(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        Vec3 add(Vec3 o) { return new Vec3(x + o.x, y + o.y, z + o.z); }
        Vec3 subtract(Vec3 o) { return new Vec3(x - o.x, y - o.y, z - o.z); }
        Vec3 scale(double s) { return new Vec3(x * s, y * s, z * s); }
        double dot(Vec3 o) { return x * o.x + y * o.y + z * o.z; }
        double length() { return Math.sqrt(x * x + y * y + z * z); }
        double distanceTo(Vec3 o) {
            double dx = o.x - x, dy = o.y - y, dz = o.z - z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        Vec3 normalize() {
            double len = length();
            return len < 1e-9 ? ZERO : new Vec3(x / len, y / len, z / len);
        }
    }

    static final class BlockPos {
        final int x, y, z;
        BlockPos(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof BlockPos p)) return false;
            return x == p.x && y == p.y && z == p.z;
        }
        @Override public int hashCode() { return (y + z * 31) * 31 + x; }
    }

    static final class AABB {
        final double minX, minY, minZ, maxX, maxY, maxZ;
        AABB(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            this.minX = minX; this.minY = minY; this.minZ = minZ;
            this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
        }
        boolean contains(Vec3 p) {
            return p.x >= minX && p.x < maxX && p.y >= minY && p.y < maxY && p.z >= minZ && p.z < maxZ;
        }
    }

    enum Face {
        DOWN(0, -1, 0), UP(0, 1, 0), NORTH(0, 0, -1), SOUTH(0, 0, 1), WEST(-1, 0, 0), EAST(1, 0, 0);
        final int nx, ny, nz;
        Face(int nx, int ny, int nz) { this.nx = nx; this.ny = ny; this.nz = nz; }
    }

    static final class BlockHitResult {
        final boolean hit;
        final Vec3 location;
        final BlockPos blockPos;
        final Face direction;
        BlockHitResult(boolean hit, Vec3 location, BlockPos blockPos, Face direction) {
            this.hit = hit; this.location = location; this.blockPos = blockPos; this.direction = direction;
        }
    }

    static final class ClipContext {
        final Vec3 from, to;
        ClipContext(Vec3 from, Vec3 to) { this.from = from; this.to = to; }
    }

    static final class SoundSourceData {
        final int id;
        final Vec3 position;
        SoundSourceData(int id, Vec3 position) { this.id = id; this.position = position; }
    }

    static final class RaycastResult {
        final double totalDistance;
        final Vec3 initialDirection;
        final SoundSourceData entity;
        RaycastResult(double totalDistance, Vec3 initialDirection, SoundSourceData entity) {
            this.totalDistance = totalDistance; this.initialDirection = initialDirection; this.entity = entity;
        }
    }

    static final class RayHitData {
        final RaycastResult rayResult;
        final Vec3 direction;
        final double weight;
        final double muffleFac;
        final int bounces;
        RayHitData(RaycastResult rayResult, Vec3 direction, double weight, double muffleFac, int bounces) {
            this.rayResult = rayResult; this.direction = direction; this.weight = weight;
            this.muffleFac = muffleFac; this.bounces = bounces;
        }
    }

    static final class AveragedSoundData {
        final SoundSourceData soundEntity;
        final Vec3 averageDirection;
        final double averageDistance;
        final double totalWeight;
        final int rayCount;
        final double averageMuffle;
        AveragedSoundData(SoundSourceData soundEntity, Vec3 averageDirection, double averageDistance,
                          double totalWeight, int rayCount, double averageMuffle) {
            this.soundEntity = soundEntity; this.averageDirection = averageDirection;
            this.averageDistance = averageDistance; this.totalWeight = totalWeight;
            this.rayCount = rayCount; this.averageMuffle = averageMuffle;
        }
    }

    /** Dense 160x64x160 world [-80..79, -16..47, -80..79] backed by byte array (0=air, 1=stone, 2=wood) */
    static final class MockWorld {
        static final int MIN_X = -80, MIN_Y = -16, MIN_Z = -80;
        static final int SIZE_X = 160, SIZE_Y = 64, SIZE_Z = 160;
        final byte[] blocks = new byte[SIZE_X * SIZE_Y * SIZE_Z];

        void setBlock(int x, int y, int z, byte mat) {
            int ix = x - MIN_X, iy = y - MIN_Y, iz = z - MIN_Z;
            if (ix < 0 || ix >= SIZE_X || iy < 0 || iy >= SIZE_Y || iz < 0 || iz >= SIZE_Z) return;
            blocks[(iy * SIZE_Z + iz) * SIZE_X + ix] = mat;
        }

        byte getBlock(int x, int y, int z) {
            int ix = x - MIN_X, iy = y - MIN_Y, iz = z - MIN_Z;
            if (ix < 0 || ix >= SIZE_X || iy < 0 || iy >= SIZE_Y || iz < 0 || iz >= SIZE_Z) return 0;
            return blocks[(iy * SIZE_Z + iz) * SIZE_X + ix];
        }

        double getExplosionResistance(byte mat) {
            return switch (mat) {
                case 1 -> 6.0; // stone
                case 2 -> 2.0; // wood
                default -> 0.0;
            };
        }

        /** Mirrors vanilla BlockGetter.traverseBlocks + clip */
        BlockHitResult clip(ClipContext ctx) {
            Vec3 from = ctx.from;
            Vec3 to = ctx.to;
            double dx = to.x - from.x;
            double dy = to.y - from.y;
            double dz = to.z - from.z;
            if (dx * dx + dy * dy + dz * dz < 1e-12) {
                return new BlockHitResult(false, to, new BlockPos((int) Math.floor(to.x), (int) Math.floor(to.y), (int) Math.floor(to.z)), Face.UP);
            }
            double sx = from.x + dx * 1e-7;
            double sy = from.y + dy * 1e-7;
            double sz = from.z + dz * 1e-7;
            int bx = (int) Math.floor(sx);
            int by = (int) Math.floor(sy);
            int bz = (int) Math.floor(sz);

            int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
            int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
            int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

            double tDeltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
            double tDeltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
            double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);

            double fracX = sx - bx;
            double fracY = sy - by;
            double fracZ = sz - bz;
            double tMaxX = stepX == 0 ? Double.MAX_VALUE : tDeltaX * (stepX > 0 ? (1.0 - fracX) : fracX);
            double tMaxY = stepY == 0 ? Double.MAX_VALUE : tDeltaY * (stepY > 0 ? (1.0 - fracY) : fracY);
            double tMaxZ = stepZ == 0 ? Double.MAX_VALUE : tDeltaZ * (stepZ > 0 ? (1.0 - fracZ) : fracZ);

            if (getBlock(bx, by, bz) != 0) {
                return new BlockHitResult(true, new Vec3(sx, sy, sz), new BlockPos(bx, by, bz), Face.UP);
            }

            Face lastFace = Face.UP;
            double t = 0.0;
            while (tMaxX <= 1.0 || tMaxY <= 1.0 || tMaxZ <= 1.0) {
                if (tMaxX < tMaxY) {
                    if (tMaxX < tMaxZ) {
                        bx += stepX;
                        t = tMaxX;
                        tMaxX += tDeltaX;
                        lastFace = stepX > 0 ? Face.WEST : Face.EAST;
                    } else {
                        bz += stepZ;
                        t = tMaxZ;
                        tMaxZ += tDeltaZ;
                        lastFace = stepZ > 0 ? Face.NORTH : Face.SOUTH;
                    }
                } else {
                    if (tMaxY < tMaxZ) {
                        by += stepY;
                        t = tMaxY;
                        tMaxY += tDeltaY;
                        lastFace = stepY > 0 ? Face.DOWN : Face.UP;
                    } else {
                        bz += stepZ;
                        t = tMaxZ;
                        tMaxZ += tDeltaZ;
                        lastFace = stepZ > 0 ? Face.NORTH : Face.SOUTH;
                    }
                }
                // Vanilla BlockGetter.traverseBlocks checks BlockPos via MutableBlockPos, allocates BlockHitResult on hit
                if (getBlock(bx, by, bz) != 0) {
                    Vec3 hitLoc = new Vec3(from.x + dx * t, from.y + dy * t, from.z + dz * t);
                    return new BlockHitResult(true, hitLoc, new BlockPos(bx, by, bz), lastFace);
                }
            }
            return new BlockHitResult(false, to, new BlockPos(bx, by, bz), lastFace);
        }
    }

    static Vec3[] generateRayDirections(int numRays) {
        Vec3[] dirs = new Vec3[numRays];
        double goldenRatio = (1.0 + Math.sqrt(5.0)) / 2.0;
        for (int i = 0; i < numRays; i++) {
            double theta = 2.0 * Math.PI * i / goldenRatio;
            double phi = Math.acos(1.0 - 2.0 * (i + 0.5) / numRays);
            dirs[i] = new Vec3(Math.sin(phi) * Math.cos(theta), Math.cos(phi), Math.sin(phi) * Math.sin(theta));
        }
        return dirs;
    }

    static double countBlocksBetween(MockWorld world, Vec3 start, Vec3 end, double maxBlocksPermeated, double step) {
        double totalDistanceInBlocks = 0.0;
        Vec3 currentStart = start;
        BlockPos endBlockPos = new BlockPos((int) Math.floor(end.x), (int) Math.floor(end.y), (int) Math.floor(end.z));
        double totalRayDist = end.distanceTo(start);

        while (totalDistanceInBlocks < maxBlocksPermeated) {
            BlockHitResult hit = world.clip(new ClipContext(currentStart, end));
            if (!hit.hit) break;
            BlockPos hitBlockPos = hit.blockPos;
            if (hitBlockPos.equals(endBlockPos)) break;

            Vec3 direction = end.subtract(currentStart).normalize();
            AABB blockBounds = new AABB(
                    hitBlockPos.x, hitBlockPos.y, hitBlockPos.z,
                    hitBlockPos.x + 1, hitBlockPos.y + 1, hitBlockPos.z + 1
            );
            if (blockBounds.contains(end)) break;

            Vec3 exitPoint = hit.location;
            int guard = 0;
            while (blockBounds.contains(exitPoint) && guard++ < 64) {
                exitPoint = exitPoint.add(direction.scale(step));
            }
            if (currentStart.distanceTo(start) >= totalRayDist) break;

            double distanceInBlock = hit.location.distanceTo(exitPoint);
            byte mat = world.getBlock((int) Math.floor(hit.location.x), (int) Math.floor(hit.location.y), (int) Math.floor(hit.location.z));
            double absorptionIndex = mat == 0 ? 1.0 : Math.min(world.getExplosionResistance(mat) / 6.0, 5.0);
            totalDistanceInBlocks += distanceInBlock * absorptionIndex;

            currentStart = exitPoint.add(direction.scale(0.01));
        }
        return totalDistanceInBlocks;
    }

    static final class OriginalRunner {
        final int raysCast;
        final int raysBounced;
        final int maxRayLengthChunks = 4;
        final double bounceAbsorptionMultiplier = 0.9;
        final double permeationAbsorption = 0.4;
        final double maxBlocksPermeated = 3.0;
        final double permeationStepSize = 0.0625;
        final Vec3[] directions;

        final AtomicReference<Double> distanceFromWallEcho = new AtomicReference<>(0.0);
        final AtomicReference<Double> distanceFromWallEchoDenom = new AtomicReference<>(0.0);
        final AtomicInteger reverbStrength = new AtomicInteger(0);
        final AtomicInteger reverbDenom = new AtomicInteger(0);
        final AtomicInteger outdoorLeak = new AtomicInteger(0);
        final AtomicInteger outdoorLeakDenom = new AtomicInteger(0);
        final AtomicInteger totalRaysHitSurface = new AtomicInteger(0);
        final AtomicReference<Double> averageAbsorption = new AtomicReference<>(0.0);
        final AtomicInteger totalSurfaceArea = new AtomicInteger(0);

        OriginalRunner(int raysCast, int raysBounced) {
            this.raysCast = raysCast;
            this.raysBounced = raysBounced;
            this.directions = generateRayDirections(raysCast);
        }

        double runTickSingleThreaded(MockWorld world, Vec3 playerEyePos, List<SoundSourceData> sources) {
            distanceFromWallEcho.set(0.0);
            distanceFromWallEchoDenom.set(0.0);
            reverbStrength.set(0);
            reverbDenom.set(0);
            outdoorLeak.set(0);
            outdoorLeakDenom.set(0);
            totalRaysHitSurface.set(0);
            averageAbsorption.set(0.0);
            totalSurfaceArea.set(0);

            ConcurrentHashMap<SoundSourceData, List<RayHitData>> redRaysToTarget = new ConcurrentHashMap<>();
            double maxTotalDistance = 16.0 * maxRayLengthChunks * raysBounced;
            double maxPermeationDist = maxRayLengthChunks * 16.0;

            for (Vec3 dir : directions) {
                Vec3 currentPos = playerEyePos;
                Vec3 currentDirection = dir.normalize();
                Vec3 initialDirection = currentDirection.normalize();
                double remainingDistance = maxTotalDistance;
                double totalDistanceTraveled = 0.0;

                castRedRay(world, playerEyePos, sources, totalDistanceTraveled, initialDirection, -1, maxPermeationDist, redRaysToTarget);

                for (int bounce = 0; bounce <= raysBounced && remainingDistance > 0; bounce++) {
                    double segmentDistance = Math.min(16.0 * maxRayLengthChunks, remainingDistance);
                    Vec3 segmentEnd = currentPos.add(currentDirection.scale(segmentDistance));
                    BlockHitResult blockHit = world.clip(new ClipContext(currentPos, segmentEnd));
                    Vec3 actualEnd = blockHit.hit ? blockHit.location : segmentEnd;

                    double segmentTraveled = currentPos.distanceTo(actualEnd);
                    totalDistanceTraveled += segmentTraveled;
                    totalDistanceTraveled *= 1.0 / bounceAbsorptionMultiplier;

                    if (blockHit.hit) {
                        // castBlueRay
                        Vec3 toPlayer = playerEyePos.subtract(actualEnd).normalize();
                        Vec3 rayStartPos = actualEnd.add(toPlayer.scale(0.1));
                        BlockHitResult blueHit = world.clip(new ClipContext(rayStartPos, playerEyePos));
                        if (bounce <= 2) {
                            byte mat = world.getBlock((int) actualEnd.x, (int) actualEnd.y, (int) actualEnd.z);
                            if (mat != 0) {
                                double abs = Math.min(world.getExplosionResistance(mat) / 6.0, 5.0);
                                double w = 1.0 / Math.max(totalDistanceTraveled, 1.0);
                                averageAbsorption.updateAndGet(c -> c + abs * w);
                                totalSurfaceArea.incrementAndGet();
                            }
                        }
                        reverbDenom.incrementAndGet();
                        if (!blueHit.hit) {
                            final double distNow = totalDistanceTraveled;
                            distanceFromWallEcho.updateAndGet(c -> c + distNow);
                            distanceFromWallEchoDenom.updateAndGet(c -> c + 1.0);
                            reverbStrength.incrementAndGet();
                            initialDirection = rayStartPos.subtract(playerEyePos);
                            totalDistanceTraveled = playerEyePos.distanceTo(rayStartPos) * (1.0 / bounceAbsorptionMultiplier);
                        }

                        castRedRay(world, actualEnd, sources, totalDistanceTraveled, initialDirection, bounce, maxPermeationDist, redRaysToTarget);

                        Face side = blockHit.direction;
                        Vec3 normal = new Vec3(side.nx, side.ny, side.nz);
                        double dot = currentDirection.dot(normal);
                        Vec3 reflected = currentDirection.subtract(normal.scale(2.0 * dot));
                        currentPos = actualEnd.add(reflected.scale(0.01));
                        currentDirection = reflected;
                        remainingDistance -= segmentTraveled;
                        totalRaysHitSurface.incrementAndGet();
                        outdoorLeakDenom.incrementAndGet();
                    } else {
                        Vec3 normal = playerEyePos.subtract(actualEnd).normalize();
                        double dot = currentDirection.dot(normal);
                        Vec3 reflected = currentDirection.subtract(normal.scale(2.0 * dot));
                        currentPos = segmentEnd.add(reflected.scale(0.01));
                        currentDirection = reflected;
                        remainingDistance -= segmentTraveled;
                        outdoorLeak.incrementAndGet();
                        outdoorLeakDenom.incrementAndGet();
                        if (bounce == 0) break;
                    }
                }
            }

            double checksum = 0.0;
            for (Map.Entry<SoundSourceData, List<RayHitData>> entry : redRaysToTarget.entrySet()) {
                double totalWeight = 0.0, wDist = 0.0, wMuffle = 0.0;
                Vec3 wDir = Vec3.ZERO;
                for (RayHitData hit : entry.getValue()) {
                    totalWeight += hit.weight;
                    wDist += hit.rayResult.totalDistance * hit.weight;
                    wMuffle += hit.muffleFac * hit.weight;
                    wDir = wDir.add(hit.rayResult.initialDirection.scale(hit.weight));
                }
                AveragedSoundData avg = totalWeight == 0.0
                        ? new AveragedSoundData(entry.getKey(), wDir, wDist, 0, entry.getValue().size(), 0)
                        : new AveragedSoundData(entry.getKey(), wDir.scale(1.0 / totalWeight).normalize(),
                        wDist / totalWeight, totalWeight, entry.getValue().size(), wMuffle / totalWeight);
                checksum += avg.averageMuffle + avg.averageDistance;
            }
            return checksum;
        }

        private void castRedRay(MockWorld world, Vec3 currentPos, List<SoundSourceData> sources,
                                double currentDistance, Vec3 initialDirection, int bounces,
                                double maxPermeationDist,
                                ConcurrentHashMap<SoundSourceData, List<RayHitData>> redRaysToTarget) {
            for (SoundSourceData s : sources) {
                List<RayHitData> list = redRaysToTarget.computeIfAbsent(s, k -> new CopyOnWriteArrayList<>());
                double distToEntity = currentPos.distanceTo(s.position);
                if (distToEntity + currentDistance > maxPermeationDist) continue;
                double blockCount = countBlocksBetween(world, currentPos, s.position, maxBlocksPermeated, permeationStepSize);
                double permAbs = Math.pow(permeationAbsorption, blockCount);
                double denom = Math.max(distToEntity + currentDistance, 0.1);
                double weight = (permAbs / (denom * denom)) * permAbs;
                RaycastResult res = new RaycastResult(distToEntity, initialDirection, s);
                Vec3 normal = s.position.subtract(currentPos).normalize();
                list.add(new RayHitData(res, normal, weight, permAbs, bounces));
            }
        }
    }

    static MockWorld buildScenarioA_OpenField(List<SoundSourceData> outSources) {
        MockWorld w = new MockWorld();
        for (int x = -70; x <= 70; x++) {
            for (int z = -70; z <= 70; z++) {
                w.setBlock(x, 0, z, (byte) 1);
            }
        }
        Random rng = new Random(42);
        for (int i = 0; i < 16; i++) {
            double angle = (2.0 * Math.PI * i) / 16.0;
            double dist = 8.0 + (i % 4) * 16.0; // 8..56 blocks (up to 64)
            outSources.add(new SoundSourceData(i, new Vec3(Math.cos(angle) * dist, 1.5 + rng.nextDouble(), Math.sin(angle) * dist)));
        }
        return w;
    }

    static MockWorld buildScenarioB_CaveAnd6BlockWall(List<SoundSourceData> outSources) {
        MockWorld w = new MockWorld();
        // Solid stone volume with carved 28x10x20 cave [-14..14, 1..10, -10..10]
        for (int x = -18; x <= 18; x++) {
            for (int y = -2; y <= 14; y++) {
                for (int z = -14; z <= 14; z++) {
                    boolean inside = x >= -14 && x <= 14 && y >= 1 && y <= 10 && z >= -10 && z <= 10;
                    if (!inside) w.setBlock(x, y, z, (byte) 1);
                }
            }
        }
        // 6-block thick stone wall at x in [3..8]
        for (int x = 3; x <= 8; x++) {
            for (int y = 1; y <= 10; y++) {
                for (int z = -10; z <= 10; z++) {
                    w.setBlock(x, y, z, (byte) 1);
                }
            }
        }
        for (int i = 0; i < 16; i++) {
            double z = -8.0 + (i % 8) * 2.2;
            double x = (i < 8) ? 11.0 : 12.5;
            outSources.add(new SoundSourceData(i, new Vec3(x, 2.0 + (i % 3), z)));
        }
        return w;
    }

    static MockWorld buildScenarioC_MobFarm64(List<SoundSourceData> outSources) {
        MockWorld w = new MockWorld();
        // Flat floor + 4x4 wood pen walls centered at (12, 1, 0)
        for (int x = -40; x <= 40; x++) {
            for (int z = -40; z <= 40; z++) {
                w.setBlock(x, 0, z, (byte) 1);
            }
        }
        for (int x = 10; x <= 14; x++) {
            w.setBlock(x, 1, -2, (byte) 2);
            w.setBlock(x, 1, 2, (byte) 2);
        }
        for (int z = -2; z <= 2; z++) {
            w.setBlock(10, 1, z, (byte) 2);
            w.setBlock(14, 1, z, (byte) 2);
        }
        Random rng = new Random(1337);
        for (int i = 0; i < 64; i++) {
            double x = 10.5 + rng.nextDouble() * 3.0;
            double y = 1.2 + rng.nextDouble() * 0.8;
            double z = -1.5 + rng.nextDouble() * 3.0;
            outSources.add(new SoundSourceData(i, new Vec3(x, y, z)));
        }
        return w;
    }

    static void benchmark(String name, OriginalRunner runner, MockWorld world, Vec3 listener, List<SoundSourceData> sources, int warmup, int iters) {
        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();

        double sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink += runner.runTickSingleThreaded(world, listener, sources);
        }

        long[] timesNs = new long[iters];
        long allocBefore = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            sink += runner.runTickSingleThreaded(world, listener, sources);
            timesNs[i] = System.nanoTime() - t0;
        }
        long allocAfter = mx.getThreadAllocatedBytes(tid);
        long bytesPerTick = (allocAfter - allocBefore) / iters;
        double mbPerSecAt20Tps = (bytesPerTick * 20.0) / (1024.0 * 1024.0);

        Arrays.sort(timesNs);
        double sum = 0;
        for (long t : timesNs) sum += t;
        double meanUs = (sum / iters) / 1000.0;
        double p99Us = timesNs[(int) Math.min(iters - 1, Math.ceil(iters * 0.99) - 1)] / 1000.0;

        System.out.printf(Locale.ROOT,
                "%-42s | mean: %9.1f us | p99: %9.1f us | alloc: %7.1f KB/tick (%6.2f MB/s @20tps) [sink=%.1f]%n",
                name, meanUs, p99Us, bytesPerTick / 1024.0, mbPerSecAt20Tps, sink);
    }

    public static void main(String[] args) {
        Vec3 listener = new Vec3(0.0, 2.62, 0.0);

        List<SoundSourceData> srcA = new ArrayList<>();
        MockWorld wA = buildScenarioA_OpenField(srcA);

        List<SoundSourceData> srcB = new ArrayList<>();
        MockWorld wB = buildScenarioB_CaveAnd6BlockWall(srcB);

        List<SoundSourceData> srcC = new ArrayList<>();
        MockWorld wC = buildScenarioC_MobFarm64(srcC);

        System.out.println("=== Original SPP Synthetic Baseline (Single-Thread CPU work & exact TLAB allocations) ===");
        System.out.println("--- Config 1: SPP Default (200 rays x 3 bounces) ---");
        OriginalRunner defRunner = new OriginalRunner(200, 3);
        benchmark("Scenario A: Open Field (16 src, <=64m)", defRunner, wA, listener, srcA, 3, 15);
        benchmark("Scenario B: Cave + 6-blk Wall (16 src)", defRunner, wB, listener, srcB, 3, 15);
        benchmark("Scenario C: 64-Mob Farm 4x4 pen", defRunner, wC, listener, srcC, 2, 10);

        System.out.println("--- Config 2: Target Benchmark Parity (64 rays x 4 bounces) ---");
        OriginalRunner targetRunner = new OriginalRunner(64, 4);
        benchmark("Scenario A: Open Field (16 src, <=64m)", targetRunner, wA, listener, srcA, 5, 25);
        benchmark("Scenario B: Cave + 6-blk Wall (16 src)", targetRunner, wB, listener, srcB, 5, 25);
        benchmark("Scenario C: 64-Mob Farm 4x4 pen", targetRunner, wC, listener, srcC, 3, 15);
    }
}
