// One connection to the zero_dash phone app's service (phone_app/…/MediaService.java):
// TCP 127.0.0.1:27190, the token first, then one JSON object per line each way.
// Reconnects on the next call after an error (the app may start later than Dash).
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

final class ZdLink {
    private final String token;
    private Socket s;
    private BufferedReader in;
    private OutputStream out;

    ZdLink(String token) { this.token = token; }

    synchronized JSONObject call(JSONObject req) throws Exception {
        if (s == null) {
            s = new Socket("127.0.0.1", 27190);
            s.setTcpNoDelay(true);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = s.getOutputStream();
            out.write(("{\"op\":\"hello\",\"token\":\"" + token + "\"}\n").getBytes(StandardCharsets.UTF_8));
            if (in.readLine() == null) { s.close(); s = null; throw new java.io.IOException("the zero_dash app refused the token"); }
        }
        try {
            out.write((req + "\n").getBytes(StandardCharsets.UTF_8));
            String line = in.readLine();
            if (line == null) throw new java.io.IOException("closed");
            return new JSONObject(line);
        } catch (Exception e) {
            s.close();
            s = null;
            throw e;
        }
    }
}
