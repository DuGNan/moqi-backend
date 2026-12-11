package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.Random;

import org.junit.jupiter.api.Test;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 验证半精度位级边界、余弦精度与百万字小说规模的查表扫描耗时。
 */
class Float16VectorCodecTest {
    @Test
    void handlesSubnormalAndTiesToEven() {
        float tiny = Math.scalb(1f, -24);
        float[] values = {1, -tiny, tiny / 2, tiny * 1.5f};
        byte[] bytes = Float16VectorCodec.encodeNormalized(values);
        assertThat(bytes).containsExactly(0, 60, 1, -128, 0, 0, 2, 0);
        assertThat(Float16VectorCodec.decode(bytes, 4)).containsExactly(1f, -tiny, 0f, tiny * 2);
        for (float invalid : new float[]{0, Float.NaN, Float.NEGATIVE_INFINITY}) {
            assertThatThrownBy(() -> Float16VectorCodec.normalize(new float[]{invalid}))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var unit = Float16VectorCodec.normalize(new float[]{-2, 3, 1});
        assertThat(Float16VectorCodec.dotProduct(unit, Float16VectorCodec.encodeNormalized(unit), 3))
                .isCloseTo(1, within(0.001));
    }

    @Test
    void scansMillionCharacterWorkWithinFiftyMilliseconds() {
        Random random = new Random(224);
        float[] raw = new float[1024];
        byte[][] vectors = new byte[3200][];
        for (int i = 0; i < vectors.length; i++) {
            for (int j = 0; j < raw.length; j++) {
                raw[j] = random.nextFloat() - 0.5f;
            }
            vectors[i] = Float16VectorCodec.encodeNormalized(raw);
        }
        float[] query = Float16VectorCodec.normalize(raw);
        long best = Long.MAX_VALUE;
        for (int run = 0; run < 8; run++) {
            long start = System.nanoTime();
            double checksum = 0;
            for (byte[] vector : vectors) {
                checksum += Float16VectorCodec.dotProduct(query, vector, query.length);
            }
            best = Math.min(best, System.nanoTime() - start);
            assertThat(checksum).isFinite().isNotZero();
        }
        assertThat(best).isLessThan(50_000_000L);
    }
}
