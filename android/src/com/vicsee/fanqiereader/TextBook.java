package com.vicsee.fanqiereader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用 txt / md 解析：识别章节、清理 Markdown、按块切分、生成稳定数字书号。
 * 与桌面版 ui.py 的导入逻辑保持一致。
 */
public final class TextBook {

    public static final class Section {
        public final String title;
        public final String body;

        Section(String title, String body) {
            this.title = title;
            this.body = body;
        }
    }

    private static final String CN_NUM = "0-9０-９零〇一二三四五六七八九十百千万两";
    private static final Pattern HEAD =
            Pattern.compile("={40}\\n([^\\n]+)\\n={40}\\n");
    private static final Pattern CN_CHAPTER = Pattern.compile(
            "^\\s*(第\\s*[" + CN_NUM + "]+\\s*[章节回卷集部篇])(?:[\\s：:、.\\-—·]*(.*))?$");
    private static final Pattern EN_CHAPTER = Pattern.compile(
            "^\\s*(chapter\\s+\\d+)(?:[\\s:.\\-—]*(.*))?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MD_HEAD =
            Pattern.compile("^\\s{0,3}#{1,6}\\s+(.+?)\\s*#*\\s*$");

    private TextBook() {
    }

    /** 从文件读入并按 UTF-8 / UTF-16 / GB18030 猜测编码。 */
    public static String readText(File file) throws Exception {
        InputStream in = new FileInputStream(file);
        try {
            return decode(readAll(in));
        } finally {
            in.close();
        }
    }

    public static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        return buf.toByteArray();
    }

    public static String decode(byte[] raw) {
        String s = tryDecode(raw, "UTF-8");
        if (s != null) return stripBom(s);
        if (raw.length >= 2 && ((raw[0] == (byte) 0xFF && raw[1] == (byte) 0xFE)
                || (raw[0] == (byte) 0xFE && raw[1] == (byte) 0xFF))) {
            s = tryDecode(raw, "UTF-16");
            if (s != null) return stripBom(s);
        }
        s = tryDecode(raw, "GB18030");
        if (s != null) return s;
        return new String(raw, Charset.forName("UTF-8"));
    }

    private static String tryDecode(byte[] raw, String name) {
        try {
            CharsetDecoder dec = Charset.forName(name).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            CharBuffer cb = dec.decode(ByteBuffer.wrap(raw));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripBom(String s) {
        if (s != null && s.length() > 0 && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s;
    }

    /** 解析成章节；markdown=true 时额外清理正文里的 Markdown 标记。 */
    public static List<Section> split(String text, boolean markdown) {
        List<Section> out = new ArrayList<>();

        // 1) 本阅读器自己的全本格式
        Matcher hm = HEAD.matcher(text);
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        while (hm.find()) {
            starts.add(hm.start());
            ends.add(hm.end());
            titles.add(hm.group(1).trim());
        }
        if (!titles.isEmpty()) {
            for (int i = 0; i < titles.size(); i++) {
                int from = ends.get(i);
                int to = (i + 1 < starts.size()) ? starts.get(i + 1) : text.length();
                String body = text.substring(from, to).trim();
                String title = titles.get(i);
                if (body.startsWith(title)) body = body.substring(title.length()).trim();
                if (!body.isEmpty()) {
                    out.add(new Section(title, markdown ? cleanMarkdown(body) : body));
                }
            }
            if (!out.isEmpty()) return out;
        }

        // 2) 逐行找章节标题
        String[] lines = text.split("\\r?\\n", -1);
        List<Integer> headLines = new ArrayList<>();
        List<String> headTitles = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i].trim();
            if (raw.isEmpty() || raw.length() > 80) continue;

            Matcher m = CN_CHAPTER.matcher(raw);
            if (m.matches()) {
                String num = m.group(1).replaceAll("\\s+", "");
                String tail = m.group(2) == null ? "" : m.group(2).trim();
                headLines.add(i);
                headTitles.add((num + " " + tail).trim());
                continue;
            }
            m = EN_CHAPTER.matcher(raw);
            if (m.matches()) {
                String tail = m.group(2) == null ? "" : m.group(2).trim();
                headLines.add(i);
                headTitles.add((m.group(1).trim() + " " + tail).trim());
                continue;
            }
            m = MD_HEAD.matcher(raw);
            if (m.matches()) {
                headLines.add(i);
                headTitles.add(m.group(1).trim());
            }
        }

        if (!headLines.isEmpty()) {
            for (int k = 0; k < headLines.size(); k++) {
                int from = headLines.get(k) + 1;
                int to = (k + 1 < headLines.size()) ? headLines.get(k + 1) : lines.length;
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < to; i++) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(lines[i]);
                }
                String body = sb.toString().trim();
                if (!body.isEmpty()) {
                    out.add(new Section(headTitles.get(k),
                            markdown ? cleanMarkdown(body) : body));
                }
            }
            if (!out.isEmpty()) return out;
            // 全是标题没有正文，退回按块切
            return chunk(cleanMarkdown(text));
        }

