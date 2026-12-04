package com.vicsee.fanqiereader;

import java.util.regex.Pattern;

/** 把正文 HTML 转成纯文本，保留段落。 */
public class HtmlText {

    private static final Pattern STYLE_BLOCK =
            Pattern.compile("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>");
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern P_END = Pattern.compile("(?i)</p\\s*>");
    private static final Pattern TAG = Pattern.compile("<[^>]+>");

    public static String toText(String html) {
        if (html == null) return "";
        String s = STYLE_BLOCK.matcher(html).replaceAll("");
        s = BR.matcher(s).replaceAll("\n");
        s = P_END.matcher(s).replaceAll("\n");
        s = TAG.matcher(s).replaceAll("");
        s = decodeEntities(s);

        StringBuilder out = new StringBuilder(s.length());
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    /** 处理常见的 HTML 实体，包括十进制 / 十六进制数字实体。 */
    static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 10) {
                out.append(c);
                i++;
                continue;
            }
            String name = s.substring(i + 1, semi);
            String rep = null;
            if (name.startsWith("#x") || name.startsWith("#X")) {
                rep = codePoint(name.substring(2), 16);
            } else if (name.startsWith("#")) {
                rep = codePoint(name.substring(1), 10);
            } else {
                rep = named(name);
            }
            if (rep == null) {
                out.append(c);
                i++;
            } else {
                out.append(rep);
                i = semi + 1;
            }
        }
        return out.toString();
    }

    private static String codePoint(String hex, int radix) {
        try {
            int v = Integer.parseInt(hex, radix);
            if (v == 12288 || v == 160) return " ";
            if (v <= 0) return null;
            return new String(Character.toChars(v));
        } catch (Exception e) {
            return null;
        }
    }

    private static String named(String name) {
        switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "nbsp": return " ";
            case "amp": return "&";
            case "lt": return "<";
            case "gt": return ">";
            case "quot": return "\"";
            case "apos": return "'";
            case "hellip": return "…";
            case "mdash": return "—";
            case "ndash": return "–";
            case "ldquo": return "“";
            case "rdquo": return "”";
            case "lsquo": return "‘";
            case "rsquo": return "’";
            case "middot": return "·";
            case "times": return "×";
            default: return null;
        }
    }
}
