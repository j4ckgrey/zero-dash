// car_link probe: talk to the zero_dash app's media service as uid shell (like Dash does)
//   CLASSPATH=/data/local/tmp/car_link-mclient.dex app_process / MediaClient <token> com.aspiro.tidal
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

public final class MediaClient {
    public static void main(String... a) throws Exception {
        java.net.Socket s = new java.net.Socket("127.0.0.1", 27190);
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        OutputStream out = s.getOutputStream();
        out.write(("{\"op\":\"hello\",\"token\":\"" + a[0] + "\"}\n").getBytes());
        System.out.println("hello: " + in.readLine());
        a = new String[] {a[1]};
        String id = null;
        for (int level = 0; level < 3; level++) {
            out.write((new JSONObject().put("op", "browse").put("pkg", a[0]).put("id", id == null ? JSONObject.NULL : id) + "\n").getBytes());
            JSONObject r = new JSONObject(in.readLine());
            JSONArray items = r.optJSONArray("items");
            System.out.println("level " + level + " (" + r.optString("id") + "): " + (items == null ? r : items.length() + " items"));
            if (items == null || items.length() == 0) break;
            String next = null;
            for (int i = 0; i < Math.min(8, items.length()); i++) {
                JSONObject it = items.getJSONObject(i);
                System.out.println("   " + (it.getBoolean("browsable") ? "[+] " : "[>] ") + it.getString("title") + " — " + it.getString("subtitle")
                        + (it.has("art") ? "  (art " + it.getString("art").length() / 1024 + " KB)" : "  (no art)"));
                if (next == null && it.getBoolean("browsable")) next = it.getString("id");
            }
            id = next;
            if (id == null) break;
        }
        out.write("{\"op\":\"now\"}\n".getBytes());
        System.out.println("now: " + in.readLine());
    }
}