        return chunk(cleanMarkdown(text));
    }

    public static List<Section> chunk(String text) {
        String[] rawParas = text.split("\\n\\s*\\n");
        List<String> paras = new ArrayList<>();
        for (String p : rawParas) {
            String para = p.trim();
            if (para.isEmpty()) continue;
            if (para.length() > 8000 && para.indexOf('\n') >= 0) {
                for (String line : para.split("\\n")) {
                    String l = line.trim();
                    if (!l.isEmpty()) paras.add(l);
                }
            } else {
                paras.add(para);
            }
        }
        List<String> chunks = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int n = 0;
        for (String para : paras) {
            if (n > 0 && n + para.length() > 4000) {
                chunks.add(buf.toString());
                buf.setLength(0);
                n = 0;
            }
            if (buf.length() > 0) buf.append("\n\n");
            buf.append(para);
            n += para.length();
        }
        if (buf.length() > 0) chunks.add(buf.toString());

        List<Section> out = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            out.add(new Section("第" + (i + 1) + "节", chunks.get(i)));
        }
        return out;
    }

    public static String cleanMarkdown(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?s)```.*?```", "");
        s = s.replaceAll("(?s)~~~.*?~~~", "");
        s = s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "");
        s = s.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
        s = s.replaceAll("(?m)^\\s{0,3}>\\s?", "");
        s = s.replaceAll("(?m)^\\s{0,3}([-*_])(?:\\s*\\1){2,}\\s*$", "");
        s = s.replaceAll("(\\*\\*|__)(.*?)\\1", "$2");
        s = s.replaceAll("(\\*|_)(.*?)\\1", "$2");
        s = s.replaceAll("`([^`]*)`", "$1");
        s = s.replaceAll("<[^>]+>", "");
        s = s.replaceAll("[ \\t]+\\n", "\n");
        s = s.replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    /** 用「文件名 + 字节数」生成稳定数字书号，重复导入同一文件会覆盖同一本书。 */
    public static String bookId(String fileName, long size) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest((fileName + "|" + size).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i] & 0xff));
            }
            String hex = sb.substring(0, 15);
            String id = new BigInteger(hex, 16).toString();
            if (id.length() > 18) id = id.substring(0, 18);
            while (id.length() < 6) id = "0" + id;
            return id;
        } catch (Exception e) {
            long v = Math.abs((fileName + "|" + size).hashCode());
            String id = String.valueOf(v) + "000000";
            return id.substring(0, Math.max(6, id.length()));
        }
    }

    /** 去掉扩展名，作为书名。 */
    public static String baseName(String fileName) {
        if (fileName == null) return "";
        String name = fileName.replaceAll("(?i)\\.full\\.txt$", "")
                .replaceAll("(?i)\\.(txt|md|markdown|pdf)$", "").trim();
        return name.isEmpty() ? "本地导入" : name;
    }
}
