package io.github.kuebyte.base.id;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 基于均衡 Feistel 网络的不可变无锁双射混淆器，支持确定性轮密钥派生与恒定时间正整数双射映射。
 * <p>
 * 给定相同的 {@code (secret, bizTag, totalBits)}，集群内任意节点均可对正整数 ID 产出完全一致的混淆值，
 * 默认 60 位输出严格落在 {@code [1, 2^60 - 1]}，与携带第 61 位标记的 Snowflake 降级 ID 在 63 位正整数空间内完全正交不碰撞。
 */
public final class FeistelCipher {

    /**
     * Feistel 置换网络轮数（6 轮在吞吐与雪崩扩散间取得平衡）
     */
    public static final int FEISTEL_ROUNDS = 6;

    /**
     * 默认 60 位均衡 Feistel 位宽（左 30 位 + 右 30 位，支持至 2^60 - 1 ≈ 1.15×10^18）
     */
    public static final int DEFAULT_FEISTEL_BITS = 60;

    /**
     * 允许的最小偶数位宽（便于小域全量双射验证）
     */
    public static final int MIN_FEISTEL_BITS = 4;

    /**
     * 允许的最大偶数位宽（严格小于第 61 位 Snowflake 降级标记位 2^61）
     */
    public static final int MAX_FEISTEL_BITS = 60;

    private static final long SPLITMIX_C1 = 0xbf58476d1ce4e5b9L;
    private static final long SPLITMIX_C2 = 0x94d049bb133111ebL;

    private final int totalBits;
    private final int halfBits;
    private final long halfMask;
    private final long maxVal;
    private final long[] roundKeys;

    private FeistelCipher(int totalBits, long[] roundKeys) {
        this.totalBits = totalBits;
        this.halfBits = totalBits / 2;
        this.halfMask = (1L << this.halfBits) - 1L;
        this.maxVal = (1L << this.totalBits) - 1L;
        this.roundKeys = roundKeys;
    }

    /**
     * 使用默认 60 位宽度创建确定性 Feistel 混淆器。
     */
    public static FeistelCipher create(String secret, String bizTag) {
        return create(secret, bizTag, DEFAULT_FEISTEL_BITS);
    }

