package com.jandilog.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

// 빈 로컬 포트에서 받은 연결을 실제 서버로 그대로 넘기고 연결 수를 센다. 앱이 어느 주소로 붙었는지 확인할 때 쓴다
public final class TcpRelay implements AutoCloseable {

	private final String targetHost;
	private final int targetPort;
	private final ServerSocket server;
	private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
	private final AtomicInteger accepted = new AtomicInteger();

	public TcpRelay(String targetHost, int targetPort) {
		this.targetHost = targetHost;
		this.targetPort = targetPort;
		try {
			this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		Thread.ofVirtual().start(this::accept);
	}

	public int port() {
		return server.getLocalPort();
	}

	public int acceptedConnections() {
		return accepted.get();
	}

	private void accept() {
		while (!server.isClosed()) {
			try {
				Socket client = server.accept();
				accepted.incrementAndGet();
				sockets.add(client);
				Socket target = new Socket(targetHost, targetPort);
				sockets.add(target);
				Thread.ofVirtual().start(() -> copy(client, target));
				Thread.ofVirtual().start(() -> copy(target, client));
			} catch (IOException e) {
				// 닫을 때와 대상 서버에 붙지 못할 때. 앱 쪽 연결 실패로 드러난다
			}
		}
	}

	private static void copy(Socket from, Socket to) {
		try (from; to) {
			from.getInputStream().transferTo(to.getOutputStream());
		} catch (IOException e) {
			// 한쪽이 끊기면 양쪽을 닫는다
		}
	}

	@Override
	public void close() throws IOException {
		server.close();
		for (Socket socket : sockets) {
			socket.close();
		}
	}

}
