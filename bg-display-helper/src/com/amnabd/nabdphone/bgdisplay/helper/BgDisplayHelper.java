package com.amnabd.nabdphone.bgdisplay.helper;

import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.ImageReader;
import android.os.Looper;
import android.view.Display;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Minimal Phase 1 background-display shell helper.
 * Runs as UID 2000 (shell) via app_process64.
 *
 * Security invariants:
 * - Binds loopback 127.0.0.1 only.
 * - Per-start random token read ONLY from stdin (--stdin); never passed on argv.
 * - Fixed minimal command surface: PING, VERSION, CREATE (flags=1281 only), RELEASE, STATUS.
 * - No generic shell execution, no app launch, no input injection, no frame capture in Phase 1.
 */
public final class BgDisplayHelper {
    private static final Pattern INT = Pattern.compile("-?[0-9]+");
    private static final int MAX_LINE_BYTES = 1024;
    private static final int MAX_DIM = 8192;
    private static final int MIN_DPI = 72;
    private static final int MAX_DPI = 1200;
    private static final int REQUIRED_FLAGS =
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | (1 << 10) | (1 << 8); // 1 | 1024 | 256 = 1281
    private static final String PROTO_VERSION = "OK version=1 proto=nabd-bg-1";

    private final String token;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int displayId = -1;

    private BgDisplayHelper(String token) {
        this.token = token;
    }

