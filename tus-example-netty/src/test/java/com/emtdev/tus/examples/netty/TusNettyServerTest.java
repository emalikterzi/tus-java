package com.emtdev.tus.examples.netty;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.tck.HttpAdapterContract;
import com.emtdev.tus.tck.RawHttpConnection;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TusNettyServerTest {

    @Nested
    class Contract extends HttpAdapterContract {
        TusNettyServer netty;

        @Override
        protected int startServer(TusServer server) throws Exception {
            netty = TusNettyServer.builder(server).port(0).start();
            return netty.port();
        }

        @Override
        protected void stopServer() {
            netty.close();
        }
    }

    @Test
    void handlersBehindTusServeTheOtherRoutes() throws Exception {
        TusServer tus = TusServer.builder(new InMemoryUploadStore()).build();
        try (TusNettyServer server = TusNettyServer.builder(tus).port(0)
                .afterTus(pipeline -> pipeline.addLast(new Hello())).start();
             RawHttpConnection connection = new RawHttpConnection("127.0.0.1", server.port())) {

            connection.send("GET", "/hello", Map.of(), new byte[0]);
            RawHttpConnection.Response hello = connection.read();
            connection.send("OPTIONS", "/files", Map.of(), new byte[0]);

            assertThat(hello.body()).isEqualTo("hello");
            assertThat(connection.read().header("Tus-Version")).isEqualTo("1.0.0");
        }
    }

    @Test
    void mainStoresUploadsOnDisk(@TempDir Path directory) throws Exception {
        String[] args = {"--port=0", "--dir=" + directory, "--base-path=/uploads", "--max-size=1000", "--expire-after=PT1H"};
        try (TusNettyServerMain.Running running = TusNettyServerMain.start(args, Map.of());
             RawHttpConnection connection = new RawHttpConnection("127.0.0.1", running.server().port())) {

            connection.send("OPTIONS", "/uploads", Map.of(), new byte[0]);
            RawHttpConnection.Response options = connection.read();
            connection.send("POST", "/uploads", Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 5,
                    "Content-Type", "application/offset+octet-stream"), "hello".getBytes(StandardCharsets.US_ASCII));
            RawHttpConnection.Response created = connection.read();
            String id = created.header("Location").substring("/uploads/".length());

            assertThat(options.header("Tus-Max-Size")).isEqualTo("1000");
            assertThat(options.header("Tus-Extension")).contains("expiration");
            assertThat(created.status()).isEqualTo(201);
            assertThat(Files.readString(directory.resolve(id + ".bin"))).isEqualTo("hello");
        }
    }

    @Test
    void environmentConfiguresTheServerAndArgumentsWin() {
        Map<String, String> options = TusNettyServerMain.options(new String[]{"--port=9"},
                Map.of("TUS_PORT", "8", "TUS_BASE_PATH", "/x", "HOME", "/home"));

        assertThat(options).containsExactlyInAnyOrderEntriesOf(Map.of("port", "9", "base-path", "/x"));
    }

    /** An application route next to tus. */
    static final class Hello extends SimpleChannelInboundHandler<HttpObject> {
        private boolean keepAlive;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, HttpObject msg) {
            if (msg instanceof HttpRequest request) {
                keepAlive = HttpUtil.isKeepAlive(request);
            }
            if (msg instanceof LastHttpContent) {
                DefaultFullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                        Unpooled.copiedBuffer("hello", StandardCharsets.UTF_8));
                HttpUtil.setContentLength(response, 5);
                HttpUtil.setKeepAlive(response, keepAlive);
                ctx.writeAndFlush(response);
            }
        }
    }
}
