package org.fiware.tmforum.accesspolicy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An HTTP proxy that counts every request it receives and relays {@code CONNECT} tunnels, the only form netty's
 * {@code HttpProxyHandler} sends, even for a plain-http target. Any other request is counted and answered 501.
 */
public final class TunnelingProxy implements AutoCloseable {

	private static final String CONNECT = "CONNECT";
	private static final String HEADER_END = "\r\n\r\n";
	private static final byte[] ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n"
			.getBytes(StandardCharsets.US_ASCII);
	private static final byte[] NOT_IMPLEMENTED = "HTTP/1.1 501 Not Implemented\r\nContent-Length: 0\r\n\r\n"
			.getBytes(StandardCharsets.US_ASCII);
	private static final int MAX_HEADER_BYTES = 8192;
	private static final int END_OF_STREAM = -1;
	private static final String HOST_PORT_SEPARATOR = ":";
	private static final int EPHEMERAL_PORT = 0;

	private final ServerSocket server;
	private final AtomicInteger requests = new AtomicInteger();

	public TunnelingProxy() throws IOException {
		server = new ServerSocket(EPHEMERAL_PORT, 0, InetAddress.getLoopbackAddress());
		Thread.ofVirtual().start(this::acceptLoop);
	}

	/**
	 * {@code host:port}, as {@code proxy-address} takes it.
	 */
	public String address() {
		return server.getInetAddress().getHostAddress() + HOST_PORT_SEPARATOR + server.getLocalPort();
	}

	public int requests() {
		return requests.get();
	}

	private void acceptLoop() {
		while (!server.isClosed()) {
			try {
				Socket client = server.accept();
				Thread.ofVirtual().start(() -> handle(client));
			} catch (IOException e) {
				return;
			}
		}
	}

	private void handle(Socket client) {
		try (client) {
			String head = readHead(client.getInputStream());
			requests.incrementAndGet();
			String[] requestLine = head.split(" ", 3);
			if (!CONNECT.equals(requestLine[0])) {
				client.getOutputStream().write(NOT_IMPLEMENTED);
				return;
			}
			int separator = requestLine[1].lastIndexOf(HOST_PORT_SEPARATOR);
			try (Socket target = new Socket(requestLine[1].substring(0, separator),
					Integer.parseInt(requestLine[1].substring(separator + 1)))) {
				client.getOutputStream().write(ESTABLISHED);
				Thread upstream = Thread.ofVirtual().start(() -> pump(client, target));
				pump(target, client);
				upstream.join();
			}
		} catch (IOException | InterruptedException e) {
			// the client closed the tunnel or the test ended; nothing to relay any more
		}
	}

	private static String readHead(InputStream in) throws IOException {
		ByteArrayOutputStream head = new ByteArrayOutputStream();
		int next;
		while (head.size() < MAX_HEADER_BYTES && (next = in.read()) != END_OF_STREAM) {
			head.write(next);
			if (head.toString(StandardCharsets.US_ASCII).endsWith(HEADER_END)) {
				break;
			}
		}
		return head.toString(StandardCharsets.US_ASCII);
	}

	private static void pump(Socket from, Socket to) {
		try {
			from.getInputStream().transferTo(to.getOutputStream());
			to.shutdownOutput();
		} catch (IOException e) {
			// one side closed; the other direction ends on its own
		}
	}

	@Override
	public void close() throws IOException {
		server.close();
	}
}
