package dev.unifiedmc.server.mixin;

import dev.unifiedmc.server.UnifiedMcServer;
import dev.unifiedmc.server.net.PortSharing;
import io.netty.channel.Channel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The same injection as {@link ChannelInitializerMixin}, under the name Fabric runs with.
 *
 * Fabric remaps the game to intermediary, where Mojang's
 * {@code net.minecraft.server.network.ServerConnectionListener} is {@code net.minecraft.class_3242}
 * and its first anonymous ChannelInitializer is {@code $1}. That name was not guessed: it was read
 * out of the remapped server jar by looking for the anonymous classes that extend Netty's
 * ChannelInitializer, of which this is the one the TCP listener uses.
 *
 * Intermediary numbers are meant to survive Minecraft updates for a class that itself survives,
 * which is what makes a name in a string tolerable here. If one ever does move, {@code require = 0}
 * means the mixin quietly does not apply and the mod falls back to its own port - the server still
 * starts, and the log says which port to use.
 */
@Mixin(targets = "net.minecraft.class_3242$1", remap = false)
public class FabricChannelInitializerMixin {
	@Inject(method = "initChannel", at = @At("TAIL"), require = 0)
	private void unifiedmc$sniffProtocol(Channel channel, CallbackInfo callback) {
		// Nothing this mod does may cost somebody a connection to the game.
		try {
			PortSharing sniffer = UnifiedMcServer.newPortSharingHandler();
			if (sniffer != null) {
				channel.pipeline().addFirst("unifiedmc-sniffer", sniffer);
			}
		} catch (Throwable failure) {
			UnifiedMcServer.reportSnifferFailure(failure);
		}
	}
}