    public static void main(String[] args) {
        if (args.length < 2 || !"--stdin".equals(args[1])) {
            System.out.println("ERR usage: BgDisplayHelper <port> --stdin");
            System.exit(2);
            return;
        }
        int port;
        try {
            port = Integer.parseInt(args[0]);
        } catch (Throwable t) {
            System.out.println("ERR bad port");
            System.exit(2);
            return;
        }
        String tok;
        try {
            BufferedReader stdin = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8));
            tok = stdin.readLine();
            if (tok != null) tok = tok.trim();
            stdin.close();
        } catch (Throwable t) {
            System.out.println("ERR stdin read failed");
            System.exit(2);
            return;
        }
        if (tok == null || tok.isEmpty()) {
            System.out.println("ERR empty token");
            System.exit(2);
            return;
        }
        try {
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            BgDisplayHelper helper = new BgDisplayHelper(tok);
            ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"));
            System.out.println("READY port=" + port);
            while (true) {
                try (Socket s = server.accept()) {
                    helper.serve(s);
                } catch (Throwable t) {
                    System.out.println("CONN_ERR " + t.getClass().getSimpleName());
                }
            }
        } catch (Throwable t) {
            System.out.println("FATAL " + t.getClass().getSimpleName() + ": " + t.getMessage());
            System.exit(1);
        }
    }

    private void serve(Socket socket) throws Exception {
        InputStream in = socket.getInputStream();
        PrintWriter out = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
        String auth = readBoundedLine(in);
        if (auth == null || !auth.startsWith("AUTH ")) {
            System.out.println("AUTH_REFUSED reason=missing_auth_header");
            out.println("ERR auth required");
            return;
        }
        if (!constantTimeEquals(auth.substring(5), token)) {
            System.out.println("AUTH_REFUSED reason=invalid_token");
            out.println("ERR auth failed");
            return;
        }
        out.println("OK auth");
        String line;
        while ((line = readBoundedLine(in)) != null) {
            out.println(handle(line.trim()));
        }
    }

    private static String readBoundedLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b == -1) {
                return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            if (b == '\n') {
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            if (b == '\r') continue;
            if (buf.size() >= MAX_LINE_BYTES) {
                throw new IOException("line too long");
            }
            buf.write(b);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        int diff = x.length ^ y.length;
        int n = Math.min(x.length, y.length);
        for (int i = 0; i < n; i++) diff |= x[i] ^ y[i];
        return diff == 0;
    }

    private String handle(String line) {
        if (line.isEmpty()) return "ERR empty";
        String[] p = line.split("\\s+");
        switch (p[0]) {
            case "PING":
                return p.length == 1 ? "OK pong" : "ERR usage PING";
            case "VERSION":
                return p.length == 1 ? PROTO_VERSION : "ERR usage VERSION";
            case "CREATE":
                if (p.length != 4) return "ERR usage CREATE <width> <height> <dpi>";
                return createDisplay(parseInt(p[1]), parseInt(p[2]), parseInt(p[3]));
            case "RELEASE":
                if (p.length != 1) return "ERR usage RELEASE";
                return releaseDisplay();
            case "STATUS":
                if (p.length != 1) return "ERR usage STATUS";
                return "OK active=" + (virtualDisplay != null) + " displayId=" + displayId
                        + " flags=" + (virtualDisplay != null ? REQUIRED_FLAGS : 0);
            default:
                return "ERR unknown operation";
        }
    }

    private static int parseInt(String s) {
        if (!INT.matcher(s).matches()) throw new IllegalArgumentException("not an int");
        return Integer.parseInt(s);
    }

    private String createDisplay(int width, int height, int dpi) {
        if (virtualDisplay != null) return "ERR display already exists id=" + displayId;
        if (width <= 0 || height <= 0 || width > MAX_DIM || height > MAX_DIM
                || dpi < MIN_DPI || dpi > MAX_DPI) {
            return "ERR invalid size/dpi";
        }
        try {
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            DisplayManager dm = getDisplayManager();
            int trusted = hiddenInt("android.hardware.display.DisplayManager",
                    "VIRTUAL_DISPLAY_FLAG_TRUSTED");
            int destroy = hiddenInt("android.hardware.display.DisplayManager",
                    "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL");
            if (trusted == 0) trusted = 1 << 10;
            if (destroy == 0) destroy = 1 << 8;
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | trusted | destroy;
            VirtualDisplayConfig config = new VirtualDisplayConfig.Builder(
                    "NabdPhoneBackgroundDisplay", width, height, dpi)
                    .setSurface(imageReader.getSurface())
                    .setFlags(flags)
                    .build();
            virtualDisplay = dm.createVirtualDisplay(config);
            if (virtualDisplay == null) return "ERR createVirtualDisplay returned null";
            Display d = virtualDisplay.getDisplay();
            displayId = d == null ? -1 : d.getDisplayId();
            return "OK displayId=" + displayId + " flags=" + flags;
        } catch (Throwable t) {
            closeDisplay();
            return "ERR " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private DisplayManager getDisplayManager() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Object context = null;
        try {
            context = activityThread.getMethod("getSystemContext").invoke(thread);
        } catch (Throwable ignored) {}
        if (context == null) {
            try {
                context = activityThread.getMethod("getSystemUiContext").invoke(thread);
            } catch (Throwable ignored) {}
        }
        if (context == null) {
            java.lang.reflect.Field f = activityThread.getDeclaredField("mSystemContext");
            f.setAccessible(true);
            context = f.get(thread);
        }
        if (context == null) throw new IllegalStateException("no system context");
        Context sysContext = (Context) context;
        Context shellContext = sysContext.createPackageContext("com.android.shell", 0);
        Object dm = shellContext.getSystemService(Context.DISPLAY_SERVICE);
        if (dm instanceof DisplayManager) return (DisplayManager) dm;
        throw new IllegalStateException("getSystemService(display) returned null");
    }

    private static int hiddenInt(String className, String fieldName) {
        try {
            return Class.forName(className).getField(fieldName).getInt(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    private String releaseDisplay() {
        if (virtualDisplay == null && imageReader == null) return "OK already released";
        closeDisplay();
        return "OK released";
    }

    private void closeDisplay() {
        try {
            if (virtualDisplay != null) virtualDisplay.release();
        } catch (Throwable ignored) {}
        virtualDisplay = null;
        try {
            if (imageReader != null) imageReader.close();
        } catch (Throwable ignored) {}
        imageReader = null;
        displayId = -1;
    }
}
