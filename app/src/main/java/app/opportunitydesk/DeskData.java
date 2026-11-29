package app.opportunitydesk;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class DeskData {
    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE);
    }

    static JSONArray array(Context context, String key) {
        try {
            return new JSONArray(prefs(context).getString(key, "[]"));
        } catch (JSONException error) {
            return new JSONArray();
        }
    }

    static void put(JSONObject item, String key, Object value) {
        try {
            item.put(key, value);
        } catch (JSONException error) {
            throw new IllegalArgumentException(key, error);
        }
    }

    static void touch(JSONObject item) {
        if (item.optString("id").isEmpty()) put(item, "id", java.util.UUID.randomUUID().toString());
        put(item, "updatedAt", Math.max(System.currentTimeMillis(), item.optLong("updatedAt") + 1));
    }
}
