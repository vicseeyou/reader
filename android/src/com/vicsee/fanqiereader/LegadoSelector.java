package com.vicsee.fanqiereader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 书源选择器引擎：
 *  - 迷你 HTML DOM（标签 / 属性 / 文本）
 *  - CSS 子集（tag / .class / #id / [attr=val]、空格后代、> 子级、, 分组）
 *  - legado 默认 @ 链写法（class.xxx@tag.a@text）
 *  - 极简 JsonPath（$.a.b[*].c / [n] / [*]）
 *  - 正则规则兜底
 *
 * 与 Windows 版 yushang_legado 的行为对齐（CSS 优先，取不到再正则）。
 */
public class LegadoSelector {

    // ------------------------------------------------------------ DOM

    public static class Node {
        public final String tag;             // "#text" 表示文本节点
        public final Map<String, String> attrs = new HashMap<>();
        public final List<Node> children = new ArrayList<>();
        public Node parent;
        public String text = "";

        Node(String tag) { this.tag = tag; }

        /** 后代元素（不含自身）。 */
        public void descendants(List<Node> out) {
            for (Node c : children) {
                if (!"#text".equals(c.tag)) {
                    out.add(c);
                    c.descendants(out);
                }
            }
        }

        public String outerHtml() {
            StringBuilder sb = new StringBuilder();
            if ("#text".equals(tag)) {
                sb.append(text);
                return sb.toString();
            }
            sb.append("<").append(tag);
            for (Map.Entry<String, String> e : attrs.entrySet()) {
                sb.append(" ").append(e.getKey()).append("=\"")
                        .append(e.getValue().replace("\"", "&quot;")).append("\"");
            }
            sb.append(">");
            for (Node c : children) sb.append(c.outerHtml());
            sb.append("</").append(tag).append(">");
            return sb.toString();
        }

        public String innerHtml() {
            StringBuilder sb = new StringBuilder();
            for (Node c : children) sb.append(c.outerHtml());
            return sb.toString();
        }

        public String textContent() {
            StringBuilder sb = new StringBuilder();
            collectText(this, sb);
            return sb.toString().replaceAll("\\s+", " ").trim();
        }

        private static void collectText(Node n, StringBuilder sb) {
            if ("#text".equals(n.tag)) {
                sb.append(n.text);
                return;
            }
            if (n.tag.equalsIgnoreCase("br")) sb.append(' ');
            for (Node c : n.children) collectText(c, sb);
        }
    }

    private static final String[] VOID_TAGS = {
            "br", "hr", "img", "input", "meta", "link", "area", "base",
            "col", "embed", "source", "track", "wbr", "!doctype"};

    private static final Pattern TAG_RE =
            Pattern.compile("<\\s*(/?)\\s*([a-zA-Z][a-zA-Z0-9:_\\-]*)" +
                    "((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)\\s*(/?)\\s*>", Pattern.DOTALL);
    private static final Pattern ATTR_RE =
            Pattern.compile("([a-zA-Z_:@\\-\\.\\[\\]]+)\\s*(?:=\\s*(\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+)))?");

    public static Node parse(String html) {
        Node root = new Node("#root");
        Node cur = root;
        Matcher m = TAG_RE.matcher(html == null ? "" : html);
        int pos = 0;
        while (true) {
            if (!m.find()) {
                addText(cur, html, pos, html == null ? 0 : html.length());
                break;
            }
            addText(cur, html, pos, m.start());
            pos = m.end();
            boolean closing = !m.group(1).isEmpty();
            String tag = m.group(2).toLowerCase();
            String attrPart = m.group(3) == null ? "" : m.group(3);
            boolean selfClose = !m.group(4).isEmpty();
            if (tag.startsWith("!") || tag.equals("?xml")) continue;
            if (closing) {
                // 回溯到最近的同名开标签（嵌套不规范时更稳）
                Node p = cur;
                while (p != root && !p.tag.equals(tag)) p = p.parent;
                if (p != root) cur = p.parent;
                continue;
            }
            Node el = new Node(tag);
            el.parent = cur;
            Matcher am = ATTR_RE.matcher(attrPart);
            while (am.find()) {
                String name = am.group(1).toLowerCase();
                String value = am.group(3) != null ? am.group(3)
                        : am.group(4) != null ? am.group(4)
                        : am.group(5) != null ? am.group(5) : "";
                el.attrs.put(name, value);
            }
            cur.children.add(el);
            boolean void1 = selfClose;
            for (String v : VOID_TAGS) {
                if (v.equals(tag)) { void1 = true; break; }
            }
            if (!void1) cur = el;
        }
        return root;
    }

