package com.vicsee.fanqiereader;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** 把私用区码位（U+E000–U+F8FF）还原成真实汉字。 */
public class PuaDecoder {

    private final Map<Integer, String> table = new HashMap<>();

    public PuaDecoder(InputStream in) throws Exception {
        String json = readAll(in);
        JSONObject root = new JSONObject(json);
        JSONObject map = root.optJSONObject("map");
        if (map == null) map = root;
        Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            int cp;
            if (k.startsWith("0x") || k.startsWith("0X")) {
                cp = Integer.parseInt(k.substring(2), 16);
            } else {
                cp = Integer.parseInt(k);
            }
            table.put(cp, map.optString(k));
        }
    }

    public String decode(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            String rep = table.get((int) ch);
            sb.append(rep != null ? rep : String.valueOf(ch));
        }
        return sb.toString();
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }
}
