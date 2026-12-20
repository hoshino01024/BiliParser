package app.biliparse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 下载记录：持久化「下过什么、存了几个」。
 *
 * 为什么要有它：
 * 通知栏的常驻提示会被用户清掉，App 重开后也没了。
 * 用户要的是「这个作品一共存了几个文件」随时能查 —— 所以这里落盘。
 *
 * 纯 Java（只依赖 org.json），可离线单测。
 */
public final class DownloadLog {

    /** 一条下载记录。 */
    public static final class Item {
        public final String title;
        public final int count;
        public final long at;

        Item(String title, int count, long at) {
            this.title = title == null ? "" : title;
            this.count = count;
            this.at = at;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("title", title);
            o.put("count", count);
            o.put("at", at);
            return o;
        }
    }

    /** 最多保留多少条。 */
    public static final int MAX = 20;

    private DownloadLog() {
    }

    /** 解析存储的 JSON 数组。 */
    public static List<Item> parse(String json) {
        List<Item> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(new Item(
                        o.optString("title", ""),
                        o.optInt("count", 0),
                        o.optLong("at", 0)));
            }
        } catch (Exception ignored) {
            // 存坏了就当没有，别让 App 起不来
        }
        return out;
    }

    /** 序列化回 JSON 数组。 */
    public static String toJson(List<Item> items) {
        JSONArray arr = new JSONArray();
        try {
            for (Item it : items) arr.put(it.toJson());
        } catch (Exception ignored) {
        }
        return arr.toString();
    }

    /**
     * 加一条记录（最新的在前），并返回新的 JSON。
     * 同一标题的重复下载合并计数 —— 用户连点两次「下载」不该看到两条一样的。
     */
    public static String add(String json, String title, int count, long at) {
        List<Item> items = parse(json);
        String key = title == null ? "" : title.trim();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).title.equals(key)) {
                // 合并：只累加数量，保留更早的时间戳
                List<Item> next = new ArrayList<>(items);
                next.set(i, new Item(key, items.get(i).count + count, items.get(i).at));
                return toJson(next);
            }
        }
        items.add(0, new Item(key, count, at));
        while (items.size() > MAX) items.remove(items.size() - 1);
        return toJson(items);
    }

    /** 一共存了多少个文件。 */
    public static int totalCount(String json) {
        int sum = 0;
        for (Item it : parse(json)) sum += it.count;
        return sum;
    }
}
