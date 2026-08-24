package dev.unifiedmc.server.net;

import java.nio.charset.StandardCharsets;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * Just enough HTTP to serve files, written by hand rather than pulled in.
 *
 * Netty ships a full HTTP codec, but it is not on a Minecraft server's classpath and bundling
 * it to answer three routes is not a trade worth making. This handles one request per
 * connection and closes - which is what a download client does anyway.
 */
public final class SmallHttpServer extends SimpleChannelInboundHandler<ByteBuf> {
	/** A request line and headers past this is not a request we want to parse. */
	private static final int MAX_HEADER_BYTES = 8 * 1024;

	/** Uploads are capped; a game server should not be a place to park a gigabyte. */
	private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;

	public interface Responder {
		/**
		 * @param authorization the Authorization header, or an empty string
		 * @param from who asked, for the log - a scan nobody can see is a scan nobody stops
		 * @return status, content type and body
		 */
		Response respond(String method, String target, String authorization, byte[] body,
				String from);
	}

	public record Response(int status, String contentType, byte[] body) {
		public static Response text(int status, String message) {
			return new Response(status, "text/plain; charset=utf-8",
					message.getBytes(StandardCharsets.UTF_8));
		}
	}

	private final Responder responder;
	private ByteBuf accumulated;

	public SmallHttpServer(Responder responder) {
		this.responder = responder;
	}

	@Override
	protected void channelRead0(ChannelHandlerContext context, ByteBuf incoming) {
		if (accumulated == null) {
			accumulated = context.alloc().buffer();
		}
		accumulated.writeBytes(incoming);

		int headerEnd = indexOf(accumulated, "\r\n\r\n");
		if (headerEnd < 0) {
			if (accumulated.readableBytes() > MAX_HEADER_BYTES) {
				send(context, Response.text(431, "headers too large"));
			}
			return; // still arriving
		}

		String head = accumulated.toString(0, headerEnd, StandardCharsets.US_ASCII);
		String[] lines = head.split("\r\n");
		String[] request = lines[0].split(" ");
		if (request.length < 2) {
			send(context, Response.text(400, "bad request line"));
			return;
		}

		int declaredLength = 0;
		String authorization = "";
		for (int i = 1; i < lines.length; i++) {
			String line = lines[i];
			int colon = line.indexOf(':');
			if (colon < 0) {
				continue;
			}
			String name = line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT);
			String value = line.substring(colon + 1).trim();
			if (name.equals("content-length")) {
				try {
					declaredLength = Integer.parseInt(value);
				} catch (NumberFormatException e) {
					send(context, Response.text(400, "bad content-length"));
					return;
				}
			} else if (name.equals("authorization")) {
				authorization = value;
			}
		}

		if (declaredLength > MAX_BODY_BYTES) {
			send(context, Response.text(413, "body too large"));
			return;
		}
		// "Content-Length: -1" parses fine and then reaches new byte[-1] - which is not an
		// IOException, so it never becomes an answer. The connection just dies with nothing
		// in it, and whoever sent it learns more from that than from a 400.
		if (declaredLength < 0) {
			send(context, Response.text(400, "bad content-length"));
			return;
		}

		int bodyStart = headerEnd + 4;
		if (accumulated.readableBytes() - bodyStart < declaredLength) {
			return; // body still arriving
		}

		byte[] body = new byte[declaredLength];
		accumulated.getBytes(bodyStart, body);
		send(context, responder.respond(request[0], request[1], authorization, body,
				String.valueOf(context.channel().remoteAddress())));
	}

	private void send(ChannelHandlerContext context, Response response) {
		byte[] header = String.format(
				"HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\nConnection: close\r\n\r\n",
				response.status(), reason(response.status()), response.contentType(),
				response.body().length)
				.getBytes(StandardCharsets.US_ASCII);

		ByteBuf out = context.alloc().buffer(header.length + response.body().length);
		out.writeBytes(header);
		out.writeBytes(response.body());
		context.writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
	}

	private static String reason(int status) {
		return switch (status) {
			case 200 -> "OK";
			case 400 -> "Bad Request";
			case 401 -> "Unauthorized";
			case 404 -> "Not Found";
			case 405 -> "Method Not Allowed";
			case 413 -> "Payload Too Large";
			case 422 -> "Unprocessable Content";
			case 431 -> "Request Header Fields Too Large";
			default -> "Error";
		};
	}

	private static int indexOf(ByteBuf buffer, String needle) {
		byte[] pattern = needle.getBytes(StandardCharsets.US_ASCII);
		outer:
		for (int i = 0; i <= buffer.readableBytes() - pattern.length; i++) {
			for (int j = 0; j < pattern.length; j++) {
				if (buffer.getByte(i + j) != pattern[j]) {
					continue outer;
				}
			}
			return i;
		}
		return -1;
	}

	@Override
	public void channelInactive(ChannelHandlerContext context) {
		release();
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
		release();
		context.close();
	}

	private void release() {
		if (accumulated != null) {
			accumulated.release();
			accumulated = null;
		}
	}
}
