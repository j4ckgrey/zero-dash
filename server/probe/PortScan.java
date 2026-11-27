// zero_dash probe: open TCP ports of a host in a range (finds a device's wireless-debugging connect port)
//   CLASSPATH=/data/local/tmp/car_link-scan.dex app_process / PortScan 10.191.27.126 30000 50000
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class PortScan {
    public static void main(String... a) throws Exception {
        String host = a[0];
        int from = Integer.parseInt(a[1]), to = Integer.parseInt(a[2]);
        ExecutorService pool = Executors.newFixedThreadPool(256);
        AtomicInteger next = new AtomicInteger(from);
        for (int t = 0; t < 256; t++) {
            pool.execute(() -> {
                for (int p; (p = next.getAndIncrement()) <= to; ) {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(host, p), 400);
                        System.out.println("open " + p);
                    } catch (Exception ignored) { }
                }
            });
        }
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.MINUTES);
    }
}
