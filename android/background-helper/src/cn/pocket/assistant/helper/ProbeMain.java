package cn.pocket.assistant.helper;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.util.Base64;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** Shell-only bounded smoke-test client; never accepts an arbitrary command or display id. */
public final class ProbeMain {
    public static void main(String[] args) {
        try { run(args); }
        catch (Exception error) {
            // Do not enter RuntimeInit's application-crash path or print config/token contents.
            System.out.println("{\"ok\":false,\"code\":\"probe_transport_error\",\"message\":\"Helper connection failed; verify activation and inspect helper.log.\"}");
            System.exit(3);
        }
    }
    private static void run(String[] args) throws Exception {
        if (Process.myUid() != 2000 || args.length < 2) throw new SecurityException("Use an authorized ADB shell and activation config.");
        JSONObject config = HelperMain.readConfig(args[0]);
        String op = args[1];
        JSONObject request = new JSONObject().put("op", op).put("token", config.getString("token"));
        String outputFile = null;
        switch (op) {
            case "status": case "create": case "release": case "shutdown": break;
            case "launch": if (args.length != 3) throw new IllegalArgumentException("launch requires package"); request.put("package", args[2]); break;
            case "tap": if (args.length != 4) throw new IllegalArgumentException("tap requires x y"); request.put("x", Integer.parseInt(args[2])).put("y", Integer.parseInt(args[3])); break;
            case "back": if (args.length != 3) throw new IllegalArgumentException("back requires expected display id"); request.put("expectedDisplayId", Integer.parseInt(args[2])); break;
            case "screenshot": if (args.length != 3) throw new IllegalArgumentException("screenshot requires output path"); outputFile = args[2]; break;
            case "reject-token": request.put("op", "status").put("token", "incorrect"); break;
            case "reject-operation": request.put("op", "arbitrary_shell_is_not_supported"); break;
            default: throw new IllegalArgumentException("Unsupported probe operation.");
        }
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(config.getString("socket"), LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(10_000); // LocalSocket creates its fd during connect, not construction.
            if (socket.getPeerCredentials().getUid() != 2000) throw new SecurityException("Unexpected helper UID.");
            byte[] payload = request.toString().getBytes(StandardCharsets.UTF_8);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream()); output.writeInt(payload.length); output.write(payload); output.flush();
            DataInputStream input = new DataInputStream(socket.getInputStream()); int length = input.readInt();
            if (length <= 0 || length > 12_000_000) throw new IOException("Response exceeds limit.");
            byte[] bytes = new byte[length]; input.readFully(bytes);
            JSONObject response = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (outputFile != null && response.optBoolean("ok")) {
                try (OutputStream image = new FileOutputStream(outputFile)) { image.write(Base64.decode(response.getString("pngBase64"), Base64.NO_WRAP)); }
                response.remove("pngBase64"); response.put("saved", outputFile);
            }
            System.out.println(response.toString());
            if (op.startsWith("reject-")) {
                String expected = op.equals("reject-token") ? "unauthorized" : "unsupported_operation";
                if (response.optBoolean("ok") || !expected.equals(response.optString("code"))) System.exit(2);
            } else if (!response.optBoolean("ok")) System.exit(2);
        }
    }
}
