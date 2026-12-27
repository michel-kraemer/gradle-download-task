// Copyright 2013-2026 Michel Kraemer
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package de.undercouch.gradle.tasks.download;

import org.gradle.workers.WorkerExecutionException;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests if a download is retried when the read timeout expires while the
 * response body is streaming
 */
public class RetryBodyTimeoutTest extends TestBase {
    private static final byte[] BODY = makeBody(64 * 1024);

    private static byte[] makeBody(int size) {
        byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte)(i % 251);
        }
        return body;
    }

    /**
     * Test if a body read timeout is retried and the download succeeds on a
     * later attempt
     */
    @Test
    public void retryOnBodyReadTimeout() throws Exception {
        try (StallingServer server = new StallingServer(1, BODY, 2000)) {
            Download t = makeProjectAndTask();
            t.getRetries().set(2);
            t.getReadTimeout().set(500);
            t.src(server.getUrl());
            File dst = newTempFile();
            t.dest(dst);
            execute(t);

            assertThat(dst).hasBinaryContent(BODY);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    /**
     * Test if the download fails with the read timeout if all retries are
     * exhausted
     */
    @Test
    public void failAfterBodyReadTimeoutRetriesExhausted() throws Exception {
        try (StallingServer server = new StallingServer(10, BODY, 2000)) {
            Download t = makeProjectAndTask();
            t.getRetries().set(1);
            t.getReadTimeout().set(300);
            t.src(server.getUrl());
            File dst = newTempFile();
            t.dest(dst);
            assertThatThrownBy(() -> execute(t))
                    .isInstanceOf(WorkerExecutionException.class)
                    .rootCause()
                    .isInstanceOf(SocketTimeoutException.class);

            assertThat(dst).doesNotExist();
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    /**
     * Test if the download is not retried if the read timeout expires while
     * the response body is streaming and retries are disabled
     */
    @Test
    public void noRetryOnBodyReadTimeoutByDefault() throws Exception {
        try (StallingServer server = new StallingServer(10, BODY, 2000)) {
            Download t = makeProjectAndTask();
            t.getReadTimeout().set(300);
            t.src(server.getUrl());
            File dst = newTempFile();
            t.dest(dst);
            assertThatThrownBy(() -> execute(t))
                    .isInstanceOf(WorkerExecutionException.class)
                    .rootCause()
                    .isInstanceOf(SocketTimeoutException.class);

            assertThat(dst).doesNotExist();
            assertThat(server.getRequestCount()).isOne();
        }
    }

    /**
     * A tiny HTTP server that sends the response headers and a small part of
     * the body and then stalls for the first few requests
     */
    private static final class StallingServer implements Closeable {
        private final ServerSocket serverSocket;
        private final int stallAttempts;
        private final byte[] body;
        private final long stallMillis;
        private final AtomicInteger requestCount = new AtomicInteger();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final List<Socket> sockets = new ArrayList<>();
        private final List<Thread> threads = new ArrayList<>();

        StallingServer(int stallAttempts, byte[] body, long stallMillis)
                throws IOException {
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.stallAttempts = stallAttempts;
            this.body = body;
            this.stallMillis = stallMillis;
            Thread acceptThread = new Thread(this::acceptLoop, "stalling-server");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        private void acceptLoop() {
            try {
                while (!closed.get()) {
                    Socket socket = serverSocket.accept();
                    int attempt = requestCount.incrementAndGet();
                    Thread thread = new Thread(() -> handle(socket, attempt),
                            "stalling-server-connection");
                    thread.setDaemon(true);
                    synchronized (threads) {
                        sockets.add(socket);
                        threads.add(thread);
                    }
                    thread.start();
                }
            } catch (IOException e) {
                // server socket was closed
            }
        }

        private void handle(Socket socket, int attempt) {
            try (Socket s = socket) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        s.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    // skip request headers
                }
                OutputStream out = s.getOutputStream();
                String head = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/octet-stream\r\n" +
                        "Content-Length: " + body.length + "\r\n" +
                        "Connection: close\r\n\r\n";
                if (attempt <= stallAttempts) {
                    out.write(head.getBytes(StandardCharsets.US_ASCII));
                    out.write(body, 0, Math.min(1024, body.length));
                    out.flush();
                    long end = System.currentTimeMillis() + stallMillis;
                    while (!closed.get() && System.currentTimeMillis() < end) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                } else {
                    out.write(head.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                }
            } catch (IOException e) {
                // connection was closed by the client
            }
        }

        String getUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort() + "/file.bin";
        }

        int getRequestCount() {
            return requestCount.get();
        }

        @Override
        public void close() throws IOException {
            closed.set(true);
            serverSocket.close();
            synchronized (threads) {
                for (Socket socket : sockets) {
                    try {
                        socket.close();
                    } catch (IOException e) {
                        // ignore
                    }
                }
                for (Thread thread : threads) {
                    try {
                        thread.join(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }
}
