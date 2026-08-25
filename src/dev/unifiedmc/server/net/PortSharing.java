package dev.unifiedmc.server.net;

import java.nio.charset.StandardCharsets;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

/**
 * Answers HTTP on the port Minecraft is already listening on.
 *
 * Hosting usually gives one port. The two protocols are told apart at the first four bytes and
 * cannot be confused; the sniffer looks once and removes itself.
 */
public final class PortSharing extends ChannelInboundHandlerAdapter {
	/** Enough to tell a verb from a packet length. */
	private static final int PEEK_BYTES = 4;

	private static final String[] VERBS = {"GET ", "POST", "HEAD", "PUT ", "DELE", "OPTI"};

	private final SmallHttpServer.Responder responder;

	public PortSharing(SmallHttpServer.Responder responder) {
		this.responder = responder;
	}

	public static boolean looksLikeHttp(byte[] start) {
		if (start.length < PEEK_BYTES) {
			return false;
		}
		String prefix = new String(start, 0, PEEK_BYTES, StandardCharsets.US_ASCII);
		for (String verb : VERBS) {
			if (prefix.equals(verb)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
		if (!(message instanceof ByteBuf buffer) || buffer.readableBytes() < PEEK_BYTES) {
			// too little to decide on: let Minecraft have it, and stop looking at this channel
			context.pipeline().remove(this);
			context.fireChannelRead(message);
			return;
		}

		byte[] start = new byte[PEEK_BYTES];
		buffer.getBytes(buffer.readerIndex(), start);

		if (!looksLikeHttp(start)) {
			context.pipeline().remove(this);
			context.fireChannelRead(message);
			return;
		}

		// Everything after us belongs to Minecraft and has no idea what to do with HTTP.
		ChannelPipeline pipeline = context.pipeline();
		while (pipeline.last() != null && pipeline.last() != this) {
			pipeline.removeLast();
		}
		// Minecraft's own read timeout went out with the rest of its pipeline just above, and
		// SmallHttpServer buffers a declared body of up to 64 MB before anything authenticates.
		// Without this, sockets that trickle bytes sit here holding that memory indefinitely.
		pipeline.addFirst(new io.netty.handler.timeout.ReadTimeoutHandler(30));
		pipeline.addLast(new SmallHttpServer(responder));
		pipeline.remove(this);
		context.fireChannelRead(message);
	}
}
