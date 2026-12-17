package com.lexguard.common.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 涉密个人敏感信息（PII）脱敏与 MD5 摘要工具。
 * <p>
 * 安全与业务定位：
 * <ul>
 *   <li><b>证件号脱敏</b>：涉案人身份证号等敏感字段在写入 Neo4j 关系图谱、打印审计日志或返回给大模型前，
 *       必须经 {@link #maskIdNo(String)} 遮蔽处理，防止公民隐私明文外泄；</li>
 *   <li><b>内容摘要</b>：为笔录问答行 {@code plainText} 生成稳定指纹 {@code plainHash}，支撑增量变更比对与忽略状态绑定。</li>
 * </ul>
 */
public final class PiiMaskUtil {

    private PiiMaskUtil() {
    }

    /**
     * 对身份证号或其他证件号码执行分段掩码脱敏。
     * <ul>
     *   <li>{@code null} 返回空串，长度不足 8 位的短串统一掩码为 {@code "****"} 防越界；</li>
     *   <li>标准 18 位二代居民身份证：保留前 6 位行政区划码与后 4 位顺序/校验码，中间 8 位出生日期替换为 {@code ********}；</li>
     *   <li>其他长度证件号（如护照、旧版 15 位身份证）：保留前 3 位与后 4 位，中间统一替换为 {@code ****}。</li>
     * </ul>
     *
     * @param idNo 原始证件号
     * @return 脱敏后的掩码字符串
     */
    public static String maskIdNo(String idNo) {
        if (idNo == null || idNo.length() < 8) {
            return idNo == null ? "" : "****";
        }
        if (idNo.length() == 18) {
            return idNo.substring(0, 6) + "********" + idNo.substring(14);
        }
        return idNo.substring(0, 3) + "****" + idNo.substring(idNo.length() - 4);
    }

    /**
     * 计算字符串的 UTF-8 MD5 32 位小写十六进制摘要（用于文本内容指纹与缓存键生成，不用于口令存储）。
     *
     * @param input 待计算文本（{@code null} 按空串处理，保证空安全）
     * @return 32 位小写十六进制 MD5 字符串
     */
    public static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            // 显式指定 UTF-8，避免 Windows/Linux 不同平台默认字符集导致同一笔录计算出的 plainHash 不一致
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
