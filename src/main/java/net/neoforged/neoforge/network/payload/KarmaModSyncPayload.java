package net.neoforged.neoforge.network.payload;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.internal.versions.neoforge.NeoForgeVersion;

/**
 * S2C payload carrying the server's authoritative Karma modpack manifest and caller's admin flag.
 */
public record KarmaModSyncPayload(
        String manifestJson,
        boolean isAdmin,
        boolean openPanel,
        String statusMessage
) implements CustomPacketPayload {
    public static final Type<KarmaModSyncPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(NeoForgeVersion.MOD_ID, "karma_mod_sync"));

    public static final StreamCodec<FriendlyByteBuf, KarmaModSyncPayload> STREAM_CODEC = StreamCodec.ofMember(
            KarmaModSyncPayload::write, KarmaModSyncPayload::read);

    public static KarmaModSyncPayload read(FriendlyByteBuf buf) {
        return new KarmaModSyncPayload(
                buf.readUtf(524288),
                buf.readBoolean(),
                buf.readBoolean(),
                buf.readUtf(512)
        );
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeUtf(manifestJson == null ? "" : manifestJson, 524288);
        buf.writeBoolean(isAdmin);
        buf.writeBoolean(openPanel);
        buf.writeUtf(statusMessage == null ? "" : statusMessage, 512);
    }

    @Override
    public Type<KarmaModSyncPayload> type() {
        return TYPE;
    }
}
