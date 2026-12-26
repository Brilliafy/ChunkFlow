package com.cleanroommc.chunkflow.directional;

import com.cleanroommc.chunkflow.config.ModConfig;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.ChunkPos;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class DirectionalChunkHelper {

    public static final AtomicLong TOTAL_CALLS = new AtomicLong(0);
    public static final AtomicLong DIRECTIONAL_BIASED_CALLS = new AtomicLong(0);
    public static final AtomicLong FORWARD_CHUNKS_BOOSTED = new AtomicLong(0);

    // Server-side velocity tracker: EntityPlayerMP often has prevPos == pos and motion == 0
    // during PlayerChunkMap.tick(), so derive smoothed per-tick velocity from observed deltas.
    // Value layout: [lastX, lastZ, lastMs, smoothVx, smoothVz].
    private static final ConcurrentHashMap<UUID, double[]> PLAYER_VEL = new ConcurrentHashMap<>();
    private static final int MAX_TRACKED_PLAYERS = 256;

    public static double[] resolveVelocity(UUID id, double posX, double posZ,
                                           double fallbackVx, double fallbackVz, long nowMs) {
        double fbSq = fallbackVx * fallbackVx + fallbackVz * fallbackVz;
        if (id == null) {
            return new double[]{fallbackVx, fallbackVz};
        }
        if (PLAYER_VEL.size() > MAX_TRACKED_PLAYERS) {
            PLAYER_VEL.clear();
        }
        double[] st = PLAYER_VEL.get(id);
        if (st == null) {
            PLAYER_VEL.put(id, new double[]{posX, posZ, nowMs, fallbackVx, fallbackVz});
            return new double[]{fallbackVx, fallbackVz};
        }
        long dtMs = nowMs - (long) st[2];
        if (fbSq > 1e-6) {
            st[0] = posX;
            st[1] = posZ;
            st[2] = nowMs;
            st[3] = fallbackVx;
            st[4] = fallbackVz;
            return new double[]{fallbackVx, fallbackVz};
        }
        if (dtMs >= 25L && dtMs <= 2000L) {
            double scale = 50.0 / dtMs;
            double dvx = (posX - st[0]) * scale;
            double dvz = (posZ - st[1]) * scale;
            // Blend lightly for smooth forward-cone steering; clamp teleports (> 8 blocks/tick).
            if (dvx * dvx + dvz * dvz <= 64.0) {
                st[3] = st[3] * 0.4 + dvx * 0.6;
                st[4] = st[4] * 0.4 + dvz * 0.6;
            } else {
                st[3] = 0.0;
                st[4] = 0.0;
            }
            st[0] = posX;
            st[1] = posZ;
            st[2] = nowMs;
        } else if (dtMs > 2000L) {
            st[0] = posX;
            st[1] = posZ;
            st[2] = nowMs;
            st[3] = 0.0;
            st[4] = 0.0;
        }
        return new double[]{st[3], st[4]};
    }

    public static double getDirectionalDistance(ChunkPos pos, List<EntityPlayerMP> players) {
        TOTAL_CALLS.incrementAndGet();

        double cx = (pos.x << 4) + 8.0;
        double cz = (pos.z << 4) + 8.0;
        double beta = ModConfig.DIRECTIONAL.velocityWeightBeta;
        double thresholdSq = ModConfig.DIRECTIONAL.minVelocityThresholdSq;
        double minEffectiveDist = Double.POSITIVE_INFINITY;
        long nowMs = System.currentTimeMillis();

        for (int i = 0; i < players.size(); i++) {
            EntityPlayerMP player = players.get(i);
            if (player == null) {
                continue;
            }

            double vx;
            double vz;
            net.minecraft.entity.Entity vehicle = player.getRidingEntity();
            if (vehicle != null) {
                vx = vehicle.posX - vehicle.prevPosX;
                vz = vehicle.posZ - vehicle.prevPosZ;
                if (vx == 0.0 && vz == 0.0) {
                    vx = vehicle.motionX;
                    vz = vehicle.motionZ;
                }
            } else {
                vx = player.posX - player.prevPosX;
                vz = player.posZ - player.prevPosZ;
                if (vx == 0.0 && vz == 0.0) {
                    vx = player.motionX;
                    vz = player.motionZ;
                }
            }
            double[] vel = resolveVelocity(player.getUniqueID(), player.posX, player.posZ, vx, vz, nowMs);
            vx = vel[0];
            vz = vel[1];

            double speedSq = vx * vx + vz * vz;
            if (speedSq > thresholdSq) {
                DIRECTIONAL_BIASED_CALLS.incrementAndGet();
            }
            double score = DirectionalScore.compute(cx, cz, player.posX, player.posZ, vx, vz, beta, thresholdSq);
            if (speedSq > thresholdSq) {
                double rawDist = Math.hypot(cx - player.posX, cz - player.posZ);
                if (score + 1e-3 < rawDist) {
                    FORWARD_CHUNKS_BOOSTED.incrementAndGet();
                }
            }
            if (score < minEffectiveDist) {
                minEffectiveDist = score;
            }
        }

        return minEffectiveDist;
    }

    public static void clearStats() {
        TOTAL_CALLS.set(0);
        DIRECTIONAL_BIASED_CALLS.set(0);
        FORWARD_CHUNKS_BOOSTED.set(0);
        PLAYER_VEL.clear();
    }
}