    private static void addText(Node parent, String html, int from, int to) {
        if (html == null || to <= from) return;
        String piece = html.substring(from, to);
        if (piece.trim().isEmpty()) return;
        Node t = new Node("#text");
        t.parent = parent;
        t.text = piece;
        parent.children.add(t);
    }

    // ------------------------------------------------------------ CSS 子集

    private static final Pattern COMPOUND_RE = Pattern.compile(
            "([a-zA-Z*][\\w:\\-]*|\\*)" +
            "((?:[.#][\\w\\-]+|\\[[^\\]]+\\])*)" +
            "(?::nth-of-type\\((\\d+)\\))?",
            Pattern.CASE_INSENSITIVE);

    /** CSS 选择器，支持 tag/.class/#id/[a=v]、空格、>、,、:nth-of-type(n)。 */
    public static List<Node> select(String selector, Node root) {
        List<Node> out = new ArrayList<>();
        if (selector == null || selector.trim().isEmpty()) return out;
        for (String group : selector.split(",")) {
            group = group.trim();
            if (group.isEmpty()) continue;
            List<String> parts = splitCombinators(group);
            if (parts.isEmpty()) continue;
            List<Node> scope = new ArrayList<>();
            scope.add(root);
            boolean first = true;
            for (int i = 0; i < parts.size(); i++) {
                String part = parts.get(i);
                boolean child = !first && ">".equals(parts.get(i - 1));
                if (">".equals(part)) continue;
                List<Node> next = new ArrayList<>();
                for (Node base : scope) {
                    if (child) {
                        for (Node c : base.children) {
                            if (!"#text".equals(c.tag) && matchCompound(c, part)) {
                                next.add(c);
                            }
                        }
                    } else if (first) {
                        // 第一段：在整棵子树里找
                        List<Node> all = new ArrayList<>();
                        base.descendants(all);
                        for (Node c : all) {
                            if (matchCompound(c, part) && !next.contains(c)) {
                                next.add(c);
                            }
                        }
                    } else {
                        List<Node> all = new ArrayList<>();
                        base.descendants(all);
                        for (Node c : all) {
                            if (matchCompound(c, part) && !next.contains(c)) {
                                next.add(c);
                            }
                        }
                    }
                }
                first = false;
                scope = next;
                if (scope.isEmpty()) break;
            }
            for (Node n : scope) {
                if (!out.contains(n)) out.add(n);
            }
        }
        return out;
    }

    private static List<String> splitCombinators(String group) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inStr = false;
        for (int i = 0; i < group.length(); i++) {
            char c = group.charAt(i);
            if (inStr) {
                cur.append(c);
                if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; cur.append(c); continue; }
            if (c == '[' || c == '(') depth++;
            if (c == ']' || c == ')') depth--;
            if (depth == 0 && (c == ' ' || c == '>')) {
                if (c == '>' && cur.length() > 0
                        && cur.charAt(cur.length() - 1) == '>') continue;
                if (cur.length() > 0) parts.add(cur.toString());
                cur.setLength(0);
                if (c == '>') parts.add(">");
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) parts.add(cur.toString().trim());
        return parts;
    }

