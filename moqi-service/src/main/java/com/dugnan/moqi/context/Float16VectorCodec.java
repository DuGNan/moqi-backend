package com.dugnan.moqi.context;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 归一化文本向量，以小端半精度存储并查表计算内积。
 */
public final class Float16VectorCodec {
    private static final int SIGN = 0x8000;
    private static final int FRACTION_MASK = 1023;
    private static final int EXPONENT_BIAS = 15;
    private static final int FRACTION_BITS = 10;
    private static final float[] VALUES = buildTable();

    private Float16VectorCodec() {
    }

    private static float[] buildTable() {
        float[] values = new float[1 << 16];
        for (int bits = 0; bits < values.length; bits++) {
            int exponent = (bits >>> FRACTION_BITS) & 31;
            int fraction = bits & FRACTION_MASK;
            float value = exponent == 0 ? Math.scalb((float) fraction, -24)
                    : Math.scalb((float) (1024 + fraction), exponent - 25);
            if (exponent == 31) {
                value = fraction == 0 ? Float.POSITIVE_INFINITY : Float.NaN;
            }
            values[bits] = (bits & SIGN) == 0 ? value : -value;
        }
        return values;
    }

    public static float[] normalize(float[] raw) {
        double squared = 0;
        for (float coordinate : raw) {
            squared += (double) coordinate * coordinate;
        }
        if (squared <= 0 || !Double.isFinite(squared)) {
            throw new IllegalArgumentException("向量范数无效");
        }
        double norm = Math.sqrt(squared);
        float[] result = new float[raw.length];
        for (int i = 0; i < raw.length; i++) {
            result[i] = (float) (raw[i] / norm);
        }
        return result;
    }

    public static byte[] encodeNormalized(float[] raw) {
        float[] values = normalize(raw);
        byte[] result = new byte[2 * values.length];
        for (int i = 0; i < values.length; i++) {
            float magnitude = Math.abs(values[i]);
            int exponent = Math.getExponent(magnitude);
            // 最近偶数舍入，尾数进位可自然跨入下一个指数。
            int bits = exponent < -14 ? (int) Math.rint(Math.scalb(magnitude, 24))
                    : ((exponent + EXPONENT_BIAS - 1) << FRACTION_BITS)
                            + (int) Math.rint(Math.scalb(magnitude, FRACTION_BITS - exponent));
            bits |= (Float.floatToRawIntBits(values[i]) >>> 16) & SIGN;
            result[2 * i] = (byte) bits;
            result[2 * i + 1] = (byte) (bits >>> 8);
        }
        return result;
    }

    public static float[] decode(byte[] bytes, int dimensions) {
        checkLength(bytes, dimensions);
        float[] result = new float[dimensions];
        for (int i = 0; i < dimensions; i++) {
            result[i] = coordinate(bytes, 2 * i);
        }
        return result;
    }

    public static double dotProduct(float[] normalizedQuery, byte[] bytes, int dimensions) {
        checkLength(bytes, dimensions);
        if (normalizedQuery.length != dimensions) {
            throw new IllegalArgumentException("查询与段落维度不一致");
        }
        double sum = 0;
        for (int i = 0; i < dimensions; i++) {
            sum += (double) normalizedQuery[i] * coordinate(bytes, 2 * i);
        }
        return sum;
    }

    private static float coordinate(byte[] bytes, int offset) {
        return VALUES[(bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8)];
    }

    private static void checkLength(byte[] bytes, int dimensions) {
        if (dimensions <= 0 || bytes.length != (long) Short.BYTES * dimensions) {
            throw new IllegalArgumentException("向量字节长度无效");
        }
    }
}
