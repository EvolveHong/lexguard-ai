package com.lexguard.common.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 涉密敏感信息脱敏与哈希工具（身份证号入图谱/日志前必须脱敏与摘要化）。
 */
public final class PiiMaskUtil {

    private PiiMaskUtil() {
    }

    public static String maskIdNo(String idNo) {
        if (idNo == null || idNo.length() < 8) {
            return idNo == null ? "" : "****";
        }
        if (idNo.length() == 18) {
            return idNo.substring(0, 6) + "********" + idNo.substring(14);
        }
        return idNo.substring(0, 3) + "****" + idNo.substring(idNo.length() - 4);
    }

    public static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
    }
}