    /**
     * 使用指定偶数位宽（[4, 60]）创建确定性 Feistel 混淆器。
     */
    public static FeistelCipher create(String secret, String bizTag, int totalBits) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("混淆密钥 secret 不能为空");
        }
        if (totalBits < MIN_FEISTEL_BITS || totalBits > MAX_FEISTEL_BITS || (totalBits % 2) != 0) {
            throw new IllegalArgumentException("Feistel 位宽必须为 [4, 60] 范围内的偶数，实际值: " + totalBits);
        }
        String safeTag = bizTag != null ? bizTag.trim() : "";
        long[] keys = deriveRoundKeys(secret, safeTag);
        return new FeistelCipher(totalBits, keys);
    }

    /**
     * 返回当前混淆器使用的总位宽。
     */
    public int getBits() {
        return totalBits;
    }

    /**
     * 返回当前混淆器支持的最大正整数（2^totalBits - 1）。
     */
    public long getMaxId() {
        return maxVal;
    }

    /**
     * 将正整数自增 ID 双射混淆为 {@code [1, 2^totalBits - 1]} 内的正整数。
     * 若单次置换命中 0，则执行一次 cycle-walking 跳转返回 {@code encrypt(0)}，保证在正整数定义域上严格双射且永不输出 0。
     */
    public long obfuscate(long id) {
        if (id <= 0 || id > maxVal) {
            throw new IllegalArgumentException(
                    "ID 超出 Feistel 有效正整数范围: id=" + id + ", range=[1, " + maxVal + "]");
        }
        long out = encrypt(id);
        if (out == 0L) {
            out = encrypt(0L);
        }
        return out;
    }

    /**
     * 将混淆后的正整数 ID 精确逆映射还原为原始自增 ID。
     */
    public long deobfuscate(long obfuscatedId) {
        if (obfuscatedId <= 0 || obfuscatedId > maxVal) {
            throw new IllegalArgumentException(
                    "ID 超出 Feistel 有效正整数范围: id=" + obfuscatedId + ", range=[1, " + maxVal + "]");
        }
        long orig = decrypt(obfuscatedId);
        if (orig == 0L) {
            orig = decrypt(0L);
        }
        return orig;
    }

    /**
     * 对样本执行「混淆 -> 逆映射」双向一致性与正交位空间校验。
     */
    public void verifyRoundTrip(long... samples) {
        long[] targets = (samples != null && samples.length > 0)
                ? samples
                : new long[]{1L, 2L, 42L, 1000L, 100001L, maxVal - 1L, maxVal};
        for (long sample : targets) {
            if (sample <= 0 || sample > maxVal) {
                continue;
            }
            long obf = obfuscate(sample);
            if (obf <= 0 || obf > maxVal || SnowflakeFallbackGenerator.isDegradedId(obf)) {
                throw new IllegalStateException("混淆输出越界或与降级空间冲突 (id=" + sample + ", obf=" + obf + ")");
            }
            long restored = deobfuscate(obf);
            if (restored != sample) {
                throw new IllegalStateException(
                        "双向映射不一致 (orig=" + sample + ", obf=" + obf + ", restored=" + restored + ")");
            }
        }
    }

    private long encrypt(long input) {
        long left = (input >>> halfBits) & halfMask;
        long right = input & halfMask;

        for (int round = 0; round < FEISTEL_ROUNDS; round++) {
            long f = roundFunc(right, roundKeys[round]);
            long nextRight = (left ^ f) & halfMask;
            left = right;
            right = nextRight;
        }
        return (left << halfBits) | right;
    }

    private long decrypt(long input) {
        long left = (input >>> halfBits) & halfMask;
        long right = input & halfMask;

        for (int round = FEISTEL_ROUNDS - 1; round >= 0; round--) {
            long f = roundFunc(left, roundKeys[round]);
            long nextLeft = (right ^ f) & halfMask;
            right = left;
            left = nextLeft;
        }
        return (left << halfBits) | right;
    }

    /**
     * Feistel 轮函数：结合轮密钥异或、循环左移与 SplitMix64 乘法雪崩扩散，输出掩码至 halfBits 位宽。
     */
    private long roundFunc(long val, long roundKey) {
        long x = val ^ roundKey;
        x = Long.rotateLeft(x, (int) ((roundKey & 31L) + 7L));
        x ^= (x >>> 30);
        x *= SPLITMIX_C1;
        x ^= (x >>> 27);
        x *= SPLITMIX_C2;
        x ^= (x >>> 31);
        return x & halfMask;
    }

    /**
     * 基于 SHA-256 为 (secret, bizTag) 确定性派生每轮独立的 64 位轮密钥。
     */
    private static long[] deriveRoundKeys(String secret, String bizTag) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String seed = secret + "\u0000" + bizTag;
            byte[] h0 = digest.digest((seed + "\u0000block0").getBytes(StandardCharsets.UTF_8));
            digest.reset();
            byte[] h1 = digest.digest((seed + "\u0000block1").getBytes(StandardCharsets.UTF_8));

            byte[] keyMaterial = new byte[64];
            System.arraycopy(h0, 0, keyMaterial, 0, 32);
            System.arraycopy(h1, 0, keyMaterial, 32, 32);

            ByteBuffer buffer = ByteBuffer.wrap(keyMaterial).order(ByteOrder.BIG_ENDIAN);
            long[] keys = new long[FEISTEL_ROUNDS];
            for (int round = 0; round < FEISTEL_ROUNDS; round++) {
                keys[round] = buffer.getLong(round * 8);
            }
            return keys;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法实现", ex);
        }
    }
}
