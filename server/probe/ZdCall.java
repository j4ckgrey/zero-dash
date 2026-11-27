// car_link probe: send ONE request to the zero_dash app's service (as uid shell, like Dash) and print the answer
//   CLASSPATH=/data/local/tmp/car_link-zdcall.dex app_process / ZdCall <token> '{"op":"weather"}'
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

public final class ZdCall {
    public static void main(String... a) throws Exception {
        java.net.Socket s = new java.net.Socket("127.0.0.1", 27190);
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        OutputStream out = s.getOutputStream();
        out.write(("{\"op\":\"hello\",\"token\":\"" + a[0] + "\"}\n" + a[1] + "\n").getBytes());
        in.readLine();
        String r = in.readLine();
        System.out.println(r == null ? "closed" : r.length() > 1500 ? r.substring(0, 1500) + "…" : r);
    }
}
