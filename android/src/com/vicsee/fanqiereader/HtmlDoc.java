package com.vicsee.fanqiereader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 迷你 HTML 解析 + CSS 选择器。
 * 只做书源要用的子集：标签、.class、#id、[attr]、后代 / 子元素组合。
 */
public final class HtmlDoc {

    public static final class Node {
        public final String tag;       // 文本节点为 null
        public final String text;      // 仅文本节点
        public final Map<String, String> attrs = new LinkedHashMap<>();
        public final List<Node> children = new ArrayList<>();
        public Node parent;

        Node(String tag) {
            this.tag = tag;
            this.text = null;
        }

        Node(String text, boolean textNode) {
            this.tag = null;
            this.text = text;
        }

        public boolean isText() {
            return tag == null;
        }
    }

    private static final Pattern ATTR = Pattern.compile(
            "([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\\s*=\\s*(\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+)))?");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\u00a0]+");
    private static final String VOID = " area base br col embed hr img input link meta param source track wbr ";
    private static final String BLOCK = " address article aside blockquote div dl fieldset figure "
            + "footer form h1 h2 h3 h4 h5 h6 header hr li main nav ol p pre section table tr ul ";
    private static final String SKIP_RAW = " script style ";

    private HtmlDoc() {
    }

    public static Node parse(String html) {
        Node root = new Node("#root");
        if (html == null || html.isEmpty()) return root;
        List<Node> stack = new ArrayList<>();
        stack.add(root);
        int i = 0;
        int n = html.length();
        while (i < n) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                addText(stack, html.substring(i));
                break;
            }
            if (lt > i) addText(stack, html.substring(i, lt));
            if (html.startsWith("<!--", lt)) {
                int end = html.indexOf("-->", lt + 4);
                i = end < 0 ? n : end + 3;
                continue;
            }
            if (html.startsWith("<![CDATA[", lt)) {
                int end = html.indexOf("]]>", lt + 9);
                if (end < 0) end = n;
                addText(stack, html.substring(lt + 9, end));
                i = end >= n ? n : end + 3;
                continue;
            }
            if (html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                int end = html.indexOf('>', lt);
                i = end < 0 ? n : end + 1;
                continue;
            }
            int gt = tagEnd(html, lt + 1);
            if (gt < 0) {
                addText(stack, html.substring(lt));
                break;
            }
            String raw = html.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (raw.isEmpty()) continue;
            if (raw.startsWith("/")) {
                String closing = raw.substring(1).trim().toLowerCase(Locale.ROOT);
                int sp = closing.indexOf(' ');
                if (sp > 0) closing = closing.substring(0, sp);
                popTo(stack, closing);
                continue;
            }
            boolean self = raw.endsWith("/");
            if (self) raw = raw.substring(0, raw.length() - 1).trim();
            int sp = 0;
            while (sp < raw.length() && !Character.isWhitespace(raw.charAt(sp))) sp++;
            String tag = raw.substring(0, sp).toLowerCase(Locale.ROOT);
            if (tag.isEmpty()) continue;
            Node node = new Node(tag);
            parseAttrs(raw.substring(sp), node.attrs);
            Node parent = stack.get(stack.size() - 1);
            node.parent = parent;
            parent.children.add(node);

            boolean voidTag = self || VOID.contains(" " + tag + " ");
            if (voidTag) continue;
            if (SKIP_RAW.contains(" " + tag + " ")) {
                // script / style 内容直接跳过
                int close = indexOfIgnoreCase(html, "</" + tag, i);
                if (close < 0) {
                    i = n;
                } else {
                    int end = html.indexOf('>', close);
                    i = end < 0 ? n : end + 1;
                }
                continue;
            }
            stack.add(node);
        }
        return root;
    }

    private static void addText(List<Node> stack, String text) {
        if (text == null || text.isEmpty()) return;
        stack.get(stack.size() - 1).children.add(new Node(text, true));
    }

    private static void popTo(List<Node> stack, String tag) {
        for (int i = stack.size() - 1; i > 0; i--) {
            if (tag.equals(stack.get(i).tag)) {
                while (stack.size() > i) stack.remove(stack.size() - 1);
                return;
            }
        }
    }

    private static int tagEnd(String html, int from) {
        char quote = 0;
        for (int i = from; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfIgnoreCase(String text, String needle, int from) {
        int n = needle.length();
        for (int i = Math.max(0, from); i + n <= text.length(); i++) {
            if (text.regionMatches(true, i, needle, 0, n)) return i;
        }
        return -1;
    }

    private static void parseAttrs(String raw, Map<String, String> out) {
        Matcher m = ATTR.matcher(raw);
        while (m.find()) {
            String name = m.group(1).toLowerCase(Locale.ROOT);
            String value = m.group(3) != null ? m.group(3)
                    : m.group(4) != null ? m.group(4)
                    : m.group(5) != null ? m.group(5) : "";
            if (!out.containsKey(name)) out.put(name, value);
        }
    }

    // ------------------------------------------------------------ 选择器

    private static final class Step {
        final String sel;
        final boolean direct;

        Step(String sel, boolean direct) {
            this.sel = sel;
            this.direct = direct;
        }
    }

    private static List<Step> steps(String selector) {
        List<Step> out = new ArrayList<>();
        if (selector == null) return out;
        String s = selector.trim();
        if (s.startsWith("@css:")) s = s.substring(5).trim();
        StringBuilder cur = new StringBuilder();
        boolean directNext = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '>') {
                flushStep(out, cur, directNext);
                directNext = true;
            } else if (Character.isWhitespace(c)) {
                flushStep(out, cur, directNext);
                directNext = false;
            } else {
                cur.append(c);
            }
        }
        flushStep(out, cur, directNext);
        return out;
    }

    private static void flushStep(List<Step> out, StringBuilder cur, boolean direct) {
        String t = cur.toString().trim();
        if (!t.isEmpty()) out.add(new Step(t, direct));
        cur.setLength(0);
    }

    /** 在 root 的后代里按选择器取节点。 */
    public static List<Node> select(Node root, String selector) {
        List<Step> parts = steps(selector);
        List<Node> cur = new ArrayList<>();
        if (root == null || parts.isEmpty()) return cur;
        cur.add(root);
        for (int k = 0; k < parts.size(); k++) {
            Step step = parts.get(k);
            List<Node> next = new ArrayList<>();
            for (Node base : cur) {
                if (k > 0 && step.direct) {
                    for (Node child : base.children) {
                        if (!child.isText() && matches(child, step.sel)) next.add(child);
                    }
                } else {
                    collect(base, step.sel, next);
                }
            }
            cur = next;
            if (cur.isEmpty()) break;
        }
        return cur;
    }

    private static void collect(Node base, String sel, List<Node> out) {
        for (Node child : base.children) {
            if (child.isText()) continue;
            if (matches(child, sel)) out.add(child);
            collect(child, sel, out);
        }
    }

    private static boolean matches(Node n, String sel) {
        if (n == null || n.isText() || sel == null) return false;
        String s = sel.trim();
        if (s.isEmpty()) return false;
        int i = 0;
        String tag = null;
        if (i < s.length() && s.charAt(i) == '*') {
            i++;
        } else {
            int start = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ':') i++;
                else break;
            }
            if (i > start) tag = s.substring(start, i).toLowerCase(Locale.ROOT);
        }
        if (tag != null && !tag.isEmpty() && !tag.equals(n.tag)) return false;

        String classes = n.attrs.containsKey("class")
                ? " " + n.attrs.get("class").replaceAll("\\s+", " ").trim() + " " : " ";
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '#') {
                int start = ++i;
                while (i < s.length() && isIdent(s.charAt(i))) i++;
                String id = s.substring(start, i);
                if (!id.equals(n.attrs.get("id"))) return false;
            } else if (c == '.') {
                int start = ++i;
                while (i < s.length() && isIdent(s.charAt(i))) i++;
                String cls = s.substring(start, i);
                if (!classes.contains(" " + cls + " ")) return false;
            } else if (c == '[') {
                int end = s.indexOf(']', i);
                if (end < 0) break;
                String expr = s.substring(i + 1, end).trim();
                i = end + 1;
                String name = expr;
                String value = null;
                int eq = expr.indexOf('=');
                if (eq >= 0) {
                    name = expr.substring(0, eq).trim();
                    value = expr.substring(eq + 1).trim();
                    if (value.length() >= 2 && (value.startsWith("\"") || value.startsWith("'"))) {
                        value = value.substring(1, value.length() - 1);
                    }
                }
                String actual = n.attrs.get(name.toLowerCase(Locale.ROOT));
                if (actual == null) return false;
                if (value != null && !value.equals(actual)) return false;
            } else {
                i++;
            }
        }
        return true;
    }

    private static boolean isIdent(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_';
    }

    // ------------------------------------------------------------ 取值

    public static String text(Node node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        appendText(node, sb);
        return normalize(sb.toString());
    }

    public static String textOf(List<Node> nodes) {
        if (nodes == null || nodes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Node n : nodes) {
            String t = text(n);
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
        return normalize(sb.toString());
    }

    private static void appendText(Node n, StringBuilder sb) {
        if (n.isText()) {
            sb.append(HtmlText.decodeEntities(n.text));
            return;
        }
        boolean block = BLOCK.contains(" " + n.tag + " ");
        if (n.tag.equals("br")) {
            sb.append('\n');
            return;
        }
        if (block && sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        for (Node child : n.children) appendText(child, sb);
        if (block) sb.append('\n');
    }

    private static String normalize(String text) {
        String[] lines = text.split("\\n");
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            String t = SPACES.matcher(line).replaceAll(" ").trim();
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    public static String innerHtml(Node node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Node child : node.children) appendHtml(child, sb);
        return sb.toString();
    }

    private static void appendHtml(Node n, StringBuilder sb) {
        if (n.isText()) {
            sb.append(escape(HtmlText.decodeEntities(n.text)));
            return;
        }
        if (n.tag.equals("br")) {
            sb.append("<br/>");
            return;
        }
        sb.append('<').append(n.tag);
        String href = n.attrs.get("href");
        String src = n.attrs.get("src");
        if (href != null) sb.append(" href=\"").append(escape(href)).append('"');
        if (src != null) sb.append(" src=\"").append(escape(src)).append('"');
        sb.append('>');
        for (Node child : n.children) appendHtml(child, sb);
        if (!VOID.contains(" " + n.tag + " ")) sb.append("</").append(n.tag).append('>');
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public static String attr(Node node, String name) {
        if (node == null || name == null) return "";
        String key = name.toLowerCase(Locale.ROOT);
        String v = node.attrs.get(key);
        if (v == null && ("src".equals(key) || "href".equals(key))) {
            v = node.attrs.get("data-" + key);
            if (v == null) v = node.attrs.get("data-original");
        }
        return v == null ? "" : v.trim();
    }

    /** 去掉所有标签，只留文字（用于搜索结果里带高亮的标题）。 */
    public static String stripTags(String html) {
        if (html == null || html.isEmpty()) return "";
        return text(parse(html));
    }
}
