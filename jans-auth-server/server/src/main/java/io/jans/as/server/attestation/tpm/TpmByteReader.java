/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.as.server.attestation.tpm;

import java.util.Arrays;

/**
 * Bounds-checked big-endian reader of TPM 2.0 marshalled structures.
 */
public class TpmByteReader {

    private final byte[] data;
    private int position;

    public TpmByteReader(byte[] data) {
        if (data == null) {
            throw new TpmFormatException("TPM structure is absent");
        }
        this.data = data;
    }

    public int readU8() {
        require(1);
        return data[position++] & 0xFF;
    }

    public int readU16() {
        require(2);
        int value = ((data[position] & 0xFF) << 8) | (data[position + 1] & 0xFF);
        position += 2;
        return value;
    }

    public long readU32() {
        require(4);
        long value = ((long) (data[position] & 0xFF) << 24) | ((data[position + 1] & 0xFF) << 16)
                | ((data[position + 2] & 0xFF) << 8) | (data[position + 3] & 0xFF);
        position += 4;
        return value;
    }

    public long readU64() {
        long high = readU32();
        long low = readU32();
        return (high << 32) | low;
    }

    public byte[] readBytes(int length) {
        if (length < 0) {
            throw new TpmFormatException("Negative length");
        }
        require(length);
        byte[] result = Arrays.copyOfRange(data, position, position + length);
        position += length;
        return result;
    }

    /**
     * Reads a TPM2B structure: a 16-bit size followed by that many bytes.
     */
    public byte[] readTpm2b() {
        return readBytes(readU16());
    }

    public int remaining() {
        return data.length - position;
    }

    public int position() {
        return position;
    }

    public void requireFullyConsumed(String structure) {
        if (remaining() != 0) {
            throw new TpmFormatException(structure + " has " + remaining() + " trailing bytes");
        }
    }

    private void require(int length) {
        if (length > data.length - position) {
            throw new TpmFormatException("Truncated TPM structure: need " + length + " bytes at offset " + position
                    + ", have " + (data.length - position));
        }
    }
}
