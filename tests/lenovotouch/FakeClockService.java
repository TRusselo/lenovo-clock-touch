// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stands in for the ROM's clocktouchd: remembers what it hears and says what a test tells it to. */
final class FakeClockService implements ClockService.Connector, AutoCloseable {
    final List<String> heard = new CopyOnWriteArrayList<>();
    volatile boolean refuse;
    volatile int connections;
    private final ServerSocket server;
    private volatile Socket app;

    FakeClockService() throws IOException {
        server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    @Override
    public ClockService.Link connect() throws IOException {
        if (refuse) throw new IOException("Connection refused");
        final Socket near = new Socket(server.getInetAddress(), server.getLocalPort());
        final Socket far = server.accept();
        app = far;
        connections++;
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(far.getInputStream(), StandardCharsets.US_ASCII))) {
                String line;
                while ((line = r.readLine()) != null) heard.add(line);
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return new ClockService.Link() {
            @Override public InputStream in() throws IOException { return near.getInputStream(); }
            @Override public OutputStream out() throws IOException { return near.getOutputStream(); }
            @Override public void close() throws IOException { near.close(); }
        };
    }

    void say(String... lines) throws IOException {
        for (String l : lines) app.getOutputStream().write((l + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    void hangUp() throws IOException {
        app.close();
    }

    void await(String line) throws InterruptedException {
        await(heard, line);
    }

    static void await(List<String> where, String what) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (where.contains(what)) return;
            Thread.sleep(10);
        }
        throw new AssertionError("no \"" + what + "\" in " + where);
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
