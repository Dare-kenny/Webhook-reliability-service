package io.github.darekenny.webhook_reliability_service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Answers questions about TXT records, over the real DNS protocol. Unknown names do not exist. */
class FakeDns implements AutoCloseable {

	final Map<String, List<String>> records = new ConcurrentHashMap<>();

	private final DatagramSocket socket;

	FakeDns() throws IOException {
		this.socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
		Thread.ofPlatform().daemon().start(this::serve);
	}

	String address() {
		return "127.0.0.1:" + this.socket.getLocalPort();
	}

	private void serve() {
		byte[] buffer = new byte[512];
		while (!this.socket.isClosed()) {
			try {
				var question = new DatagramPacket(buffer, buffer.length);
				this.socket.receive(question);
				byte[] reply = answer(Arrays.copyOf(buffer, question.getLength()));
				this.socket.send(new DatagramPacket(reply, reply.length, question.getSocketAddress()));
			}
			catch (IOException ex) {
				// Closed at the end of the tests.
			}
		}
	}

	private byte[] answer(byte[] question) throws IOException {
		var name = new StringBuilder();
		int at = 12;
		while (question[at] != 0) {
			name.append(name.isEmpty() ? "" : ".").append(new String(question, at + 1, question[at], StandardCharsets.US_ASCII));
			at += question[at] + 1;
		}
		List<String> texts = this.records.get(name.toString());
		var reply = new ByteArrayOutputStream();
		reply.write(question, 0, 2);
		int count = (texts == null) ? 0 : texts.size();
		// Flags for an answer (3 at the end means "no such name"), then 1 question and the number of answers.
		reply.write(new byte[] { (byte) 0x81, (byte) (texts == null ? 0x83 : 0x80), 0, 1, 0, (byte) count, 0, 0, 0, 0 });
		reply.write(question, 12, at + 5 - 12);
		for (int i = 0; i < count; i++) {
			byte[] text = texts.get(i).getBytes(StandardCharsets.US_ASCII);
			// The name from the question, type TXT, class IN, kept for 0 seconds, then the length and the text.
			reply.write(new byte[] { (byte) 0xc0, 12, 0, 16, 0, 1, 0, 0, 0, 0, 0, (byte) (text.length + 1), (byte) text.length });
			reply.write(text);
		}
		return reply.toByteArray();
	}

	@Override
	public void close() {
		this.socket.close();
	}

}
