package dev.unifiedmc.server.net;

import java.nio.charset.StandardCharsets;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

/**
 * Answers HTTP on the port Minecraft is already listening on.
 *
 * A game server usually gets one allocated port. Asking an admin for a second one - and every
 * player to type it in - is not a rough edge; it makes this unusable on hosting that does not
 * hand out spare ports at all.
 *
 * The two protocols are distinguishable at the first byte. Minecraft frames every packet with
 * a VarInt length then a packet id, so a handshake starts with a small length and 0x00. HTTP
 * starts with a verb: "GET " would read as length 71, packet id 69 - an id that does not exist
 * in the handshake state, so there is nothing to confuse it with.
 *
 * This handler sits in front of Minecraft's decoders, looks once, and either removes itself -
 * leaving the pipeline exactly as it was - or takes the connection over.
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
