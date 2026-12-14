package com.emtdev.tus.tck;

import com.emtdev.tus.core.http.TusHeaders;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal HTTP/1.1 client on a raw socket, so adapter tests control exactly what goes over the
 * wire: partial bodies, stalls, dropped connections, {@code Expect: 100-continue}, chunked bodies
 * with trailers and keep-alive.
 */
public final class RawHttpConnection implements Closeable {

    /** A parsed response. */
    public record Response(int status, TusHeaders headers, String body) {

        public String header(String name) {
            return headers.first(name).orElse(null);
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final String host;

    public RawHttpConnection(String host, int port) throws IOException {
        this.host = host + ":" + port;
        this.socket = new Socket(host, port);
        this.socket.setSoTimeout(10_000);
        this.socket.setTcpNoDelay(true);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /** Sends a complete request with {@code Content-Length}. */
    public void send(String method, String uri, Map<String, ?> headers, byte[] body) throws IOException {
        Map<String, Object> all = new LinkedHashMap<>(headers);
        if (body.length > 0 || method.equals("POST") || method.equals("PATCH")) {
            all.putIfAbsent("Content-Length", body.length);
        }
        sendHeaders(method, uri, all);
        sendBytes(body);
    }

    /** Request line and headers only; the body follows with {@link #sendBytes} or chunks. */
    public void sendHeaders(String method, String uri, Map<String, ?> headers) throws IOException {
        StringBuilder request = new StringBuilder(method).append(' ').append(uri).append(" HTTP/1.1\r\n");
        request.append("Host: ").append(host).append("\r\n");
        headers.forEach((name, value) -> request.append(name).append(": ").append(value).append("\r\n"));
        request.append("\r\n");
        out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    public void sendBytes(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /** One chunk of a {@code Transfer-Encoding: chunked} body. */
    public void sendChunk(byte[] bytes) throws IOException {
        out.write((Integer.toHexString(bytes.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** The terminating chunk, with optional trailer fields. */
    public void sendLastChunk(Map<String, String> trailers) throws IOException {
        StringBuilder last = new StringBuilder("0\r\n");
        trailers.forEach((name, value) -> last.append(name).append(": ").append(value).append("\r\n"));
        last.append("\r\n");
        out.write(last.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** Reads the next response (interim 1xx responses included); {@code head} for a HEAD request. */
    public Response read(boolean head) throws IOException {
        String statusLine = readLine();
        if (statusLine == null) {
            throw new IOException("Connection closed before a response");
        }
        int status = Integer.parseInt(statusLine.split(" ", 3)[1]);
        TusHeaders.Builder headers = TusHeaders.builder();
        for (String line = readLine(); line != null && !line.isEmpty(); line = readLine()) {
            int colon = line.indexOf(':');
            headers.add(line.substring(0, colon).strip(), line.substring(colon + 1).strip());
        }
        TusHeaders parsed = headers.build();
        if (head || status < 200 || status == 204 || status == 304) {
            return new Response(status, parsed, "");
        }
        if (parsed.first("Transfer-Encoding").filter(v -> v.equalsIgnoreCase("chunked")).isPresent()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (int size = Integer.parseInt(readLine().strip(), 16); size > 0; size = Integer.parseInt(readLine().strip(), 16)) {
                body.write(in.readNBytes(size));
                readLine();
            }
            for (String line = readLine(); line != null && !line.isEmpty(); line = readLine()) {
                // trailers ignored
            }
            return new Response(status, parsed, body.toString(StandardCharsets.UTF_8));
        }
        int length = Integer.parseInt(parsed.first("Content-Length").orElse("0"));
        return new Response(status, parsed, new String(in.readNBytes(length), StandardCharsets.UTF_8));
    }

    public Response read() throws IOException {
        return read(false);
    }

    /** Whether the server closed the connection (reads EOF within the timeout). */
    public boolean closedByServer(int timeoutMillis) throws IOException {
        int previous = socket.getSoTimeout();
        socket.setSoTimeout(timeoutMillis);
        try {
            return in.read() == -1;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true; // reset
        } finally {
            socket.setSoTimeout(previous);
        }
    }

    /** Waits until data arrives or the timeout passes, without consuming it. */
    public boolean responseWaiting(int timeoutMillis) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (in.available() > 0) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return in.available() > 0;
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b = in.read(); b != -1; b = in.read()) {
            if (b == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            line.write(b);
        }
        return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
