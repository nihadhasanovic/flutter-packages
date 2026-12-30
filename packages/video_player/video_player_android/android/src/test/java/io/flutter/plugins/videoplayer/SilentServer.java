// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A local HTTP server that leaves chosen requests without an answer. */
final class SilentServer implements Closeable {
  interface Answers {
    /** Whether request {@code request} (from 0), on connection {@code connection}, is answered. */
    boolean answers(int request, int connection, int requestOnConnection);
  }

  static final class Request {
    String path;
    String range;
    int connection;
  }

  final List<Request> requests = new CopyOnWriteArrayList<>();
  private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
  private final List<Socket> connections = new ArrayList<>();
  private final byte[] body;
  private final Answers answers;

  SilentServer(String body, Answers answers) throws IOException {
    this.body = body.getBytes(StandardCharsets.UTF_8);
    this.answers = answers;
    Thread accepting =
        new Thread(
            () -> {
              while (true) {
                Socket connection;
                try {
                  connection = socket.accept();
                } catch (IOException e) {
                  return;
                }
                int number;
                synchronized (connections) {
                  number = connections.size();
                  connections.add(connection);
                }
                new Thread(() -> serve(connection, number)).start();
              }
            });
    accepting.start();
  }

  String url(String path) {
    return "http://127.0.0.1:" + socket.getLocalPort() + path;
  }

  private void serve(Socket connection, int number) {
    try {
      BufferedReader in =
          new BufferedReader(
              new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
      OutputStream out = connection.getOutputStream();
      for (int i = 0; ; i++) {
        String line = in.readLine();
        if (line == null) return;
        Request request = new Request();
        request.path = line.split(" ")[1];
        request.connection = number;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
          if (line.startsWith("Range:")) request.range = line.substring(7);
        }
        int index;
        synchronized (requests) {
          index = requests.size();
          requests.add(request);
        }
        if (!answers.answers(index, number, i)) continue;
        int from = 0;
        String status = "200 OK\r\n";
        if (request.range != null) {
          from = Integer.parseInt(request.range.substring(6, request.range.indexOf('-')));
          status =
              "206 Partial Content\r\nContent-Range: bytes "
                  + from + "-" + (body.length - 1) + "/" + body.length + "\r\n";
        }
        out.write(
            ("HTTP/1.1 " + status + "Content-Length: " + (body.length - from) + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body, from, body.length - from);
        out.flush();
      }
    } catch (IOException e) {
      // Closed.
    }
  }

  @Override
  public void close() throws IOException {
    socket.close();
    synchronized (connections) {
      for (Socket connection : connections) connection.close();
    }
  }
}
