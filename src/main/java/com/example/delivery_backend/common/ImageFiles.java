package com.example.delivery_backend.common;

import java.util.Arrays;

/** Photo checks shared by chat photos and request attachments: the type comes from the bytes, never the file name. */
public final class ImageFiles {

    public static final long MAX_BYTES = 4 * 1024 * 1024;
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    private ImageFiles() {
    }

    /** "image/jpeg", "image/png", or null when the bytes are neither. */
    public static String type(byte[] b) {
        if (b == null) {
            return null;
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (b.length >= PNG.length && Arrays.equals(Arrays.copyOf(b, PNG.length), PNG)) {
            return "image/png";
        }
        return null;
    }

    public static String extension(String type) {
        return "image/png".equals(type) ? ".png" : ".jpg";
    }
}
