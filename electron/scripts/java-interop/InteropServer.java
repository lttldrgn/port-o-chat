import com.lttldrgn.portochat.server.Server;

/** The Java app's server. Argument: port. Stops when stdin is closed. */
public class InteropServer {
    public static void main(String[] args) throws Exception {
        System.out.println(new Server().bind(Integer.parseInt(args[0])) ? "listening" : "failed");
        while (System.in.read() != -1) {
            // wait
        }
        System.exit(0);
    }
}