    private static boolean matchCompound(Node n, String compound) {
        Matcher m = COMPOUND_RE.matcher(compound.trim());
        if (!m.matches()) {
            // 纯伪类或怪写法，宽松匹配
            return compound.contains(":") ? n.tag != null : n.tag.equalsIgnoreCase(compound.trim());
        }
        String tag = m.group(1);
        String rest = m.group(2) == null ? "" : m.group(2);
        String nth = m.group(3);
        if (!"*".equals(tag) && !n.tag.equalsIgnoreCase(tag)) return false;
        // class / id / [attr]
        Matcher rm = Pattern.compile("([.#])?\\[?([\\w\\-]+)(?:=([^\\]]*))?\\]?")
                .matcher(rest);
        int from = 0;
        while (from < rest.length()) {
            char c = rest.charAt(from);
            if (c == '.') {
                int end = endOfToken(rest, from + 1);
                String cls = rest.substring(from + 1, end);
                String v = n.attrs.get("class");
                if (v == null || !(" " + v.trim().replaceAll("\\s+", " ") + " ")
                        .contains(" " + cls + " ")) return false;
                from = end;
            } else if (c == '#') {
                int end = endOfToken(rest, from + 1);
                String id = rest.substring(from + 1, end);
                if (!id.equals(n.attrs.get("id"))) return false;
                from = end;
            } else if (c == '[') {
                int end = rest.indexOf(']', from);
                if (end < 0) end = rest.length();
                String inner = rest.substring(from + 1, end);
                int eq = inner.indexOf('=');
                if (eq < 0) {
                    if (!n.attrs.containsKey(inner.trim().toLowerCase())) return false;
                } else {
                    String key = inner.substring(0, eq).trim().toLowerCase();
                    String val = inner.substring(eq + 1).trim();
                    if (val.length() >= 2
                            && ((val.charAt(0) == '"' && val.endsWith("\""))
                            || (val.charAt(0) == '\'' && val.endsWith("'")))) {
                        val = val.substring(1, val.length() - 1);
                    }
                    if (!val.equals(n.attrs.get(key))) return false;
                }
                from = end + 1;
            } else {
                from++;
            }
        }
        if (nth != null) {
            try {
                int want = Integer.parseInt(nth);
                int idx = 1;
                Node p = n.parent;
                for (Node c : p.children) {
                    if (!"#text".equals(c.tag) && c.tag.equals(n.tag)) {
                        if (c == n) break;
                        idx++;
                    }
                }
                if (idx != want) return false;
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    private static int endOfToken(String s, int from) {
        while (from < s.length()) {
            char c = s.charAt(from);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_') from++;
            else break;
        }
        return from;
    }

    // ------------------------------------------------------------ legado 默认 @ 链

    /**
     * legado 默认写法（无前缀）：class.xxx@tag.a@text。
     * 每一段是 tag.xxx / .xxx / #xxx / text.关键词，@text 收尾取文本。
     */
    public static List<Node> selectChain(String rule, Node root) {
        List<Node> cur = new ArrayList<>();
        cur.add(root);
        for (String seg : rule.split("@")) {
            seg = seg.trim();
            if (seg.isEmpty()) continue;
            List<Node> next = new ArrayList<>();
            for (Node base : cur) {
                if ("#root".equals(base.tag)) {
                    next.addAll(selectChainSegment(seg, base, true));
                } else {
                    next.addAll(selectChainSegment(seg, base, false));
                }
            }
            cur = next;
            if (cur.isEmpty()) return cur;
        }
        cur.remove(root);
        return cur;
    }

    private static List<Node> selectChainSegment(String seg, Node base,
                                                 boolean deep) {
        List<Node> out = new ArrayList<>();
        String kind;
        String value;
        int dot = seg.indexOf('.');
        if (seg.startsWith("class.") || seg.startsWith("id.")
                || seg.startsWith("tag.") || seg.startsWith("text.")) {
            kind = seg.substring(0, dot);
            value = seg.substring(dot + 1);
        } else {
            kind = "tag";
            value = seg;
        }
        if ("class".equals(kind)) {
            for (Node n : base.children) {
                if ("#text".equals(n.tag)) continue;
                String v = n.attrs.get("class");
                if (v != null && (" " + v.trim().replaceAll("\\s+", " ") + " ")
                        .contains(" " + value + " ")) {
                    out.add(n);
                }
                if (deep) {
                    List<Node> all = new ArrayList<>();
                    n.descendants(all);
                    for (Node d : all) {
                        String dv = d.attrs.get("class");
                        if (dv != null && (" " + dv.trim().replaceAll("\\s+", " ") + " ")
                                .contains(" " + value + " ") && !out.contains(d)) {
                            out.add(d);
                        }
                    }
                }
            }
        } else if ("id".equals(kind)) {
            List<Node> all = new ArrayList<>();
            base.descendants(all);
            for (Node n : all) {
                if (value.equals(n.attrs.get("id"))) out.add(n);
            }
        } else if ("text".equals(kind)) {
            List<Node> all = new ArrayList<>();
            base.descendants(all);
            for (Node n : all) {
                String t = n.textContent();
                if (!t.isEmpty() && t.contains(value)) out.add(n);
            }
        } else {
            if (deep) {
                List<Node> all = new ArrayList<>();
                base.descendants(all);
                for (Node n : all) {
                    if (n.tag.equalsIgnoreCase(value)) out.add(n);
                }
            } else {
                for (Node n : base.children) {
                    if (!"#text".equals(n.tag) && n.tag.equalsIgnoreCase(value)) {
                        out.add(n);
                    }
                }
            }
        }
        return out;
    }

    /** 规则是否是 legado 默认 @ 链写法（class.xxx@tag.y / tag.a@text 等）。 */
    public static boolean looksLikeChain(String rule) {
        if (rule == null) return false;
        rule = rule.trim();
        if (rule.isEmpty() || rule.contains(" ")) return false;
        String[] segs = rule.split("@");
        if (segs.length < 2) return false;
        for (String s : segs) {
            s = s.trim();
            if (s.isEmpty()) return false;
            String lower = s.toLowerCase();
            if (lower.startsWith("class.") || lower.startsWith("id.")
                    || lower.startsWith("tag.") || lower.startsWith("text.")) {
                continue;
            }
            if (lower.matches("[a-z0-9]+") || lower.matches("(text|html|href|src|content|title|value|alt|all|textnodes|innerhtml|outerhtml)")) {
                continue;
            }
            return false;
        }
        // 至少有一段是 tag/class/id 链
        for (String s : segs) {
            String lower = s.trim().toLowerCase();
            if (lower.startsWith("class.") || lower.startsWith("id.")
                    || lower.startsWith("tag.") || lower.startsWith("text.")) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ JsonPath

    /**
     * 极简 JsonPath：$.a.b[*].c、$[0].a、也容忍没有 $ 前缀。
     * [*] 把数组（或对象 values）逐项展开后继续求值。
     */
    public static List<Object> jsonPath(String expr, Object data) {
        List<Object> out = new ArrayList<>();
        if (expr == null) return out;
        String p = expr.trim();
        if (p.startsWith("$")) p = p.substring(1);
        List<Object> scope = new ArrayList<>();
        scope.add(data);
        int i = 0;
        while (i < p.length()) {
            char c = p.charAt(i);
            if (c == '.') {
                int j = i + 1;
                while (j < p.length() && p.charAt(j) != '.'
                        && p.charAt(j) != '[') j++;
                String key = p.substring(i + 1, j).trim();
                if (!key.isEmpty() && !"*".equals(key)) {
                    List<Object> next = new ArrayList<>();
                    for (Object o : scope) {
                        Object v = pick(o, key);
                        if (v != null) next.add(v);
                    }
                    scope = next;
                } else if ("*".equals(key)) {
                    List<Object> next = new ArrayList<>();
                    for (Object o : scope) {
                        next.addAll(children(o));
                    }
                    scope = next;
                }
                i = j;
            } else if (c == '[') {
                int j = p.indexOf(']', i);
                if (j < 0) break;
                String inner = p.substring(i + 1, j).trim();
                List<Object> next = new ArrayList<>();
                if ("*".equals(inner)) {
                    for (Object o : scope) next.addAll(children(o));
                } else {
                    try {
                        int idx = Integer.parseInt(inner);
                        for (Object o : scope) {
                            JSONArray arr = asArray(o);
                            if (arr != null && idx >= 0 && idx < arr.length()) {
                                next.add(arr.get(idx));
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                scope = next;
                i = j + 1;
            } else {
                i++;
            }
        }
        out.addAll(scope);
        return out;
    }

    private static Object pick(Object o, String key) {
        if (o instanceof JSONObject) {
            JSONObject obj = (JSONObject) o;
            if (obj.has(key)) return obj.opt(key);
            // 忽略中间键的常见写法：找不到时逐键下探一层
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                Object v = obj.opt(it.next());
                Object r = v instanceof JSONObject ? pick(v, key) : null;
                if (r != null) return r;
            }
            return null;
        }
        if (o instanceof JSONArray) {
            JSONArray arr = (JSONArray) o;
            for (int i = 0; i < arr.length(); i++) {
                Object r = pick(arr.opt(i), key);
                if (r != null) return r;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> children(Object o) {
        List<Object> out = new ArrayList<>();
        if (o instanceof JSONArray) {
            JSONArray arr = (JSONArray) o;
            for (int i = 0; i < arr.length(); i++) out.add(arr.opt(i));
        } else if (o instanceof JSONObject) {
            JSONObject obj = (JSONObject) o;
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) out.add(obj.opt(it.next()));
        }
        return out;
    }

    private static JSONArray asArray(Object o) {
        if (o instanceof JSONArray) return (JSONArray) o;
        return null;
    }
}
