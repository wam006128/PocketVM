package dev.pocketvm.phase0;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Own each connection on a single worker. A command error leaves the stream usable. */
final class GuestQmp implements Closeable {
    static final class CommandError extends IOException {
        CommandError(String message) {
            super(message);
        }
    }

    private final LocalSocket socket = new LocalSocket();
    private final BufferedReader reader;
    private final int timeoutMs;
    private int nextRequest;
    private int tracking;
    private boolean touching;

    GuestQmp(File path, int timeoutMs) throws Exception {
        this.timeoutMs = timeoutMs;
        try {
            socket.connect(new LocalSocketAddress(path.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(timeoutMs);
            reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String greeting = reader.readLine();
            if (greeting == null || !new JSONObject(greeting).has("QMP")) {
                throw new IOException("QEMU 未返回 QMP 握手");
            }
            command("qmp_capabilities", null);
        } catch (Exception error) {
            try {
                socket.close();
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    JSONObject command(String name, JSONObject arguments) throws Exception {
        int request = ++nextRequest;
        JSONObject message = new JSONObject().put("execute", name).put("id", request);
        if (arguments != null) {
            message.put("arguments", arguments);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        socket.getOutputStream().write((message + "\n").getBytes(StandardCharsets.UTF_8));
        while (true) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) {
                throw new IOException(name + " · QMP 响应超时");
            }
            socket.setSoTimeout((int) remaining);
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("QMP 已断开");
            }
            if (line.isEmpty()) {
                continue;
            }
            JSONObject reply = new JSONObject(line);
            if (reply.optInt("id", -1) == request) {
                if (reply.has("error")) {
                    String details = reply.getJSONObject("error").optString("desc");
                    throw new CommandError(name + " · " + details);
                }
                return reply.getJSONObject("return");
            }
        }
    }

    Bitmap frame(File output) throws Exception {
        try {
            command("screendump", new JSONObject().put("filename", output.getAbsolutePath()).put("format", "ppm"));
            Ppm ppm = readPpm(output);
            return Bitmap.createBitmap(ppm.colors, ppm.width, ppm.height, Bitmap.Config.ARGB_8888);
        } finally {
            output.delete();
        }
    }

    static final class Ppm {
        final int width;
        final int height;
        final int[] colors;

        Ppm(int width, int height) {
            this.width = width;
            this.height = height;
            colors = new int[width * height];
        }
    }

    static Ppm readPpm(File output) throws IOException {
        try (FileInputStream source = new FileInputStream(output)) {
            if (!"P6".equals(token(source))) {
                throw new IOException("QEMU 图像格式无效");
            }
            int width = Integer.parseInt(token(source));
            int height = Integer.parseInt(token(source));
            if (width < 1 || width > 2048 || height < 1 || height > 2048 || !"255".equals(token(source))) {
                throw new IOException("QEMU 图像尺寸或色深不受支持");
            }
            int packedRow = width * 3;
            int paddedRow = (packedRow + 3) & ~3;
            long payload = source.getChannel().size() - source.getChannel().position();
            int stride = payload == (long) packedRow * height ? packedRow : paddedRow;
            if (payload != (long) stride * height) {
                throw new IOException("QEMU 图像长度与分辨率不匹配");
            }
            Ppm ppm = new Ppm(width, height);
            DataInputStream bytes = new DataInputStream(new BufferedInputStream(source));
            byte[] rgb = new byte[stride];
            for (int y = 0; y < height; y++) {
                bytes.readFully(rgb);
                for (int x = 0; x < width; x++) {
                    int index = x * 3;
                    ppm.colors[y * width + x] = 0xff000000 | ((rgb[index] & 255) << 16)
                        | ((rgb[index + 1] & 255) << 8) | (rgb[index + 2] & 255);
                }
            }
            return ppm;
        } catch (NumberFormatException error) {
            throw new IOException("QEMU 图像尺寸无效", error);
        }
    }

    private static String token(FileInputStream stream) throws IOException {
        StringBuilder value = new StringBuilder();
        int next;
        do {
            next = stream.read();
            if (next == '#') {
                do {
                    next = stream.read();
                } while (next >= 0 && next != '\n');
            }
        } while (next >= 0 && Character.isWhitespace(next));
        while (next >= 0 && !Character.isWhitespace(next)) {
            if (value.length() >= 12) {
                throw new IOException("QEMU 图像头部无效");
            }
            value.append((char) next);
            next = stream.read();
        }
        if (value.length() == 0 || next < 0) {
            throw new IOException("QEMU 图像头部不完整");
        }
        if (next == '\r') {
            int following = stream.read();
            if (following != '\n' && following >= 0) {
                stream.getChannel().position(stream.getChannel().position() - 1);
            }
        }
        return value.toString();
    }

    void pointer(int x, int y, boolean pressed) throws Exception {
        JSONArray events = new JSONArray();
        if (pressed) {
            if (!touching) {
                tracking = (tracking + 1) & 0x7fff;
            }
            events.put(touchEvent(touching ? "update" : "begin", "x", x));
            events.put(touchButton(true));
            events.put(touchEvent("data", "x", x));
            events.put(touchEvent("data", "y", y));
        } else if (touching) {
            events.put(touchEvent("end", "x", x));
            events.put(touchButton(false));
        }
        if (events.length() > 0) {
            command("input-send-event", new JSONObject().put("events", events));
        }
        touching = pressed;
    }

    void resetPointer() throws Exception {
        JSONArray events = new JSONArray().put(touchEvent("end", "x", 0)).put(touchButton(false));
        command("input-send-event", new JSONObject().put("events", events));
        touching = false;
    }

    void key(String code, boolean down) throws Exception {
        command("input-send-event", new JSONObject().put("events", new JSONArray().put(keyEvent(code, down))));
    }

    void tapKey(String code) throws Exception {
        JSONObject key = new JSONObject().put("type", "qcode").put("data", code);
        command("send-key", new JSONObject().put("keys", new JSONArray().put(key)).put("hold-time", 75));
    }

    private JSONObject keyEvent(String code, boolean down) throws Exception {
        JSONObject key = new JSONObject().put("type", "qcode").put("data", code);
        return new JSONObject().put("type", "key")
            .put("data", new JSONObject().put("down", down).put("key", key));
    }

    private JSONObject touchEvent(String type, String axis, int value) throws Exception {
        JSONObject data = new JSONObject().put("type", type).put("slot", 0)
            .put("tracking-id", "end".equals(type) ? -1 : tracking).put("axis", axis).put("value", value);
        return new JSONObject().put("type", "mtt").put("data", data);
    }

    private JSONObject touchButton(boolean down) throws Exception {
        return new JSONObject().put("type", "btn")
            .put("data", new JSONObject().put("button", "touch").put("down", down));
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
