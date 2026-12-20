package app.biliparse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 解析历史：本地 JSON 数组的增删改查。纯逻辑，便于离线单测。 */
public final class History {

    public static final class Item {
        public String url = "";
        public String title = "";
        public String platform = "";
        public String cover = "";
        public long at = 0;
    }

    private History() {
    }

    /** 从 JSON 读列表，坏数据不抛异常。 */
    public static List<Item> read(String json) {
        List<Item> out = new ArrayList<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.url = str(o, "url");
                it.title = str(o, "title");
                it.platform = str(o, "platform");
                it.cover = str(o, "cover");
                it.at = o.optLong("at", 0);
                out.add(it);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 加入一条（按 url 去重、移到最前），上限 max 条，返回新 JSON。 */
    public static String add(String json, Item item, int max) {
        if (item == null || item.url == null || item.url.isEmpty()) return json == null ? "[]" : json;
        List<Item> list = read(json);
        List<Item> out = new ArrayList<>();
        out.add(item);
        for (Item old : list) {
            if (!item.url.equals(old.url)) out.add(old);
            if (out.size() >= max) break;
        }
        JSONArray a = new JSONArray();
        for (Item it : out) {
            JSONObject o = new JSONObject();
            try {
                o.put("url", it.url);
                o.put("title", it.title == null ? "" : it.title);
                o.put("platform", it.platform == null ? "" : it.platform);
                o.put("cover", it.cover == null ? "" : it.cover);
                o.put("at", it.at);
            } catch (Throwable ignored) {
            }
            a.put(o);
        }
        return a.toString();
    }

    /** 删除一条（按 url），返回新 JSON。 */
    public static String remove(String json, String url) {
        List<Item> list = read(json);
        JSONArray a = new JSONArray();
        for (Item it : list) {
            if (url != null && url.equals(it.url)) continue;
            JSONObject o = new JSONObject();
            try {
                o.put("url", it.url);
                o.put("title", it.title);
                o.put("platform", it.platform);
                o.put("cover", it.cover);
                o.put("at", it.at);
            } catch (Throwable ignored) {
            }
            a.put(o);
        }
        return a.toString();
    }

    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }
}
